package com.company.project.service.command;

import com.company.project.domain.bo.CleaningCommand;
import com.company.project.domain.bo.CleaningCommandStatusBo;
import java.time.Instant;
import java.util.*;
import com.company.project.domain.bo.plc.*;
import com.company.project.domain.message.Message;
import com.company.project.info.buffer.plc.PlcMessageBuffer;
import static com.company.project.domain.bo.CleaningCommandStatusBo.State;

/** 命令登记聚合：只操作内存，短临界区内不调用设备网络、数据库或其他业务服务。 */
final class CommandState {
    public record Entry(CleaningCommand command, CleaningCommandStatusBo status) { }
    public record Registration(Entry entry, boolean inserted) { }
    private final Map<String, Entry> entries = new HashMap<>();
    // 每台设备保留一笔待确认的参数修改，急停走独立的优先级。
    private final Map<String, String> pendingSettings = new HashMap<>();

    /** 校验同请求号的设备、操作者和内容，重复提交返回原命令。 */
    public synchronized Registration register(CleaningCommand command) {
        var previous = entries.get(command.requestId());
        if (previous != null) {
            var original = previous.command();
            if (!Objects.equals(original.deviceId(), command.deviceId())
                    || !Objects.equals(original.operatorId(), command.operatorId())
                    || !original.type().equals(command.type())
                    || !original.parameters().equals(command.parameters())) {
                throw new IllegalArgumentException("请求编号已被其他操作使用，请使用新的 requestId");
            }
            return new Registration(previous, false);
        }
        // 新请求登记时淘汰一天前的终态或未确认记录，再检查容量。
        entries.values().removeIf(entry -> (entry.status().state().terminal()
                || entry.status().state() == State.UNCONFIRMED)
                && entry.status().updatedAt().isBefore(Instant.now().minusSeconds(86400)));
        if (entries.size() >= 4096) throw new IllegalStateException("命令登记缓冲已满");
        var status = new CleaningCommandStatusBo(command.requestId(), command.commandId(),
                command.deviceId(), command.type(), State.CREATED, "CREATED", "请求已登记",
                command.createdAt(), command.expiresAt(), Instant.now());
        var entry = new Entry(command, status);
        entries.put(command.requestId(), entry);
        return new Registration(entry, true);
    }

    /** 同一监视器内登记并给出未就绪结果，不让并发重试看到暂时的已受理状态。 */
    public synchronized CleaningCommandStatusBo registerBlocked(CleaningCommand command, String code, String message) {
        var registration = register(command);
        if (!registration.inserted()) return registration.entry().status();
        return mark(command.requestId(), State.BLOCKED, code, message);
    }

    synchronized CleaningCommandStatusBo reject(CleaningCommand command,String code,String message) {
        var registration=register(command);
        return registration.inserted()?mark(command.requestId(),State.REJECTED,code,message):registration.entry().status();
    }

    public synchronized Optional<Entry> find(String requestId) {
        return Optional.ofNullable(entries.get(requestId));
    }
    /** 重建待反馈状态和参数占用，保留原操作编号。 */
    synchronized void restore(CleaningCommand command,CleaningCommandStatusBo original) {
        if(entries.size()>=4096)throw new IllegalStateException("未确认操作过多，请先核查操作记录");
        var transport = original == null ? null : original.transport();
        String message = "后台重启后等待只读反馈核对，不重发现场操作";
        if (command.parameters().get("settings") instanceof com.company.project.domain.bo.CleaningSettingsBo settings
                && settings.downSpeedMetersPerMinute() != null) {
            message = transport != null && transport.parameterDispatchConfirmed()
                    ? "重启前参数已下发，原请求的现场读回尚未核实。"
                    : "重启前的参数下发结果待确认，请核对原请求及现场记录。";
        }
        var receipt=new CleaningCommandStatusBo(command.requestId(),command.commandId(),command.deviceId(),command.type(),
                State.UNCONFIRMED,"BACKEND_RESTART",message,
                command.createdAt(),command.expiresAt(),Instant.now(),transport,
                original==null?null:original.parameterFeedback());
        entries.putIfAbsent(command.requestId(),new Entry(command,receipt));
        if("update_cleaning_parameters".equals(command.type()))pendingSettings.put(command.deviceId(),command.requestId());
    }

    public synchronized List<Entry> entries() {
        return List.copyOf(entries.values());
    }
    /** 移除命令及该请求持有的参数占用。 */
    synchronized void remove(String requestId) {
        Entry entry=entries.remove(requestId);
        if(entry!=null)pendingSettings.remove(entry.command().deviceId(),requestId);
    }

    public synchronized CleaningCommandStatusBo mark(String requestId, State next, String code, String message) {
        var entry = entries.get(requestId);
        if (entry == null) throw new IllegalArgumentException("操作记录不存在");
        var old = entry.status();
        // 终态不会被迟到消息回退，也不根据枚举数值推导阶段。
        if (!old.state().canAdvanceTo(next) || old.state().terminal()) return old;
        var updated = new CleaningCommandStatusBo(old.requestId(), old.commandId(),
                old.deviceId(), old.type(), next, code, message, old.createdAt(), old.expiresAt(),
                Instant.now(), old.transport(),old.parameterFeedback());
        entries.put(requestId, new Entry(entry.command(), updated));
        return updated;
    }
    synchronized CleaningCommandStatusBo rememberFeedback(String requestId,PlcParameterMapping.Feedback feedback,String explanation) {
        var entry=entries.get(requestId);
        var updated=entry.status().withParameterFeedback(feedback,explanation);
        entries.put(requestId,new Entry(entry.command(),updated));
        return updated;
    }
    /** 唯一锁顺序：登记中心→非阻塞消息 offer；消费者先释放队列锁再处理登记结果。 */
    public synchronized CleaningCommandStatusBo registerAndOffer(CleaningCommand command, Message<PlcOperationBo> message,
            PlcMessageBuffer messages, int capacity) {
        var registration = register(command);
        if (!registration.inserted()) return registration.entry().status();
        var operation = message.payload();
        if (messages.communicationBlocked(operation.deviceId()))
            return mark(command.requestId(),State.REJECTED,operation.emergency()?"PLC_COMMUNICATION_MAINTENANCE":"PARAMETER_WINDOW_CLOSED",
                    operation.emergency()?"该来源正在进行通信维护，本次急停未下发至现场。":"该来源正在进行通信维护，本次参数未保存。");
        // 参数命令在同一锁内校验单设备占用和预期版本，再预留队列容量。
        if (!operation.emergency()) {
            if (pendingSettings.containsKey(command.deviceId()))
                return mark(command.requestId(), State.REJECTED, "SETTINGS_IN_PROGRESS", "已有参数修改尚未确认，请先核对现场配置。");
            if (operation.initialVersion() == null || operation.expectedVersion() != operation.initialVersion())
                return mark(command.requestId(), State.REJECTED, "CONFIGURATION_VERSION_CONFLICT", "配置版本已变化，请核对后重试。");
        }
        if (!messages.offer(message, capacity)) {
            if (messages.communicationBlocked(operation.deviceId()))
                return mark(command.requestId(),State.REJECTED,operation.emergency()?"PLC_COMMUNICATION_MAINTENANCE":"PARAMETER_WINDOW_CLOSED",
                        operation.emergency()?"该来源正在进行通信维护，本次急停未下发至现场。":"该来源正在进行通信维护，本次参数未保存。");
            return mark(command.requestId(), State.REJECTED, "SEND_QUEUE_FULL", "设备消息队列已满或正在停止，未发送。");
        }
        if (!operation.emergency()) pendingSettings.put(command.deviceId(), command.requestId());
        return mark(command.requestId(), State.QUEUED, "QUEUED", "操作已进入设备队列，尚未确认写入。");
    }

    /** 关联原命令，区分写应答成功、部分写入或结果不明，以及明确失败。 */
    public synchronized void applyDeviceResult(PlcOperationResultBo result) {
        var operation = result.operation();
        var entry = entries.get(operation.requestId());
        if (entry == null || !entry.command().commandId().equals(operation.commandId())
                || !entry.command().deviceId().equals(operation.deviceId()))
            throw new IllegalArgumentException("设备写结果无法关联原操作");
        var old = entry.status();
        if (!old.state().terminal()) {
            var transport = new CleaningCommandStatusBo.Transport(result.requestSent(), result.success(),
                    result.confirmedWrites(), result.completedAt(),result.parameterWrites(),result.code());
            entries.put(operation.requestId(), new Entry(entry.command(), new CleaningCommandStatusBo(old.requestId(),
                    old.commandId(), old.deviceId(), old.type(), old.state(), old.code(), old.message(),
                    old.createdAt(), old.expiresAt(), old.updatedAt(), transport,old.parameterFeedback())));
        }
        if (operation.emergency() && !result.requestSent()) {
            mark(operation.requestId(), State.REJECTED, result.code(),
                    "现场通信或本次操作条件未确认，本次急停未下发至现场。");
        } else if (operation.emergency() && result.code().startsWith("PLC_WRITE_REJECTED_")) {
            mark(operation.requestId(), State.FAILED, result.code(),
                    "急停指令已下发，现场控制器拒绝了本次写入。");
        } else if (operation.emergency()) {
            String code = result.success() ? "PLC_EMERGENCY_WRITE_CONFIRMED" : "PLC_EMERGENCY_SENT_NO_REPLY";
            String message = result.success() ? "现场控制器已应答急停写入，等待急停点位读回。"
                    : "已尝试发送急停指令，现场结果尚未确认。";
            if (!result.readbackScheduled()) message += " 暂无可用的即时反馈任务，请核对现场。";
            mark(operation.requestId(), State.UNCONFIRMED, code, message);
        } else if (PlcOperationResultBo.NOT_SUBMITTED.equals(result.code())) {
            pendingSettings.remove(operation.deviceId(), operation.requestId());
            mark(operation.requestId(), State.REJECTED, result.code(), result.detail());
        } else if (PlcOperationResultBo.COMMIT_UNKNOWN.equals(result.code())) {
            mark(operation.requestId(), State.UNCONFIRMED, result.code(), result.detail());
        } else if (PlcOperationResultBo.COMMIT_CONFIRMED.equals(result.code())) {
            mark(operation.requestId(), State.UNCONFIRMED, "PLC_SETTINGS_WRITTEN_STORAGE_PENDING",
                    result.readbackScheduled() ? "参数已下发，正在核对现场读回。" : "参数已下发，现场读回待确认。");
        } else if (result.success()) {
            mark(operation.requestId(), State.UNCONFIRMED, "PLC_SETTINGS_WRITTEN_STORAGE_PENDING",
                    result.readbackScheduled()?"PLC参数写入已确认，正在等待现场参数读回。"
                            :"PLC参数写入已有应答，现场整组读回任务暂未安排。");
        // 可能已有现场写入时保留待确认状态，留待后续快照核对。
        } else if (result.uncertain() || result.confirmedWrites() > 0) {
            String count = operation.settings()==null ? "" : "已收到 " + result.confirmedWrites() + "/"
                    + operation.writes().size() + " 个写入应答。";
            mark(operation.requestId(), State.UNCONFIRMED, result.code(),
                    count + "写入结果不确定或存在部分写入，请核对现场；不会自动重发或回滚。");
        } else {
            pendingSettings.remove(operation.deviceId(), operation.requestId());
            boolean windowClosed=!result.requestSent() && Set.of("PLC_SETTINGS_STANDBY_REQUIRED","PLC_DEVICE_UNAVAILABLE",
                    "PLC_COMMUNICATION_MAINTENANCE","PLC_CONFIGURATION_NOT_READY","PLC_CONFIGURATION_CHANGED",
                    "PLC_SETTINGS_READBACK_NOT_ENABLED").contains(result.code());
            if (windowClosed) {
                String message=switch(result.code()) {
                    case "PLC_CONFIGURATION_CHANGED","PLC_CONFIGURATION_NOT_READY" -> "现场点表或采集版本已变化，本次参数未发送。";
                    case "PLC_SETTINGS_READBACK_NOT_ENABLED" -> "现场运行参数整组读回未就绪，本次参数未发送。";
                    case "PLC_COMMUNICATION_MAINTENANCE" -> "现场正在进行通信维护，本次参数未发送。";
                    case "PLC_DEVICE_UNAVAILABLE" -> "现场通信未确认，本次参数未发送。";
                    default -> "下发前未确认系统和四台动力全部待机，本次参数未发送。";
                };
                mark(operation.requestId(),State.REJECTED,"PARAMETER_WINDOW_CLOSED",
                        message+" 页面保留上次成功设置。");
                return;
            }
            mark(operation.requestId(), State.FAILED, result.code(),
                    "本次设备写入未完成，请检查配置及现场情况。");
        }
    }
    /** 结束过期请求并释放参数占用。收到迟到的回执仍可保留审计。 */
    synchronized void expire(Instant now) { expire(now, Set.of()); }

    synchronized void expire(Instant now, Set<String> feedbackReceived) {
        for (var entry : List.copyOf(entries.values())) {
            var command = entry.command();
            if (entry.status().state().terminal() || now.isBefore(command.expiresAt()) || feedbackReceived.contains(command.requestId())) continue;
            boolean settings = "update_cleaning_parameters".equals(command.type());
            if (Set.of("DEVICE_RESULT_TIMEOUT","PLC_SETTINGS_READBACK_TIMEOUT").contains(entry.status().code())
                    || entry.status().code().endsWith("_STOP_UNCONFIRMED")) continue;
            boolean sentEmergency=!settings && entry.status().transport()!=null && entry.status().transport().sent();
            mark(command.requestId(), State.UNCONFIRMED,
                    settings ? "PLC_SETTINGS_READBACK_TIMEOUT" : sentEmergency
                            ? entry.status().code() + "_STOP_UNCONFIRMED" : "DEVICE_RESULT_TIMEOUT",
                    settings ? entry.status().parameterFeedback()!=null || entry.status().transport()!=null && entry.status().transport().sent()
                            ? "现场参数在期限内未确认。"+entry.status().message()
                            : "未能在限时内确认现场参数，本次结果未确认，请核对原操作。"
                            : sentEmergency ? entry.status().message() + " 未在规定时间内取得一致的现场写入读回。"
                            : "未能在限时内确认急停下发结果，请核对原操作和现场状态。");
            pendingSettings.remove(command.deviceId(), command.requestId());
        }
    }
}
