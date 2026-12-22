package com.company.project.service.cleaning;

import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.PlcReadGroup;
import com.company.project.infrastructure.logging.MaintenanceLog;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;

/** 原码异常按状态变化记录，工程量超限需持续 3 秒。仅作运维日志。 */
final class RopeLimitLog {
    private record Period(Instant start,Instant last,boolean reported) {}
    private final Map<String,Period> periods=new HashMap<>();
    private record RawState(Instant at,RopeRawReading kind) {}
    private final Map<Integer,RawState> readings=new HashMap<>();
    private String session;
    private Long mapping,policy;
    private static final BigDecimal LIMIT=new BigDecimal("1500");

    /** 仅供维护小结复用本次已确认的越限状态。缺测、过期或等待确认时不推断恢复。 */
    Boolean confirmedLimit(TelemetrySample.RopeSample rope,Instant frame){
        var at=rope.observedAt();
        if(!rope.valid()||rope.tension()==null||at==null||at.isAfter(frame)||at.isBefore(frame.minusSeconds(5)))return null;
        if(rope.tension().compareTo(LIMIT)<=0)return false;
        var p=periods.get(rope.winchId()+"/"+rope.sensorId());
        return p!=null&&p.reported()?Boolean.TRUE:null;
    }

    List<String> observe(PlcDeviceSnapshotBo raw,TelemetrySample sample) {
        return observe(raw,sample,null);
    }

    List<String> observe(PlcDeviceSnapshotBo raw,TelemetrySample sample,
                         com.company.project.config.PlcAccessProperties.Device mappingConfig) {
        var acq=raw.acquisition();
        if (!raw.online() || !Objects.equals(session,acq.sessionId()) || !Objects.equals(mapping,acq.mappingVersion())
                || !Objects.equals(policy,acq.policyVersion())) { periods.clear(); readings.clear(); }
        session=acq.sessionId();
        mapping=acq.mappingVersion();
        policy=acq.policyVersion();
        if (!raw.online() || !acq.readGroups().isEmpty() && !acq.readGroups().contains(PlcReadGroup.SENSOR_FORCE))
            return List.of();
        var lines=new ArrayList<String>();
        for (var point:raw.points()) {
            if (!"ropeTension".equals(point.field()) || point.rawValue()==null
                    || point.index()<1 || point.index()>8) continue;
            var at=point.observedAt()==null?raw.sampledAt():point.observedAt();
            if (at.isAfter(raw.sampledAt()) || at.isBefore(raw.sampledAt().minusSeconds(5))) continue;
            var prior=readings.get(point.index());
            if (prior!=null && !at.isAfter(prior.at())) continue;
            var kind=RopeRawReading.classify(point.rawValue());
            if (kind==RopeRawReading.NORMAL && !point.valid()) continue;
            readings.put(point.index(),new RawState(at,kind));
            if (prior==null?kind==RopeRawReading.NORMAL:kind==prior.kind()) continue;
            String register=mappingConfig==null?point.pointId():mappingConfig.getPoints().stream()
                    .filter(p->p.isEnabled() && Objects.equals(point.pointId(),p.getId()) && "ropeTension".equals(p.getField()))
                    .map(p->p.getSymbol()).filter(symbol->symbol!=null && !symbol.isBlank()).findFirst().orElse(point.pointId());
            String channel=Objects.toString(point.winchId(),"动力"+((point.index()+1)/2))+"/"
                    +Objects.toString(point.sensorId(),"传感器"+point.index())+"（"+register+"）";
            lines.add(channel+(kind==RopeRawReading.NORMAL?" 拉力传感器原值恢复":" 拉力传感器原值异常，"+kind.label)
                    +"，原值 "+point.rawValue().toPlainString()+"，有效范围 10～20000，观测于 "+MaintenanceLog.time(at));
        }
        if (session==null || !acq.readGroups().contains(PlcReadGroup.SENSOR_FORCE)) return lines;
        var seen=new HashSet<String>();
        for (var rope:sample.ropes()) {
            var at=rope.observedAt();
            if (rope.sensorId()==null || rope.sensorId().isBlank() || !rope.valid() || rope.tension()==null || at==null
                    || at.isAfter(raw.sampledAt()) || at.isBefore(raw.sampledAt().minusSeconds(5))) continue;
            String id=rope.winchId()+"/"+rope.sensorId();
            seen.add(id);
            var prior=periods.get(id);
            if (prior!=null && !at.isAfter(prior.last())) continue;
            if (prior!=null && at.isAfter(prior.last().plusSeconds(5))) prior=null;
            if (rope.tension().compareTo(LIMIT)<=0) {
                periods.remove(id);
                if (prior!=null && prior.reported()) lines.add(id+" 已恢复至 1.5 吨以内，观测于 "+MaintenanceLog.time(at));
                continue;
            }
            var start=prior==null?at:prior.start();
            boolean reported=prior!=null && prior.reported();
            if (!reported && !at.isBefore(start.plusSeconds(3))) {
                lines.add(id+" 拉力连续超过 1.5 吨满 3 秒，首次观测 "+MaintenanceLog.time(start)
                        +"，确认于 "+MaintenanceLog.time(at)+"，当前 "+rope.tension().movePointLeft(3).stripTrailingZeros().toPlainString()+" 吨");
                reported=true;
            }
            periods.put(id,new Period(start,at,reported));
        }
        periods.keySet().retainAll(seen);
        return lines;
    }
}
