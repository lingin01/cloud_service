package com.company.project.domain.bo.plc;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

public record FieldPointLog(String sourceCode,String session,long sequence,Long version,Instant observedAt,
                            String kind,Map<String,PointObservation> beforeState,Map<String,PointObservation> afterState,
                            Map<PlcReadGroup,GroupSnapshot> groups,Long mappingVersion,Set<PlcReadGroup> mainGroups,String requestId,
                            ScheduleSummary schedule) {
    /** 现场读数保留毫秒精度，长时间的信号按天、小时、分、秒显示。 */
    public static String durationText(long millis) {
        var duration=Duration.ofMillis(millis);
        var text=new StringBuilder();
        if (duration.toDays()>0) text.append(duration.toDays()).append("天");
        if (duration.toHoursPart()>0) text.append(duration.toHoursPart()).append("小时");
        if (duration.toMinutesPart()>0) text.append(duration.toMinutesPart()).append("分");
        if (millis%60_000!=0 || text.isEmpty())
            text.append(BigDecimal.valueOf(millis%60_000,3).stripTrailingZeros().toPlainString()).append("秒");
        return text.toString();
    }

    public FieldPointLog(String source,String session,long seq,Long version,Instant at,String kind,
                         Map<String,PointObservation> before,Map<String,PointObservation> after,
                         Map<PlcReadGroup,GroupSnapshot> groups,Long mappingVersion,Set<PlcReadGroup> mainGroups,String requestId) {
        this(source,session,seq,version,at,kind,before,after,groups,mappingVersion,mainGroups,requestId,null);
    }

    public record ScheduleSummary(Instant start,Instant end,long transitions,String first,String minimum,String maximum,
                                  String last,String confirmed,String reason) {
        public String description() {
            var fmt=java.time.format.DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSS")
                    .withZone(java.time.ZoneId.of("Asia/Shanghai"));
            return "启动时间波动（D20、D21），"+fmt.format(start)+" 至 "+fmt.format(end)
                    +"，变化 "+transitions+" 次，起始 "+first+"，最小 "+minimum+"，最大 "+maximum
                    +"，最后读到 "+last+"，最近稳定值 "+(confirmed==null?"尚未确认":confirmed)+"，"+reason;
        }
    }

    public boolean parameterPoint(String id) {
        var group=groups.get(PlcReadGroup.RUN_PARAMETERS);
        return requestId!=null && group!=null && group.points().stream().anyMatch(p->id.equals(p.pointId()));
    }
    public FieldPointLog(String source,String session,long seq,Long version,Instant at,String kind,
                         Map<String,PointObservation> before,Map<String,PointObservation> after,
                         Map<PlcReadGroup,GroupSnapshot> groups,Long mappingVersion,Set<PlcReadGroup> mainGroups) {
        this(source,session,seq,version,at,kind,before,after,groups,mappingVersion,mainGroups,null);
    }
    public FieldPointLog(String source,String session,long seq,Long version,Instant at,String kind,
                         Map<String,PointObservation> before,Map<String,PointObservation> after,
                         Map<PlcReadGroup,GroupSnapshot> groups) {
        this(source,session,seq,version,at,kind,before,after,groups,null,Set.of());
    }

    public record PointObservation(String rawValue,Instant observedAt,BigDecimal value,String unit,String timeBasis,PlcPointEvidence.LogMode logMode,
                                   Instant since,boolean interrupted) {
        public PointObservation(String rawValue,Instant observedAt,BigDecimal value,String unit,String timeBasis,PlcPointEvidence.LogMode logMode) {
            this(rawValue,observedAt,value,unit,timeBasis,logMode,observedAt,false);
        }
        public PointObservation continuedFrom(PointObservation previous,boolean gap) {
            return new PointObservation(rawValue,observedAt,value,unit,timeBasis,logMode,previous.since(),gap || previous.interrupted());
        }
        public PointObservation(String rawValue,Instant observedAt) { this(rawValue,observedAt,null,null,null,null); }
    }
    public record RawPoint(String pointId,String field,int index,String winchId,String componentId,
                           String symbol,Integer address,Integer functionCode,String dataType,
                           BigDecimal rawValue,Instant observedAt,String quality,String interpretation,
                           String timeBasis,String rawUnit,String encoding,String byteOrder,BigDecimal scale,BigDecimal offset) {}
    public record ConvertedPoint(String pointId,BigDecimal value,String unit,BigDecimal heightMeters) {}
    public record GroupSnapshot(String session,long sequence,Long version,Instant observedAt,
                                List<RawPoint> points,List<ConvertedPoint> interpreted,Long mappingVersion,
                                Instant batchObservedAt) {}
}
