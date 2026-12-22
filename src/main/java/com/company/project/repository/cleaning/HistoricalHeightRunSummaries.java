package com.company.project.repository.cleaning;

import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.telemetry.RunHistoryBo.*;
import com.fasterxml.jackson.core.type.TypeReference;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;

import static com.company.project.repository.cleaning.SchemaJdbc.*;
import static com.company.project.repository.cleaning.SummaryDataStore.*;

/** 根据确定的旧帧和回算帧整轮更新高度派生值。调用方已锁定系统和轮次。 */
final class HistoricalHeightRunSummaries {
    private static final String REPRESENTATIVE_TOTAL="SYSTEM/SAVED_05M_ROPE_TOTAL";
    private final SchemaJdbc db;
    private final RunDataStore runs;
    private final SummaryDataStore summaries;

    private final HistoricalCalculations.Summaries calculations;

    HistoricalHeightRunSummaries(SchemaJdbc db,RunDataStore runs,HistoricalCalculations.Summaries calculations) {
        this.calculations=calculations;
        this.db=db;
        this.runs=runs;
        this.summaries=new SummaryDataStore(db,runs);
    }

    record Prepared(Map<String,Measure> measures,Map<String,Extremum> extrema,
                    Map<String,StartPoint> starts,Set<LocalDate> affectedDays) {
        Prepared {
            measures=Map.copyOf(measures);
            extrema=Map.copyOf(extrema);
            starts=Map.copyOf(starts);
            affectedDays=Set.copyOf(affectedDays);
        }
    }

    static Prepared prepare(Run run,List<SavedFrame> originals,List<SavedFrame> rebuilt) {
        if (!run.pendingHeightFrames().isEmpty()) throw unavailable("旧轮仍有未封口的高度缓存");
        var evidence=new Evidence(originals,rebuilt);
        var measures=new LinkedHashMap<String,Measure>();
        var days=new LinkedHashSet<>(evidence.days);
        for (var entry:run.measures().entrySet()) {
            if (REPRESENTATIVE_TOTAL.equals(entry.getKey())) continue;
            var metric=Metric.of(entry.getKey());
            var baseline=entry.getValue();
            var corrected=evidence.measure(metric,baseline);
            measures.put(entry.getKey(),corrected);
            if (!corrected.equals(baseline) && metric.day()!=null) days.add(metric.day());
        }
        var extrema=new LinkedHashMap<String,Extremum>();
        run.extrema().forEach((key,value)->extrema.put(key,evidence.extremum(value)));
        var starts=new LinkedHashMap<String,StartPoint>();
        run.startPoints().forEach((device,value)->starts.put(device,evidence.start(run.recordCode(),device,value)));
        if (!days.isEmpty()) days.add(run.startedAt().atZone(BUSINESS_ZONE).toLocalDate());
        return new Prepared(measures,extrema,starts,days);
    }

    void repair(long site,long runId,Run run,List<SavedFrame> originals,List<SavedFrame> rebuilt) {
        var prepared=prepare(run,originals,rebuilt);
        if (prepared.affectedDays().isEmpty()) return;
        String system=db.systemKey(run.deviceId());
        var order=Comparator.comparing(Height::scopeId).thenComparing(Height::source).thenComparing(Height::targetHeight);
        var actual=calculations.heights(system,run,rebuilt,true).stream().sorted(order).toList();
        var display=calculations.heights(system,run,rebuilt,false).stream().sorted(order).toList();
        for (var height:java.util.stream.Stream.concat(actual.stream(),display.stream()).toList()) {
            if (runs.scope(site,height.scopeId(),height.source())==null)
                throw unavailable("无法确定单轮高度汇总的设备 " + height.scopeId());
        }
        boolean changedStart=!prepared.starts().equals(run.startPoints());
        if (changedStart) confirmCurveReference(site,runId,run.startPoints());
        var columns=args("site",site,"run",runId,"measures",db.json(prepared.measures()),
                "extrema",db.json(prepared.extrema()),"starts",db.json(prepared.starts()),"changedStart",changedStart,
                "profile",db.json(run.actualForceDisplay()?actual:display));
        int rows=db.jdbc.update("""
                UPDATE run_record
                SET runtime_snapshot=JSON_SET(runtime_snapshot,'$.measures',CAST(:measures AS JSON),
                    '$.extrema',CAST(:extrema AS JSON),'$.startPoints',CAST(:starts AS JSON)),
                    run_evidence=CASE WHEN JSON_CONTAINS_PATH(run_evidence,'one','$.extrema')=1
                        THEN JSON_SET(run_evidence,'$.extrema',CAST(:extrema AS JSON)) ELSE run_evidence END,
                    curve_reference=CASE WHEN :changedStart AND curve_reference IS NOT NULL
                        THEN CAST(:starts AS JSON) ELSE curve_reference END,
                    height_snapshot=CAST(:profile AS JSON),summary_version=summary_version+1
                WHERE id=:run AND system_id=:site AND state='ENDED' AND runtime_pending_owner IS NULL AND deleted=0 AND voided_at IS NULL
                """,columns);
        if (rows!=1) throw unavailable("运行已变更，无法发布回算摘要");
        updateMetrics(site,runId,run.measures(),prepared.measures());
        summaries.replaceRunHeightBasis(site,runId,run,actual,ACTUAL);
        summaries.replaceRunHeightBasis(site,runId,run,display,DISPLAY);
        db.jdbc.update("""
                DELETE FROM run_height_summary WHERE system_id=:site AND run_id=:run AND scope='SYSTEM'
                  AND scope_id=:site AND metric_code='ROPE_TOTAL' AND value_basis='DISPLAY' AND aggregation_key=:key
                """,args("site",site,"run",runId,"key",RunDataStore.SAVED_05M));
        db.jdbc.update("""
                DELETE FROM run_metric_summary WHERE run_id=:run AND scope='SYSTEM' AND scope_id=:site
                  AND metric_code='ROPE_TOTAL' AND value_basis='DISPLAY' AND aggregation_key=:key
                """,args("site",site,"run",runId,"key",RunDataStore.SAVED_05M));
        runs.finishRepresentativeTotals(run);
    }

    private void confirmCurveReference(long site,long runId,Map<String,StartPoint> start) {
        String curve=db.jdbc.queryForObject("SELECT curve_reference FROM run_record WHERE id=:run AND system_id=:site",
                args("site",site,"run",runId),String.class);
        if (curve==null) return;
        Map<String,StartPoint> stored;
        try {
            stored=db.mapper.readValue(curve,new TypeReference<>() {});
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            throw unavailable("已存曲线参考无法读取");
        }
        if (!stored.equals(start)) throw unavailable("起点快照与已存曲线参考不一致");
    }

    private void updateMetrics(long site,long runId,Map<String,Measure> old,Map<String,Measure> corrected) {
        for (var entry:corrected.entrySet()) {
            var metric=Metric.of(entry.getKey());
            var value=entry.getValue();
            if (metric.day()!=null || "BATCH".equals(metric.name()) || value.equals(old.get(entry.getKey()))) continue;
            var scope=runs.scope(site,metric.scope(),metric.name());
            if (scope==null) throw unavailable("找不到汇总指标对应的设备 " + entry.getKey());
            var p=args("run",runId,"scope",scope.kind(),"scopeId",scope.id(),"metric",scope.metric(),
                    "basis",metric.display()?DISPLAY:ACTUAL,"group",RUN_PARTICIPANTS,"isHeight",metric.isHeight(),
                    "sum",value.sum(),"min",value.minimum(),"max",value.maximum(),"low",db.json(value.minimumHeight()),
                    "high",db.json(value.maximumHeight()));
            db.jdbc.update("""
                    UPDATE run_metric_summary
                    SET sum_value=CASE WHEN :isHeight THEN :sum ELSE sum_value END,
                        min_value=CASE WHEN :isHeight THEN :min ELSE min_value END,
                        max_value=CASE WHEN :isHeight THEN :max ELSE max_value END,
                        min_evidence=CASE WHEN :low IS NULL THEN min_evidence
                          ELSE JSON_SET(COALESCE(min_evidence,JSON_OBJECT()),'$.height',CAST(:low AS JSON)) END,
                        max_evidence=CASE WHEN :high IS NULL THEN max_evidence
                          ELSE JSON_SET(COALESCE(max_evidence,JSON_OBJECT()),'$.height',CAST(:high AS JSON)) END
                    WHERE run_id=:run AND scope=:scope AND scope_id=:scopeId AND metric_code=:metric
                      AND value_basis=:basis AND aggregation_key=:group
                    """,p);
        }
    }

    private record Metric(LocalDate day,String scope,String name,boolean display) {
        static Metric of(String key) {
            var parts=key.split("/");
            if (parts.length!=2 && parts.length!=3) throw unavailable("无法识别旧指标 " + key);
            var name=parts[parts.length-1];
            return new Metric(parts.length==3?LocalDate.parse(parts[0]):null,parts[parts.length-2],
                    name.startsWith("DISPLAY_")?name.substring("DISPLAY_".length()):name,name.startsWith("DISPLAY_"));
        }
        int slot() { return scope.matches("W[1-9][0-9]*")?Integer.parseInt(scope.substring(1)):-1; }
        boolean isHeight() { return "HEIGHT".equals(name); }
    }

    private record Pair(SavedFrame before,SavedFrame after) {}

    private static final class Evidence {
        private final Map<String,Pair> batches=new LinkedHashMap<>();
        private final Map<Long,List<Pair>> byTime=new HashMap<>();
        private final Set<Integer> changedSlots=new HashSet<>();
        private final Set<String> changedDevices=new HashSet<>();
        private final Set<LocalDate> days=new LinkedHashSet<>();

        Evidence(List<SavedFrame> originals,List<SavedFrame> rebuilt) {
            var corrected=new LinkedHashMap<String,SavedFrame>();
            for (var frame:rebuilt) {
                if (corrected.put(frame.sampleKey(),frame)!=null) throw unavailable("回算帧标识重复");
            }
            for (var before:originals) {
                var after=corrected.remove(before.sampleKey());
                if (after==null || before.sequence()!=after.sequence() || !before.sampledAt().equals(after.sampledAt())
                        || !Objects.equals(before.recordCode(),after.recordCode())
                        || before.sample().winches().size()!=after.sample().winches().size())
                    throw unavailable("无法逐批对应原始和回算帧");
                var pair=new Pair(before,after);
                if (batches.put(before.sampleKey(),pair)!=null) throw unavailable("原始帧标识重复");
                byTime.computeIfAbsent(before.sampledAt().toEpochMilli(),unused->new ArrayList<>()).add(pair);
                boolean changed=!before.selections().equals(after.selections());
                for (int index=0;index<before.sample().winches().size();index++) {
                    var first=before.sample().winches().get(index);
                    var next=after.sample().winches().get(index);
                    if (!Objects.equals(first.winchId(),next.winchId())) throw unavailable("同批动力设备身份已改变");
                    if (!equal(first.heightMeters(),next.heightMeters())) {
                        changedSlots.add(index+1);
                        changedDevices.add(first.winchId());
                        changed=true;
                    }
                }
                if (changed) days.add(before.sampledAt().atZone(BUSINESS_ZONE).toLocalDate());
            }
            if (!corrected.isEmpty()) throw unavailable("回算增加了未关联的采样");
        }

        Measure measure(Metric metric,Measure before) {
            int slot=metric.slot();
            boolean system="SYSTEM".equals(metric.scope());
            if (system?changedSlots.isEmpty():!changedSlots.contains(slot)) return before;
            if (metric.isHeight()) return heightMeasure(metric,before);
            BigDecimal min=at(metric,before.minimumAt(),before.minimumHeight(),before.minimum());
            BigDecimal max=at(metric,before.maximumAt(),before.maximumHeight(),before.maximum());
            return new Measure(before.sum(),before.count(),before.minimum(),before.maximum(),before.minimumAt(),
                    before.maximumAt(),min,max,before.firstAt(),before.lastAt());
        }

        private Measure heightMeasure(Metric metric,Measure original) {
            Measure before=null,after=null;
            for (var pair:batches.values()) {
                Instant at=pair.before().sampledAt();
                if (metric.day()!=null && !metric.day().equals(at.atZone(BUSINESS_ZONE).toLocalDate())) continue;
                if (original.firstAt()!=null && at.isBefore(original.firstAt())
                        || original.lastAt()!=null && at.isAfter(original.lastAt())) continue;
                BigDecimal old=measuredHeight(pair.before(),metric.slot());
                if (old==null) continue;
                BigDecimal current=measuredHeight(pair.after(),metric.slot());
                if (current==null) throw unavailable("回算丢失了该轮实测高度 " + metric.scope());
                before=add(before,old,at);
                after=add(after,current,at);
            }
            if (before==null && original.count()==0) return original;
            if (before==null || before.count()!=original.count() || !equal(before.sum(),original.sum())
                    || !equal(before.minimum(),original.minimum()) || !equal(before.maximum(),original.maximum()))
                throw unavailable("实测留样无法复现旧高度摘要 " + metric.scope());
            return after;
        }

        private BigDecimal at(Metric metric,Instant at,BigDecimal old,BigDecimal metricValue) {
            if (old==null) return null;
            if (at==null) throw unavailable("极值缺少采样时刻 " + metric.scope());
            var candidates=byTime.getOrDefault(at.toEpochMilli(),List.of());
            BigDecimal corrected=null;
            for (var pair:candidates) {
                if (at.getNano()%1_000_000!=0 && !pair.before().sampledAt().equals(at)) continue;
                if (!equal(metricValue,metricValue(pair.before().sample(),metric))) continue;
                BigDecimal match=matchingHeight(pair,metric.slot(),old);
                if (match==null) continue;
                if (corrected!=null && !equal(corrected,match)) throw unavailable("同时间极值的设备高度存在冲突");
                corrected=match;
            }
            if (corrected==null) throw unavailable("极值缺少可唯一核对的原始帧 " + metric.scope());
            return corrected;
        }

        private static BigDecimal metricValue(TelemetrySample sample,Metric metric) {
            int slot=metric.slot();
            if ("BATCH".equals(metric.name())) return BigDecimal.ONE;
            if (slot<1) {
                return switch (metric.name()) {
                    case "ROPE_TOTAL" -> metric.display()?sample.systemDisplayTension():sample.systemTotalTension();
                    case "HEIGHT" -> sample.groupAverageHeight();
                    case "SPEED" -> sample.groupAverageSpeed();
                    default -> null;
                };
            }
            if (slot>sample.winches().size()) return null;
            var winch=sample.winches().get(slot-1);
            var ropes=sample.ropes().stream().filter(rope->Objects.equals(rope.winchId(),winch.winchId())).toList();
            BigDecimal first=ropeValue(ropes,0,metric.display()),second=ropeValue(ropes,1,metric.display());
            return switch (metric.name()) {
                case "ROPE1" -> first;
                case "ROPE2" -> second;
                case "ROPE_TOTAL" -> sample.winchRopeForce(winch.winchId(),metric.display());
                case "SERVO" -> metric.display()?winch.displayTorqueKg():winch.torqueKg();
                case "SPEED" -> winch.speed();
                default -> null;
            };
        }

        private static BigDecimal ropeValue(List<TelemetrySample.RopeSample> ropes,int index,boolean display) {
            if (index>=ropes.size()) return null;
            var rope=ropes.get(index);
            return display?rope.displayTensionKg():rope.tension();
        }

        Extremum extremum(Extremum original) {
            if (changedSlots.isEmpty()) return original;
            var pair=batches.get(original.captureId()+":"+original.sequence());
            if (pair==null || !pair.before().sampledAt().equals(original.at()))
                throw unavailable("整机极值缺少对应的原始采样 " + original.captureId()+":"+original.sequence());
            var values=new ArrayList<>(original.heights());
            for (int slot:changedSlots) {
                if (slot>values.size() || values.get(slot-1)==null) continue;
                var actual=matchingHeight(pair,slot,values.get(slot-1));
                if (actual==null) throw unavailable("整机极值的设备高度与原帧不符");
                values.set(slot-1,actual);
            }
            return new Extremum(original.at(),values,original.captureId(),original.sequence());
        }

        StartPoint start(String runCode,String device,StartPoint start) {
            if (!changedDevices.contains(device) || start.readings().isEmpty()) return start;
            BigDecimal height=null;
            for (var reading:start.readings().values()) {
                var pair=batches.get(reading.sampleKey());
                if (!runCode.equals(reading.recordCode()) || pair==null || !pair.before().sampledAt().equals(reading.sampledAt()))
                    throw unavailable("起点带未重新核实的借用证据 " + device);
                var original=winch(pair.before(),device);
                var corrected=winch(pair.after(),device);
                if (!corrected.heightValid() || !equal(start.height(),original.heightMeters())
                        && !equal(start.height(),corrected.heightMeters()))
                    throw unavailable("静止起点无法与实测位置对应 " + device);
                if (height!=null && !equal(height,corrected.heightMeters())) throw unavailable("静止起点高度不一致 " + device);
                height=corrected.heightMeters();
            }
            return new StartPoint(height,start.speed(),start.sourceIds(),start.readings());
        }

        private static TelemetrySample.WinchSample winch(SavedFrame frame,String device) {
            return frame.sample().winches().stream().filter(value->value.winchId().equals(device)).findFirst()
                    .orElseThrow(()->unavailable("采样缺少对应的动力设备 " + device));
        }
        private static BigDecimal measuredHeight(SavedFrame frame,int slot) {
            if (slot<1 || slot>frame.sample().winches().size()) return null;
            var axis=frame.sample().winches().get(slot-1);
            var selection=frame.selections().get(slot);
            return "UP".equals(axis.direction()) && axis.heightValid() && (selection==null || !selection.carriedStart())
                    ?axis.heightMeters():null;
        }
        private static BigDecimal matchingHeight(Pair pair,int slot,BigDecimal expected) {
            var before=pair.before().sample();
            var after=pair.after().sample();
            if (slot>0) {
                if (slot>before.winches().size()) return null;
                var first=before.winches().get(slot-1);
                var next=after.winches().get(slot-1);
                return equal(expected,first.heightMeters())?next.heightMeters():null;
            }
            boolean average=equal(expected,before.groupAverageHeight()),ring=equal(expected,before.ringHeightMeters());
            if (average && ring && !equal(after.groupAverageHeight(),after.ringHeightMeters()))
                throw unavailable("整机高度来源不明");
            return average?after.groupAverageHeight():ring?after.ringHeightMeters():null;
        }
    }

    private static Measure add(Measure before,BigDecimal value,Instant at) {
        if (before==null) return new Measure(value,1,value,value,at,at,value,value);
        boolean min=value.compareTo(before.minimum())<0,max=value.compareTo(before.maximum())>0;
        return new Measure(before.sum().add(value),before.count()+1,min?value:before.minimum(),max?value:before.maximum(),
                min?at:before.minimumAt(),max?at:before.maximumAt(),min?value:before.minimumHeight(),
                max?value:before.maximumHeight(),before.firstAt().isBefore(at)?before.firstAt():at,
                before.lastAt().isAfter(at)?before.lastAt():at);
    }
    private static boolean equal(BigDecimal a,BigDecimal b) {
        return a==null?b==null:b!=null && a.compareTo(b)==0;
    }
    private static IllegalArgumentException unavailable(String reason) {
        return new IllegalArgumentException("无法完整回算单轮高度，保留该轮已发布版本。"+reason);
    }
}
