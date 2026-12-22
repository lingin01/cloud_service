package com.company.project.presentation.web;

import com.company.project.domain.bo.plc.FieldPointLog.ConvertedPoint;
import com.company.project.domain.bo.plc.FieldPointLog.GroupSnapshot;
import com.company.project.domain.bo.plc.FieldPointLog.RawPoint;
import com.company.project.domain.bo.plc.PlcReadGroup;
import com.company.project.info.buffer.plc.PlcMessageBuffer;
import com.company.project.service.CleaningStatisticsService;
import com.company.project.service.cleaning.FieldPointLogService;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
public class PlcDiagnosticQueryService {
    private final PageAccess access;
    private final PlcMessageBuffer buffer;
    private final CleaningStatisticsService statistics;

    public PlcDiagnosticQueryService(PageAccess access,PlcMessageBuffer buffer,CleaningStatisticsService statistics) {
        this.access=access;
        this.buffer=buffer;
        this.statistics=statistics;
    }

    public record Diagnostic(String systemCode,String sourceCode,String protocol,boolean online,Instant observedAt,
                             Long mappingVersion,Long policyVersion,Map<String,String> runState,List<Group> groups,
                             @JsonInclude(JsonInclude.Include.ALWAYS) Boolean fieldLogEnabled,boolean fieldLogConfirmed) { }
    public record Group(PlcReadGroup group,String quality,Instant observedAt,Instant batchObservedAt,int pointCount,
                        List<Point> points) { }
    public record Point(RawPoint raw,ConvertedPoint converted) { }

    public Diagnostic realtime(String system,String requestedSource,PlcReadGroup selected,String deviceCode,
                               String pointId,Authentication auth) {
        SuperBehaviorLogQueryService.requireSuper(auth);
        var resolved=access.resolve(system,null,"field-log:read",auth);
        String source=resolved.context().deviceId();
        SuperBehaviorLogQueryService.checkSource(source,requestedSource);
        String device=deviceCode==null?null:access.winch(resolved.system(),deviceCode).winchId();
        var current=buffer.diagnostic(source).orElse(null);
        var groups=new ArrayList<Group>();
        var run=new HashMap<String,String>();
        for (var group:PlcReadGroup.values()) {
            var frame=current==null?null:current.groups().get(group);
            var values=frame==null?null:FieldPointLogService.groupSnapshots(frame).get(group);
            if (group==PlcReadGroup.RUN_STATE && values!=null && current.latest().online()) {
                for (var point:values.points())
                    if ("GOOD".equals(point.quality()) && point.field()!=null && point.rawValue()!=null)
                        run.put(point.field(),point.rawValue().toPlainString());
            }
            if (selected!=null && selected!=group) continue;
            var matches=values==null?List.<RawPoint>of():values.points().stream()
                    .filter(p->(device==null || device.equals(p.winchId())) && (pointId==null || pointId.equals(p.pointId())))
                    .toList();
            String quality=values==null?"UNCONFIRMED":!current.latest().online()?"LAST_KNOWN":
                    matches.isEmpty()?"UNCONFIRMED":matches.stream().allMatch(p->"GOOD".equals(p.quality()))?"GOOD":"PARTIAL";
            groups.add(new Group(group,quality,values==null?null:values.observedAt(),
                    values==null?null:values.batchObservedAt(),matches.size(),
                    selected==null || values==null?List.of():points(values,matches)));
        }
        var latest=current==null?null:current.latest();
        var fieldLog = FieldLogState.current(statistics, source);
        return new Diagnostic(system,source,"MODBUS_TCP",latest!=null && latest.online(),latest==null?null:latest.sampledAt(),
                latest==null?null:latest.acquisition().mappingVersion(),latest==null?null:latest.acquisition().policyVersion(),
                Map.copyOf(run),List.copyOf(groups),fieldLog.enabled(),fieldLog.confirmed());
    }

    private static List<Point> points(GroupSnapshot group,List<RawPoint> matched) {
        var converted=new HashMap<String,ConvertedPoint>();
        for (var point:group.interpreted()) converted.put(point.pointId(),point);
        return matched.stream().map(point->new Point(point,converted.get(point.pointId()))).toList();
    }
}
