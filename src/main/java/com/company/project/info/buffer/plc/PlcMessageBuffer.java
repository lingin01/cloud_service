package com.company.project.info.buffer.plc;

import com.company.project.domain.bo.plc.*;
import com.company.project.domain.message.Message;
import com.company.project.dto.plc.PlcReadSnapshotDto;
import org.springframework.stereotype.Component;
import java.util.*;

/** 有界消息中心。结果占用预留容量直到分发成功，网络线程不等待消费者腾位。 */
@Component
public class PlcMessageBuffer {
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(PlcMessageBuffer.class);
    private final Map<String,Long> gaps=new HashMap<>();
    private record Queued(Message<PlcOperationBo> message, long order) { }
    // 急停优先，同优先级按入队顺序取出。
    private final PriorityQueue<Queued> outgoing = new PriorityQueue<>(Comparator.<Queued>comparingInt(q -> q.message().priority()).reversed().thenComparingLong(Queued::order));
    // 入队时为写结果预留容量，直到结果消费完成才释放。
    private final Map<String, String> reserved = new HashMap<>();
    private final Set<String> maintenanceSources = new HashSet<>();
    private final Set<String> resultReady = new HashSet<>();
    private final Set<String> auditRequired = new HashSet<>();
    private final Set<String> auditCommitted = new HashSet<>();
    private final ArrayDeque<Message<PlcOperationResultBo>> emergencyResults = new ArrayDeque<>();
    private final ArrayDeque<Message<PlcOperationResultBo>> results = new ArrayDeque<>();
    private final Map<String, Message<PlcReadSnapshotDto>> snapshots = new LinkedHashMap<>();
    private final ArrayDeque<Message<PlcReadSnapshotDto>> orderedSnapshots = new ArrayDeque<>();
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private PlcHistorySpool historySpool;
    private static final int CRITICAL_CAPACITY = 512;
    private final Map<PlcAcquisition.Group, ArrayDeque<Message<PlcReadSnapshotDto>>> critical = Map.of(
            PlcAcquisition.Group.ALARM, new ArrayDeque<>(), PlcAcquisition.Group.CONTROL, new ArrayDeque<>());
    private final Set<String> finishedVerifications = new LinkedHashSet<>();
    private long order;
    private boolean accepting = true;

    /** 拒绝重复请求、已关闭的入口或超出容量的命令。 */
    public synchronized boolean offer(Message<PlcOperationBo> message, int capacity) {
        if (!accepting || maintenanceSources.contains(message.payload().deviceId()) || reserved.size() >= capacity
                || reserved.putIfAbsent(message.payload().requestId(), message.payload().deviceId()) != null) return false;
        outgoing.add(new Queued(message, ++order));
        return true;
    }
    public synchronized void setCommunicationBlocked(String source, boolean blocked) {
        if (!blocked) {
            maintenanceSources.remove(source);
            return;
        }
        maintenanceSources.add(source);
        for (var entry : outgoing.stream().filter(q -> source.equals(q.message().payload().deviceId())).toList()) {
            outgoing.remove(entry);
            offerResult(new PlcOperationResultBo(entry.message().payload(), false, false, 0,
                    "PLC_COMMUNICATION_MAINTENANCE"));
        }
    }
    public synchronized boolean communicationBlocked(String source) { return maintenanceSources.contains(source); }
    public synchronized boolean hasPendingCommunication(String source) {
        return reserved.containsValue(source) || snapshots.containsKey(source)
                || historySpool!=null && historySpool.pending(source)
                || orderedSnapshots.stream().anyMatch(message -> source.equals(message.deviceId()))
                || critical.values().stream().anyMatch(queue ->
                queue.stream().anyMatch(message -> source.equals(message.deviceId())));
    }
    public synchronized Message<PlcOperationBo> pollOperation() {
        Queued next = outgoing.poll();
        return next == null ? null : next.message();
    }
    public synchronized Message<PlcOperationBo> pollEmergency() {
        return emergencyWaiting() ? outgoing.poll().message() : null;
    }
    public synchronized boolean emergencyWaiting() {
        var next = outgoing.peek();
        return next != null && next.message().payload().emergency();
    }
    public synchronized void finishVerification(String request) {
        if (finishedVerifications.size() < 4096) finishedVerifications.add(request);
    }
    public synchronized List<String> takeFinishedVerifications() {
        var result = List.copyOf(finishedVerifications);
        finishedVerifications.clear();
        return result;
    }
    public synchronized boolean hasCriticalCapacity(PlcAcquisition.Group group) {
        return critical.get(group).size() < CRITICAL_CAPACITY;
    }
    public synchronized Message<PlcReadSnapshotDto> peekCritical(PlcAcquisition.Group group) {
        return critical.get(group).peekFirst();
    }
    public synchronized void completeCritical(PlcAcquisition.Group group, String id) {
        var queue = critical.get(group);
        var head = queue.peekFirst();
        if (head == null || !head.messageId().equals(id)) throw new IllegalStateException("PLC 关键采集确认顺序不一致");
        queue.removeFirst();
    }
    /** 只检查目标设备尚在队列中的急停，供采集和普通写入让行。 */
    public synchronized boolean emergencyWaiting(String deviceId) {
        return outgoing.stream().anyMatch(q -> q.message().payload().emergency()
                && q.message().deviceId().equals(deviceId));
    }
    /** 每个已预留请求只允许登记一次写结果。 */
    public synchronized void offerResult(PlcOperationResultBo result) {
        if (!reserved.containsKey(result.operation().requestId())) throw new IllegalStateException("无预留位置的写结果");
        if (!resultReady.add(result.operation().requestId())) return;
        var queue = result.operation().emergency() ? emergencyResults : results;
        queue.addLast(Message.create(result.operation().requestId(), result.operation().deviceId(),
                Message.Type.PLC_WRITE_RESULT, result.operation().emergency() ? 100 : 10, null, result));
    }
    public synchronized Message<PlcOperationResultBo> peekResult() {
        return emergencyResults.isEmpty() ? results.peekFirst() : emergencyResults.peekFirst();
    }
    /** 急停优先，返回当前有界缓冲的快照供分发线程逐条处理。 */
    public synchronized List<Message<PlcOperationResultBo>> pendingResults() {
        var pending = new ArrayList<>(emergencyResults);
        pending.addAll(results);
        return List.copyOf(pending);
    }

    /** 校验自己的结果身份，审计成功后释放该请求，其他请求独立推进。 */
    public synchronized boolean completeResult(String messageId) {
        var current = java.util.stream.Stream.concat(emergencyResults.stream(),results.stream())
                .filter(message -> message.messageId().equals(messageId)).findFirst()
                .orElseThrow(() -> new IllegalStateException("写结果消费关联错误"));
        String requestId=current.payload().operation().requestId();
        if (auditRequired.contains(requestId) && !auditCommitted.contains(requestId)) return false;
        (current.payload().operation().emergency() ? emergencyResults : results).remove(current);
        reserved.remove(requestId);
        resultReady.remove(requestId);
        auditRequired.remove(requestId);
        auditCommitted.remove(requestId);
        return true;
    }
    public synchronized void requireAudit(String requestId) { auditRequired.add(requestId); }
    public synchronized void auditCommitted(String requestId) { if(reserved.containsKey(requestId))auditCommitted.add(requestId); }
    public synchronized boolean isAuditCommitted(String requestId) { return auditCommitted.contains(requestId); }
    public record DiagnosticSnapshot(PlcReadSnapshotDto latest,Map<PlcReadGroup,PlcReadSnapshotDto> groups) {}
    private final Map<String,DiagnosticSnapshot> diagnostics = new LinkedHashMap<>();

    /** 实时诊断与历史保留分别维护，最新视图只接收较新的采集身份。 */
    public synchronized void recordDiagnostic(PlcReadSnapshotDto snapshot) {
        var previous=diagnostics.get(snapshot.deviceId());
        if (previous!=null) {
            Long received=snapshot.acquisition().mappingVersion();
            Long current=previous.latest().acquisition().mappingVersion();
            int versionOrder=received==null || current==null ? 0 : received.compareTo(current);
            if (versionOrder<0 || versionOrder==0 && snapshot.sequence()<=previous.latest().sequence()) return;
        }
        if (previous==null && diagnostics.size()>=64) diagnostics.remove(diagnostics.keySet().iterator().next());
        var groups=new EnumMap<PlcReadGroup,PlcReadSnapshotDto>(PlcReadGroup.class);
        if (previous!=null && Objects.equals(snapshot.acquisition().sessionId(),previous.latest().acquisition().sessionId())
                && Objects.equals(snapshot.acquisition().mappingVersion(),previous.latest().acquisition().mappingVersion()))
            groups.putAll(previous.groups());
        if (snapshot.online())
            snapshot.acquisition().readGroups().forEach(group->{
                var prior=groups.get(group);
                if (group!=PlcReadGroup.FAULT_STATUS || prior==null
                        || !Objects.equals(prior.acquisition().policyVersion(),snapshot.acquisition().policyVersion())) {
                    groups.put(group,snapshot);
                    return;
                }
                // 主故障、快速输入和其他现场点分批到达。仅诊断视图按点位合并，保留各自的读取时间。
                var received = new HashSet<String>();
                snapshot.points().forEach(p -> received.add(p.pointId()));
                var combined=new java.util.ArrayList<>(snapshot.points());
                prior.points().stream().filter(p->!received.contains(p.pointId())
                        && p.readGroup(prior.acquisition().group())==group).forEach(combined::add);
                groups.put(group,new PlcReadSnapshotDto(snapshot.deviceId(),true,snapshot.sequence(),
                        snapshot.sampledAt(),combined,snapshot.operationModeAligned(),snapshot.operationModeObservedAt(),
                        snapshot.acquisition()));
            });
        diagnostics.put(snapshot.deviceId(),new DiagnosticSnapshot(snapshot,Map.copyOf(groups)));
    }

    /** 仅复制有上限的快照引用。格式化、日志和磁盘操作均在释放锁后完成。 */
    // 与已有快照使用同一把短锁。锁内只累加数值，格式化和写盘留给定时任务。
    private static final class Counts { long online,offline,missing,invalid,rejected; }
    public record Intake(long online,long offline,long missing,long invalid,long rejected){}
    private final Map<String,Counts> window=new HashMap<>();
    public synchronized Map<String,Intake> takeIntake(){
        var result=new HashMap<String,Intake>();
        window.forEach((id,c)->result.put(id,new Intake(c.online,c.offline,c.missing,c.invalid,c.rejected)));
        window.clear();
        return result;
    }
    public synchronized Map<String,DiagnosticSnapshot> diagnosticProgress() { return Map.copyOf(diagnostics); }

    public synchronized Optional<DiagnosticSnapshot> diagnostic(String source) {
        return Optional.ofNullable(diagnostics.get(source));
    }

    /** 实时最新帧允许合并；不能用此通道代替后续有序轮次／历史事件队列。 */
    public synchronized void offerSnapshot(PlcReadSnapshotDto snapshot) {
        var queue = critical.get(snapshot.acquisition().group());
        if (queue != null) {
            if (queue.size() >= CRITICAL_CAPACITY) throw new IllegalStateException("PLC 关键采集队列已满");
            queue.addLast(Message.create(snapshot.acquisition().requestId(), snapshot.deviceId(),
                    Message.Type.DEVICE_SNAPSHOT, 0, null, snapshot));
            return;
        }
        if (!snapshots.containsKey(snapshot.deviceId()) && snapshots.size() >= 64)
            throw new IllegalStateException("设备快照来源超出配置容量");
        if (!snapshot.acquisition().stateOnly()) snapshots.put(snapshot.deviceId(), Message.create(null, snapshot.deviceId(),
                Message.Type.DEVICE_SNAPSHOT, 0, null, snapshot));
        var ordered=Message.create(null, snapshot.deviceId(), Message.Type.DEVICE_SNAPSHOT,0,null,snapshot);
        boolean accepted;
        if (historySpool!=null) accepted=historySpool.offer(ordered);
        else {
            accepted=orderedSnapshots.size()<4096;
            if (accepted) orderedSnapshots.addLast(ordered);
        }
        // 最新值已发布。历史容量耗尽时保留未确认的队首，按来源记录缺口。
        String source=snapshot.deviceId();
        var counts=window.computeIfAbsent(source,k->new Counts());
        if(snapshot.online())counts.online++;else counts.offline++;
        if(!accepted)counts.rejected++;
        if(snapshot.points()!=null){
            boolean partial=false;
            for(var point:snapshot.points())if(!point.valid()){counts.invalid++;partial=true;}
            if(partial)counts.missing++;
        }
        if (!accepted) {
            long count=gaps.merge(source,1L,Long::sum);
            if (count==1 || count%1000==0)
                log.error("PLC实时继续，历史未接收 来源={} 会话={} 序号={} 时间={} 连续缺口批数={}",
                        source,snapshot.acquisition().sessionId(),snapshot.sequence(),snapshot.sampledAt(),count);
        } else {
            Long missed=gaps.remove(source);
            if (missed!=null) log.warn("PLC历史恢复接收 来源={} 会话={} 序号={} 时间={} 缺口批数={}，需核对历史完整性",
                    source,snapshot.acquisition().sessionId(),snapshot.sequence(),snapshot.sampledAt(),missed);
        }
    }
    public synchronized boolean hasSnapshotCapacity() { return historySpool!=null ? historySpool.capacity() : orderedSnapshots.size() < 4096; }
    public synchronized boolean hasOrderedSnapshots() { return historySpool!=null ? historySpool.pending() : !orderedSnapshots.isEmpty(); }
    public synchronized Set<String> pendingHistorySources() {
        if (historySpool != null) return historySpool.pendingSources();
        var sources = new HashSet<String>();
        for (var snapshot : orderedSnapshots) sources.add(snapshot.deviceId());
        return Set.copyOf(sources);
    }
    public Message<PlcReadSnapshotDto> peekOrderedSnapshot() {
        if(historySpool!=null) return historySpool.peek();
        synchronized(this) { return orderedSnapshots.peekFirst(); }
    }
    public boolean hasPersistentHistory() { return historySpool!=null; }
    public void beginSnapshot(String messageId) {
        if (historySpool != null) historySpool.begin(messageId);
    }
    /** 只确认有序队首，实时通道独立取走最新批次。 */
    public void completeProcessedSnapshot(String messageId) {
        if(historySpool!=null)historySpool.complete(messageId,true);
        else completeSnapshot(messageId);
    }
    public void completeSnapshot(String messageId) {
        if(historySpool!=null) { historySpool.complete(messageId); return; }
        synchronized(this) {
            var next = orderedSnapshots.peekFirst();
            if (next == null || !next.messageId().equals(messageId)) throw new IllegalStateException("采集确认顺序不一致");
            orderedSnapshots.removeFirst();
        }
    }
    /** 一次性取出每台设备当前可用的最新帧。 */
    public synchronized List<Message<PlcReadSnapshotDto>> takeSnapshots() {
        List<Message<PlcReadSnapshotDto>> values = List.copyOf(snapshots.values());
        snapshots.clear();
        return values;
    }
    public synchronized void stopAccepting() { accepting = false; }
}
