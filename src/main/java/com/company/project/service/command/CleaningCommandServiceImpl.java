package com.company.project.service.command;
import com.company.project.domain.bo.*;
import com.company.project.domain.bo.plc.*;
import com.company.project.domain.bo.plc.PlcAcquisition.Group;
import com.company.project.info.buffer.plc.PlcMessageBuffer;
import com.company.project.infrastructure.plc.PlcDeviceService;
import com.company.project.repository.device.DeviceManager;
import com.company.project.service.CleaningCommandService;
import org.springframework.stereotype.Service;
import java.time.Instant;
import java.util.Optional;
/** 命令门面；登记与生命周期只由本模块的CommandState维护。 */
@Service
public class CleaningCommandServiceImpl implements CleaningCommandService {
    private final CommandState state = new CommandState();
    private final CommandSubmission submission;
    private final PlcCommandEncoder encoder;
    private final PlcMessageBuffer messages;
    private final DeviceManager devices;
    // 后续采样必须晚于收到通信结果的时间，避免拿旧状态确认新命令。
    private final java.util.Map<String,Instant> acknowledgedAt=new java.util.HashMap<>();
    private com.company.project.repository.cleaning.RuntimeHistoryDao audit;
    private com.company.project.info.buffer.cleaning.DurableHistoryInbox inbox;
    private org.springframework.beans.factory.ObjectProvider<PlcDeviceService> plc;
    private final java.util.Set<String> awaitingAudit=new java.util.HashSet<>();
    private final java.util.Map<String,PlcDeviceSnapshotBo> earlyReadbacks = new java.util.HashMap<>();
    private final java.util.Map<String,Instant> lastConfigurationObservation = new java.util.HashMap<>();
    private final java.util.Map<String,CleaningSettingsBo> observedSettings=new java.util.HashMap<>();
    public CleaningCommandServiceImpl(DeviceManager devices,PlcMessageBuffer messages) {
        this.messages=messages;
        this.devices=devices;
        encoder = new PlcCommandEncoder(devices);
        submission = new CommandSubmission(state, encoder, messages);
    }
    @Override public void validateSettings(CleaningCommand command, long version) {
        try {
            encoder.prepare(command, version);
        } catch (PlcCommandEncoder.NotReady unavailable) {
            throw new com.company.project.domain.exception.PageApiException(409, unavailable.code(),
                    "PLC_TOP_DWELL_NOT_MAPPED".equals(unavailable.code()) ? "顶部停留现场读写映射尚未接入" : "现场参数写入通道未就绪");
        }
    }
    public CleaningCommandServiceImpl(DeviceManager devices,PlcMessageBuffer messages,
            org.springframework.beans.factory.ObjectProvider<com.company.project.repository.cleaning.RuntimeHistoryDao> audit,
            org.springframework.beans.factory.ObjectProvider<com.company.project.info.buffer.cleaning.DurableHistoryInbox> inbox) {
        this(devices,messages);this.audit=audit.getIfAvailable();this.inbox=inbox.getIfAvailable();
    }
    @org.springframework.beans.factory.annotation.Autowired
    public CleaningCommandServiceImpl(DeviceManager devices,PlcMessageBuffer messages,
            org.springframework.beans.factory.ObjectProvider<com.company.project.repository.cleaning.RuntimeHistoryDao> audit,
            org.springframework.beans.factory.ObjectProvider<com.company.project.info.buffer.cleaning.DurableHistoryInbox> inbox,
            org.springframework.beans.factory.ObjectProvider<PlcDeviceService> plc) {
        this(devices,messages,audit,inbox);
        this.plc=plc;
    }
    /** 重启后从审计恢复待核对命令，只用新采样确认现场状态。 */
    @jakarta.annotation.PostConstruct public synchronized void restorePending() {
        if(audit!=null)for(var command:audit.unconfirmedCommands()) {
            var stored=audit.operation(command.deviceId(),command.requestId(),null).orElse(null);
            if (stored==null) continue;
            if (stored.transport()==null && stored.code()!=null && java.util.Set.of("PLC_SETTINGS_WRITTEN_STORAGE_PENDING",
                    "PLC_EMERGENCY_WRITE_CONFIRMED","PLC_EMERGENCY_SENT_NO_REPLY").contains(stored.code())) {
                boolean acknowledged=!"PLC_EMERGENCY_SENT_NO_REPLY".equals(stored.code());
                stored=new CleaningCommandStatusBo(stored.requestId(),stored.commandId(),stored.deviceId(),stored.type(),
                        stored.state(),stored.code(),stored.message(),stored.createdAt(),stored.expiresAt(),stored.updatedAt(),
                        new CleaningCommandStatusBo.Transport(true,acknowledged,0,stored.updatedAt()));
            }
            state.restore(command,stored);
            if(stored.transport()!=null&&stored.transport().sent())
                acknowledgedAt.put(command.requestId(),Instant.now());
        }
    }

    @Override public synchronized CleaningCommandStatusBo reject(CleaningCommand command,String code,String message) {
        if (state.find(command.requestId()).isPresent()) return state.register(command).entry().status();
        var rejected=new CleaningCommandStatusBo(command.requestId(),command.commandId(),command.deviceId(),command.type(),
                CleaningCommandStatusBo.State.REJECTED,code,message,command.createdAt(),command.expiresAt(),Instant.now(),
                new CleaningCommandStatusBo.Transport(false,false,0,Instant.now()));
        if (audit==null) return state.reject(command,code,message);
        if (audit.reserveOperation(command,rejected)) return rejected;
        if ("update_cleaning_parameters".equals(command.type())) {
            var ended=audit.rejectUnsubmittedParameter(command,rejected);
            if (ended.isPresent()) return ended.get();
        }
        return storedStatus(command.deviceId(),command.requestId(),null).orElseThrow();
    }

    /** 按请求号复用原操作。启用历史时先登记审计，再尝试提交 PLC 队列。 */
    @Override public synchronized CleaningCommandStatusBo submit(CleaningCommand command) {
        var memory=state.find(command.requestId());
        if(memory.isPresent())return state.register(command).entry().status();
        boolean settings="update_cleaning_parameters".equals(command.type());
        if ("emergency_stop".equals(command.type())) {
            var service=plc==null?null:plc.getIfAvailable();
            var block=service==null?Optional.of("PLC_CONFIGURATION_NOT_READY"):service.emergencyStopBlockReason(command.deviceId());
            if (block.isPresent()) return reject(command,block.get(),"现场通信未确认，本次急停未下发至现场。");
        }
        if(audit==null)return submission.submit(command);
        if (settings) {
            var original=audit.operation(command.deviceId(),command.requestId(),null).orElseThrow(
                    ()->new IllegalStateException("运行参数保存请求尚未登记"));
            command=new CleaningCommand(original.commandId(),command.deviceId(),command.type(),command.parameters(),
                    original.createdAt(),command.requestId(),command.operatorId(),original.expiresAt());
        }
        var initial=new CleaningCommandStatusBo(command.requestId(),command.commandId(),command.deviceId(),command.type(),
                CleaningCommandStatusBo.State.CREATED,"CREATED","操作已持久登记",command.createdAt(),command.expiresAt(),Instant.now());
        Long version=null;
        if(settings) {
            boolean claimed;
            try {
                claimed = audit.claimParameterSubmission(command, initial);
            } catch (org.springframework.dao.OptimisticLockingFailureException changed) {
                return reject(command, "CONFIGURATION_VERSION_CONFLICT", "现场参数或保存版本已变化，请核对最新设置后提交。");
            }
            if(!claimed)
                return storedStatus(command.deviceId(),command.requestId(),null).orElseThrow();
            version=((Number)command.parameters().get("expectedVersion")).longValue();
        } else if(!audit.reserveOperation(command,initial)) {
            return storedStatus(command.deviceId(),command.requestId(),null).orElseThrow();
        }
        var result=submission.submit(command,version);
        audit.saveOperation(command,result);
        if(result.state().terminal())state.remove(command.requestId());
        return result;
    }
    /** 优先返回内存中的最新处理状态，已归档的操作从审计查询。 */
    @Override public Optional<CleaningCommandStatusBo> find(String deviceId,String requestId) {
        var value=state.find(requestId).filter(e->e.command().deviceId().equals(deviceId)).map(CommandState.Entry::status);
        return value.isPresent()||audit==null?value:storedStatus(deviceId,requestId,null);
    }
    @Override public Optional<CleaningCommandStatusBo> findVisible(String deviceId,String requestId) {
        if (audit != null && audit.operationHidden(deviceId, requestId, null)) return Optional.empty();
        return find(deviceId, requestId);
    }
    /** 页面以平台命令号查询，范围限定在目标设备。 */
    @Override public Optional<CleaningCommandStatusBo> findByCommandCode(String deviceId, String commandCode) {
        if (audit != null && audit.operationHidden(deviceId, null, commandCode)) return Optional.empty();
        var value=state.entries().stream().filter(e -> e.command().deviceId().equals(deviceId)
                && e.command().commandId().equals(commandCode)).map(CommandState.Entry::status).findFirst();
        return value.isPresent()||audit==null?value:storedStatus(deviceId,null,commandCode);
    }

    private Optional<CleaningCommandStatusBo> storedStatus(String deviceId,String requestId,String commandCode) {
        return audit.operation(deviceId,requestId,commandCode).map(receipt-> {
            if ((!"CREATED".equals(receipt.code())&&!"QUEUED".equals(receipt.code())) || receipt.transport()!=null) return receipt;
            return new CleaningCommandStatusBo(receipt.requestId(),receipt.commandId(),receipt.deviceId(),receipt.type(),
                    CleaningCommandStatusBo.State.UNCONFIRMED,"COMMAND_DISPATCH_UNKNOWN","未取得现场发送结果，请核对原操作记录。",
                    receipt.createdAt(),receipt.expiresAt(),receipt.updatedAt());
        });
    }
    /** 急停结果进入持久待写队列即可释放通信容量，参数写入仍等待审计后核对读回。 */
    @Override public synchronized CleaningCommandStatusBo acceptDeviceResult(PlcOperationResultBo result) {
        if(audit!=null && state.find(result.operation().requestId()).isEmpty())
            return audit.operation(result.operation().deviceId(),result.operation().requestId(),null).orElseThrow();
        String requestId = result.operation().requestId();
        if (awaitingAudit.contains(requestId)) {
            if (messages.isAuditCommitted(requestId)) {
                var feedback = earlyReadbacks.get(requestId);
                awaitingAudit.remove(requestId);
                try {
                    if (feedback != null) observe(feedback);
                    else state.find(requestId).filter(e -> e.status().state().terminal()).ifPresent(e -> {
                        state.remove(requestId);
                        acknowledgedAt.remove(requestId);
                    });
                    earlyReadbacks.remove(requestId);
                } catch (RuntimeException retry) {
                    awaitingAudit.add(requestId);
                    throw retry;
                }
            }
            return find(result.operation().deviceId(), requestId).orElseThrow();
        }
        state.applyDeviceResult(result);
        if(result.success()||result.uncertain()||result.confirmedWrites()>0)
            acknowledgedAt.putIfAbsent(requestId,result.completedAt());
        var entry=state.find(result.operation().requestId()).orElseThrow();
        if(audit!=null) {
            String request=result.operation().requestId();
            if (result.operation().emergency()) {
                inbox.append(new com.company.project.domain.bo.telemetry.RunHistoryBo.Write(null, result.operation().deviceId(),
                        0, Instant.now(), null, null, null, java.util.List.of(), entry.command(), entry.status(), false));
                if (!result.requestSent()) acknowledgedAt.remove(request);
                return entry.status();
            }
            if(messages.isAuditCommitted(request)) {
                awaitingAudit.remove(request);
                if(entry.status().state().terminal()){state.remove(request);acknowledgedAt.remove(request);}
            // 同一结果可能被接入线程反复取到，成功暂存后等待审计回执。
            } else if(!awaitingAudit.contains(request)) {
                messages.requireAudit(request);
                inbox.append(new com.company.project.domain.bo.telemetry.RunHistoryBo.Write(null,result.operation().deviceId(),0,
                        Instant.now(),null,null,null,java.util.List.of(),entry.command(),entry.status()));
                awaitingAudit.add(request);
            }
        }
        return entry.status();
    }
    /** 从在线 PLC 快照核对设备执行结果，并同步现场当前参数。 */
    @Override public synchronized boolean observe(com.company.project.domain.bo.plc.PlcDeviceSnapshotBo snapshot) {
        var group = snapshot.acquisition().group();
        if (group != Group.CONTROL && group != Group.LEGACY) return false;
        String target = snapshot.acquisition().requestId();
        var config=devices.activeDevice(snapshot.deviceId()).orElse(null);
        if(config==null || !java.util.Objects.equals(config.getConfigurationVersion(),snapshot.acquisition().mappingVersion()))return false;
        boolean integer = PlcParameterMapping.isInteger(config);
        boolean changed=false;
        for(var entry:state.entries()) {
            var command=entry.command();var receipt=entry.status();String request=command.requestId();
            Instant ack=acknowledgedAt.get(request);
            // 只处理同设备的待确认命令，要求快照晚于写结果且相关审计已处理。
            if(!command.deviceId().equals(snapshot.deviceId())||receipt.state()!=CleaningCommandStatusBo.State.UNCONFIRMED
                    || ack == null || !snapshot.sampledAt().isAfter(ack) || target != null && !target.equals(request)) continue;
            if (target == null && group == Group.CONTROL && !"BACKEND_RESTART".equals(receipt.code())) continue;
            if ("emergency_stop".equals(command.type()) && target != null) {
                if (snapshot.online() && snapshot.sampledAt().isBefore(command.expiresAt()) && confirmM15(snapshot)) {
                    String code = "PLC_EMERGENCY_WRITE_READBACK_CONFIRMED";
                    String message = "急停指令的现场写入读回一致。";
                    var success = new CleaningCommandStatusBo(request, command.commandId(), command.deviceId(), command.type(),
                            CleaningCommandStatusBo.State.SUCCEEDED, code, message, receipt.createdAt(), receipt.expiresAt(), Instant.now(), receipt.transport());
                    if (inbox != null) inbox.append(new com.company.project.domain.bo.telemetry.RunHistoryBo.Write(null,
                            snapshot.deviceId(), 0, Instant.now(), null, null, null, java.util.List.of(), command, success, false));
                    state.mark(request, success.state(), code, message);
                    acknowledgedAt.remove(request);
                    messages.finishVerification(request);
                }
                continue;
            }
            if (!"update_cleaning_parameters".equals(command.type()) || !snapshot.sampledAt().isBefore(command.expiresAt())) continue;
            var settings = (CleaningSettingsBo) command.parameters().get("settings");
            var transport=receipt.transport();
            if (settings.downSpeedMetersPerMinute() != null && (!integer || transport == null
                    || !transport.parameterDispatchConfirmed() || group != Group.CONTROL || !request.equals(target))) continue;
            PlcParameterMapping.Feedback feedback=null;
            CleaningSettingsBo observed;
            String detail=null;
            if (integer) {
                var expected=transport==null?null:transport.parameterWrites();
                if (expected==null || !snapshot.acquisition().readGroups().contains(PlcReadGroup.RUN_PARAMETERS)
                        || target==null && !"BACKEND_RESTART".equals(receipt.code())) continue;
                feedback=PlcParameterMapping.feedback(snapshot);
                if (!feedback.belongsTo(command.deviceId(),request,expected,transport.completedAt(),command.expiresAt())
                        || receipt.parameterFeedback()!=null && !feedback.sampledAt().isAfter(receipt.parameterFeedback().sampledAt())) continue;
                var differences=feedback.differences(expected,transport.completedAt());
                observed=PlcParameterMapping.decode(feedback).orElse(null);
                if (!transport.acknowledged() || transport.confirmedWrites()!=expected.writes().size())
                    detail="现场写入应答不完整，已确认 "+transport.confirmedWrites()+"/"+expected.writes().size()+" 个分量。";
                if (!differences.isEmpty())
                    detail=java.util.Objects.toString(detail,"")+String.join("，",differences)+"。";
                else if (observed==null) detail=java.util.Objects.toString(detail,"")+"现场运行参数组无有效读回。";
            } else {
                if (PlcParameterMapping.requiresIntegerLayout(config) || transport!=null && transport.parameterWrites()!=null) continue;
                observed=PlcSettingsCodec.decode(config,snapshot).orElse(null);
                if (observed==null || !settings.matchesRequested(observed)) continue;
            }
            if (awaitingAudit.contains(request)) {
                earlyReadbacks.merge(request,snapshot,(old,next)->next.sampledAt().isAfter(old.sampledAt())?next:old);
                continue;
            }
            if (detail!=null) {
                var evidence=receipt.withParameterFeedback(feedback,detail);
                if (audit!=null) audit.saveOperation(command,evidence);
                state.rememberFeedback(request,feedback,detail);
                continue;
            }
            String code = "PLC_SETTINGS_READBACK_CONFIRMED";
            String message = "已读取与请求一致的现场参数，当前生效值已确认";
            var success=new CleaningCommandStatusBo(request,command.commandId(),command.deviceId(),command.type(),
                    CleaningCommandStatusBo.State.SUCCEEDED,code,message,receipt.createdAt(),receipt.expiresAt(),Instant.now(),transport,feedback);
            if(audit!=null) {
                try {
                    // 参数确认同时校验保存版本并更新生效值，防止确认覆盖另一版本。
                    audit.confirmSettings(command,success,observed);
                } catch(org.springframework.dao.OptimisticLockingFailureException conflict) {
                    var rejected=new CleaningCommandStatusBo(request,command.commandId(),command.deviceId(),command.type(),
                            CleaningCommandStatusBo.State.FAILED,"FEEDBACK_VERSION_CHANGED","读回对应的保存版本已变化，请核对最新配置",receipt.createdAt(),receipt.expiresAt(),Instant.now(),transport,feedback);
                    audit.saveOperation(command,rejected);state.mark(request,rejected.state(),rejected.code(),rejected.message());
                    state.remove(request);acknowledgedAt.remove(request);messages.finishVerification(request);changed=true;continue;
                }
            }
            if (feedback!=null) state.rememberFeedback(request,feedback,message);
            state.mark(request,success.state(),code,message);
            if (audit != null) state.remove(request);
            acknowledgedAt.remove(request);
            messages.finishVerification(request);
            if (settings.topDwellSeconds() == null) observedSettings.remove(snapshot.deviceId());
            else observedSettings.put(snapshot.deviceId(), observed);
            lastConfigurationObservation.put(snapshot.deviceId(), snapshot.sampledAt());
            changed=true;
        }
        if (audit != null && snapshot.online() && target == null
                && (integer ? snapshot.acquisition().readGroups().contains(PlcReadGroup.RUN_PARAMETERS)
                        : !PlcParameterMapping.requiresIntegerLayout(config))
                && snapshot.sampledAt().isAfter(lastConfigurationObservation.getOrDefault(snapshot.deviceId(), Instant.MIN))) {
            // 即使没有平台命令，也同步现场直接修改后的有效参数。
            var feedback = integer ? PlcParameterMapping.feedback(snapshot) : null;
            var observed = integer ? PlcParameterMapping.observation(feedback) : PlcSettingsCodec.decode(config,snapshot);
            if(observed.isPresent()&&!observed.get().equals(observedSettings.get(snapshot.deviceId()))) {
                changed |= audit.observeSettings(snapshot.deviceId(),observed.get(),snapshot.sampledAt(),feedback);
                observedSettings.put(snapshot.deviceId(),observed.get());
            }
            if (observed.isPresent()) lastConfigurationObservation.put(snapshot.deviceId(), snapshot.sampledAt());
        }
        return changed;
    }
    private static boolean confirmM15(PlcDeviceSnapshotBo snapshot) {
        return snapshot.points().stream().anyMatch(point -> "emergencyWriteValue".equals(point.field())
                && point.valid() && ParameterWriteInterlock.is(point.rawValue(),1));
    }

    /** 持久化超时结果后释放登记，现场结果未知时可以由用户重新提交。 */
    @Override public synchronized void runTimeoutCycle() {
        state.expire(Instant.now(), earlyReadbacks.keySet());
        acknowledgedAt.keySet().removeIf(request -> state.find(request).map(e -> e.status().state().terminal()).orElse(true));
        if(audit==null)return;
        for(var entry:state.entries())if (java.util.Set.of("DEVICE_RESULT_TIMEOUT", "PLC_SETTINGS_READBACK_TIMEOUT").contains(entry.status().code()) || entry.status().code().endsWith("_STOP_UNCONFIRMED")) {
            String request = entry.command().requestId();
            audit.saveOperation(entry.command(),entry.status());
            if (!awaitingAudit.contains(request)) state.remove(request);
            acknowledgedAt.remove(request);
            messages.finishVerification(request);
        }
    }
}
