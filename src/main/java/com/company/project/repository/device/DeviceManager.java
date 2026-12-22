package com.company.project.repository.device;
import com.company.project.config.PlcAccessProperties;
import com.company.project.domain.bo.CleaningSystemTopologyBo;
import com.company.project.domain.bo.CleaningSettingsBo;
import com.company.project.domain.bo.StoredSettingsBo;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.PlcSettingsCodec;
import com.company.project.domain.bo.plc.PlcParameterMapping;
import com.company.project.domain.bo.plc.PlcReadGroup;
import com.company.project.domain.bo.telemetry.RunHistoryBo.AppliedForceSpeed;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalTime;
import com.company.project.repository.cleaning.CleaningDeviceDao;
import com.company.project.repository.cleaning.PlcPublishedConfigurationStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
/** 数据层设备管理：只保管采集事实、技术配置和档案，不生成系统业务状态。 */
@Component
public class DeviceManager {
    private final PlcAccessProperties properties;
    private final CleaningDeviceDao dao;
    @Autowired(required = false)
    private PlcPublishedConfigurationStore publishedConfigurations;
    private DisplayReadings displayReadings;

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void setDisplayReadings(DisplayReadings source) { displayReadings=source; }

    public Optional<DisplayReadings.View> displayGroup(String deviceId, PlcReadGroup group) {
        return displayReadings==null ? Optional.empty() : displayReadings.latest(deviceId,group);
    }

    private final Map<String, PlcDeviceSnapshotBo> snapshots = new ConcurrentHashMap<>();
    private final Map<String, PlcDeviceSnapshotBo> parameterSnapshots = new ConcurrentHashMap<>();
    private final Map<String, NavigableMap<Instant,PlcDeviceSnapshotBo>> parameterHistory = new HashMap<>();
    public DeviceManager(PlcAccessProperties properties, CleaningDeviceDao dao) {
        this.properties=properties; this.dao=dao;
    }
    /** 按设备与序号保存最新原始快照，落后的批次不会覆盖它。 */
    public void recordSnapshot(PlcDeviceSnapshotBo snapshot) {
        snapshots.compute(snapshot.deviceId(), (id, old) ->
                old == null || snapshot.sequence() > old.sequence() ? snapshot : old);
    }
    public synchronized void recordParameterSnapshot(PlcDeviceSnapshotBo snapshot) {
        parameterSnapshots.compute(snapshot.deviceId(), (id, old) ->
                old == null || snapshot.sequence() > old.sequence() ? snapshot : old);
        var history=parameterHistory.computeIfAbsent(snapshot.deviceId(),id->new TreeMap<>());
        history.put(snapshot.sampledAt(),snapshot);
        while (history.size()>64) history.pollFirstEntry();
    }

    /** 只采用该测量批之前、同一采集会话和点表的现场速度反馈。 */
    public synchronized AppliedForceSpeed forceSpeed(PlcDeviceSnapshotBo sample, PlcAccessProperties.Device definition) {
        if (!sample.online() || definition==null || sample.acquisition().mappingVersion()==null
                || sample.acquisition().sessionId()==null) return null;
        boolean mapped=definition.getPoints().stream().anyMatch(point->point.isEnabled() && point.getIndex()==1
                && "settingsSpeed".equals(point.getField()) && (point.getReadGroupKey()==PlcReadGroup.RUN_PARAMETERS
                || point.getReadGroupKey()==null));
        if (!mapped) return null;
        var policy=definition.collectionPolicy();
        long validityMs=policy.group(PlcReadGroup.RUN_PARAMETERS).intervalMs()+policy.requestTimeoutMs();
        if (sample.points().stream().anyMatch(DeviceManager::appliedSpeedPoint))
            return speedFrom(sample,sample.sampledAt(),validityMs);
        var history=parameterHistory.get(sample.deviceId());
        if (history==null) return null;
        // 失败的较新读回终止旧值的可采信区间。
        var prior=history.floorEntry(sample.sampledAt());
        if (prior==null) return null;
        var snapshot=prior.getValue();
        var a=sample.acquisition();var b=snapshot.acquisition();
        if (!snapshot.online() || !Objects.equals(a.sessionId(),b.sessionId())
                || !Objects.equals(a.mappingVersion(),b.mappingVersion()) || !Objects.equals(a.policyVersion(),b.policyVersion())) return null;
        return speedFrom(snapshot,sample.sampledAt(),validityMs);
    }

    private static boolean appliedSpeedPoint(PlcDeviceSnapshotBo.Point point) {
        return point.index()==1 && "settingsSpeed".equals(point.field());
    }

    private static AppliedForceSpeed speedFrom(PlcDeviceSnapshotBo snapshot,Instant cutoff,long validityMs) {
        return snapshot.points().stream().filter(point->appliedSpeedPoint(point)
                && point.valid() && point.value()!=null && point.value().signum()>0 && point.value().compareTo(BigDecimal.TEN)<=0
                && point.observedAt()!=null && !point.observedAt().isAfter(cutoff)
                && !point.observedAt().isBefore(cutoff.minusMillis(validityMs)))
                .map(point->new AppliedForceSpeed(point.value(),point.observedAt(),snapshot.acquisition().mappingVersion(),
                        snapshot.acquisition().policyVersion())).findFirst().orElse(null);
    }

    /** 读取现有参数快照，返回当前点表已确认的计划启动时间。 */
    public Optional<LocalTime> appliedStartTime(String deviceId) {
        var source = activeDevice(deviceId).orElse(null);
        var parameters = parameterSnapshots.get(deviceId);
        if (source == null || parameters == null
                || (source.getConfigurationVersion() != null
                    && !source.getConfigurationVersion().equals(parameters.acquisition().mappingVersion()))) {
            return Optional.empty();
        }
        return PlcSettingsCodec.decode(source, parameters).map(settings -> settings.startTime());
    }

    /** 设置页只读合并。当前批次不完整时按字段保留上次值，不改保存基线、命令回执或写入许可。 */
    public Optional<StoredSettingsBo> displaySettings(String deviceId, StoredSettingsBo stored, Instant now) {
        var definition=activeDevice(deviceId).orElse(null);
        var view=displayGroup(deviceId,PlcReadGroup.RUN_PARAMETERS);
        var batch=view.map(DisplayReadings.View::batch).orElseGet(()->parameterSnapshots.get(deviceId));
        if (definition==null || !PlcParameterMapping.isInteger(definition)) return Optional.empty();
        if (batch==null
                || !batch.online() || batch.sampledAt()==null || batch.sampledAt().isAfter(now)
                || !Objects.equals(definition.getConfigurationVersion(),batch.acquisition().mappingVersion())) {
            if (stored.applied()==null) return Optional.empty();
            var retained=new LinkedHashMap<>(stored.observations());
            for (String key:List.of("startTime","intervalSeconds","groupSpeedMetersPerMinute","topDwellSeconds","downSpeedMetersPerMinute")) {
                var old=retained.get(key);
                retained.put(key,new StoredSettingsBo.Observation(old==null?null:old.observedAt(),"LAST_KNOWN"));
            }
            return Optional.of(new StoredSettingsBo(stored.savedVersion(),stored.saved(),stored.appliedVersion(),
                    stored.applied(),stored.state(),stored.message(),stored.requestId(),stored.commandCode(),stored.receipt(),retained));
        }
        var runtime=snapshots.get(deviceId);
        var policy=definition.collectionPolicy();
        var group=policy.group(PlcReadGroup.RUN_PARAMETERS);
        boolean live=view.map(v->v.online() && v.batch()!=null).orElse(true)
                && group.enabled() && !batch.sampledAt().isBefore(now.minusMillis(group.intervalMs()+policy.requestTimeoutMs()))
                && (runtime==null || runtime.sampledAt().isBefore(batch.sampledAt()) || runtime.online()
                && Objects.equals(runtime.acquisition().sessionId(),batch.acquisition().sessionId())
                && Objects.equals(runtime.acquisition().mappingVersion(),batch.acquisition().mappingVersion()));
        // 参数组可能与其他组一起返回。旧点位不能借用本批时间变成新值。
        var cutoff=batch.sampledAt().minusMillis(group.intervalMs()+policy.requestTimeoutMs());
        var feedback=PlcParameterMapping.feedback(batch);
        var recent=feedback.readings().stream().filter(r->r.observedAt()!=null
                && !r.observedAt().isBefore(cutoff) && !r.observedAt().isAfter(batch.sampledAt())).toList();
        var observed=PlcParameterMapping.observation(new PlcParameterMapping.Feedback(feedback.source(),feedback.requestId(),
                feedback.mappingVersion(),feedback.policyVersion(),feedback.session(),feedback.sampledAt(),recent,feedback.quality())).orElse(null);
        var previous=stored.applied();
        var meta=new LinkedHashMap<>(stored.observations());
        class Readback {
            <T> T pick(String key,T value,T prior) {
                var old=meta.get(key);
                if (old!=null && old.observedAt()!=null && old.observedAt().isAfter(batch.sampledAt())) return prior;
                if (value==null) {
                    if (prior!=null) meta.put(key,new StoredSettingsBo.Observation(old==null?null:old.observedAt(),"LAST_KNOWN"));
                    return prior;
                }
                meta.put(key,new StoredSettingsBo.Observation(batch.sampledAt(),live?"GOOD":"LAST_KNOWN"));
                return value;
            }
        }
        var read=new Readback();
        var empty=new CleaningSettingsBo(null,null,null,null,null);
        var before=previous==null?empty:previous;
        var latest=observed==null?empty:observed;
        var applied=new CleaningSettingsBo(
                read.pick("startTime",latest.startTime(),before.startTime()),
                read.pick("intervalSeconds",latest.intervalSeconds(),before.intervalSeconds()),
                read.pick("groupSpeedMetersPerMinute",latest.groupSpeedMetersPerMinute(),before.groupSpeedMetersPerMinute()),
                read.pick("topDwellSeconds",latest.topDwellSeconds(),before.topDwellSeconds()),
                read.pick("downSpeedMetersPerMinute",latest.downSpeedMetersPerMinute(),before.downSpeedMetersPerMinute()));
        return Optional.of(new StoredSettingsBo(stored.savedVersion(),stored.saved(),
                Objects.equals(previous,applied)?stored.appliedVersion():null,applied.equals(empty)?null:applied,
                stored.state(),stored.message(),stored.requestId(),stored.commandCode(),stored.receipt(),meta));
    }

    public String topDwellReadbackQuality(String deviceId) {
        var source = activeDevice(deviceId).orElse(null);
        if (source == null || !PlcSettingsCodec.topDwellReadable(source)
                || PlcParameterMapping.requiresIntegerLayout(source) && !PlcParameterMapping.isInteger(source)) return "NOT_MAPPED";
        var snapshot = parameterSnapshots.get(deviceId);
        var runtime = snapshots.get(deviceId);
        if (snapshot == null || !snapshot.online()
                || source.getConfigurationVersion() != null
                    && !source.getConfigurationVersion().equals(snapshot.acquisition().mappingVersion())
                || runtime != null && !runtime.online() && runtime.sequence() > snapshot.sequence()) return "MISSING";
        if (snapshot.points().stream().noneMatch(p -> p.field()!=null
                && Set.of("settingsTopDwellRaw","settingsTopDwellHour","settingsTopDwellMinute").contains(p.field()))) return "MISSING";
        return PlcSettingsCodec.decodeTopDwell(source, snapshot) == null ? "INVALID" : "GOOD";
    }
    public Optional<PlcDeviceSnapshotBo> snapshot(String deviceId) { return Optional.ofNullable(snapshots.get(deviceId)); }
    /** 暴露当前启用设备的只读配置查询，供命令和业务换算使用。 */
    public Optional<PlcAccessProperties.Device> activeDevice(String deviceId) { return properties.activeDevice(deviceId); }
    public boolean topDwellMapped(String systemCode, String deviceId) {
        if (properties.isDatabaseConfiguration())
            return publishedConfigurations != null && publishedConfigurations.topDwellMapped(systemCode, deviceId);
        return activeDevice(deviceId).map(PlcSettingsCodec::topDwellMapped).orElse(false);
    }
    public Optional<PlcAccessProperties.Device> captureMapping(PlcDeviceSnapshotBo snapshot) {
        return properties.captureMapping(snapshot.deviceId(),snapshot.acquisition().mappingVersion());
    }
    public int commandCapacity() { return properties.getQueueCapacity(); }
    public Optional<CleaningSystemTopologyBo> topology(String deviceId) { return dao.findByDeviceId(deviceId); }
    public void saveTopology(CleaningSystemTopologyBo topology) { dao.insertNew(topology); }
}
