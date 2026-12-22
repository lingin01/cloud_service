package com.company.project.repository.cleaning;

import com.company.project.config.PlcAccessProperties.DataType;
import com.company.project.config.PlcAccessProperties.Device;
import com.company.project.config.PlcAccessProperties.Point;
import com.company.project.domain.bo.ForceReadingPrecision;
import com.company.project.domain.bo.OperationMode;
import com.company.project.domain.bo.TelemetrySample.WinchSample;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Run;
import com.company.project.domain.bo.telemetry.RunHistoryBo.SavedFrame;
import com.company.project.domain.bo.telemetry.RunHistoryBo.DetailPoint;
import com.company.project.domain.bo.telemetry.RunHistoryBo.DetailMotion;
import com.company.project.domain.bo.telemetry.RunHistoryBo.DetailSpeedBasis;
import com.company.project.repository.cleaning.HistoricalHeightBackfill.Scope;
import com.company.project.repository.cleaning.HistoricalHeightStore.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;

import static com.company.project.repository.cleaning.HistoricalHeightEvidence.*;
import static com.company.project.repository.cleaning.SchemaJdbc.*;

/** 只读组装受控回算输入，逐机保留证据和未发布原因。 */
final class HistoricalHeightPlanning {
    private final SchemaJdbc db;
    private final Scope scope;
    private final Target target;
    private final HistoricalHeightEvidence.Scope evidence;
    private final Map<Long,Axis> axes = new HashMap<>();
    private final Map<Integer,Point> encoders = new HashMap<>();
    private static final String CORRECTION = "historicalHeightCorrection";

    record Finding(String session,long sequence,Instant sampledAt,String winch,int slot,Long mappingVersion,
                   String decision,String reason,BigDecimal rawCount,BigDecimal oldHeight,BigDecimal correctedHeight,
                   BigDecimal oldRepresentative,BigDecimal newRepresentative,BigDecimal oldDetailGrid,BigDecimal newDetailGrid,
                   SpeedReview speedReview) {}
    record SpeedReview(String basis,String result,Long priorSequence,Instant priorObservedAt,Instant observedAt,
                       BigDecimal original,BigDecimal recalculated) {}
    private record FrameKey(String session,long sequence) {}
    private record Axis(String key,int slot) {}
    private record Observed(FrameKey key,Row anchor,SavedFrame frame,List<Row> rows,
                            Map<String,BigDecimal> corrected,HistoricalHeightFrames.Batch batch) {}

    private final HistoricalCalculations.Compression compression;

    HistoricalHeightPlanning(SchemaJdbc db,Scope scope,Target target,HistoricalCalculations.Compression compression) {
        this.compression=compression;
        this.db=db;
        this.scope=scope;
        this.target=target;
        var old=Calibration.fromDevice(target.old().device());
        var corrected=Calibration.fromDevice(target.corrected().device());
        evidence=new HistoricalHeightEvidence.Scope(Long.toString(scope.systemId()),Long.toString(scope.sourceId()),
                scope.from(),scope.to(),old,corrected,target.winches(),scope.rule());
        boolean anchorChange = scope.rule()==Rule.VERIFIED_LOWEST_100;
        if (anchorChange ? !matchesVerifiedLowest(old,false) || !matchesVerifiedLowest(corrected,true)
                : !matchesOldReference(old,scope.slots()) || corrected.referenceHeight()==null
                    || corrected.referenceHeight().compareTo(BigDecimal.ONE)!=0)
            throw new IllegalArgumentException("已发布的新旧标定与所选回算规则不匹配");
        for (int slot:scope.slots()) {
            var before=encoder(target.old().device(),slot,target.winches().get(slot));
            var after=encoder(target.corrected().device(),slot,target.winches().get(slot));
            if (!db.mapper.valueToTree(before).equals(db.mapper.valueToTree(after))
                    || !numberEquals(old.referenceCounts().get(slot),corrected.referenceCounts().get(slot))
                    || !anchorChange && corrected.verifiedLowestCounts().containsKey(slot)
                        && !numberEquals(corrected.verifiedLowestCounts().get(slot),old.referenceCounts().get(slot)))
                throw new IllegalArgumentException("动力槽位 "+slot+" 的新旧计数、点位或底点基准不同");
            encoders.put(slot,before);
        }
        db.jdbc.query("SELECT id,slot_no,runtime_key FROM power_device WHERE system_id=:s AND runtime_key IS NOT NULL",
                args("s",scope.systemId()),(org.springframework.jdbc.core.RowCallbackHandler) row->
                        axes.put(row.getLong(1),new Axis(row.getString(3),row.getInt(2))));
    }

    Unit plan(Key key,State before) {
        var findings=new ArrayList<Finding>();
        var days=new TreeSet<LocalDate>();
        Row runRow=before.runs().stream().findFirst().orElse(null);
        String record=runRow==null?null:runRow.get("record_key");
        String code=runRow==null?null:runRow.get("run_code");
        try {
            Run run=readRun(key,runRow);
            if (run!=null) days.add(day(run.startedAt()));
            var groups=new LinkedHashMap<FrameKey,List<Row>>();
            for (var row:before.samples()) {
                if (!row.is("system_id",Long.toString(scope.systemId()))||!row.is("source_id",Long.toString(scope.sourceId())))
                    throw invalid("FRAME_SOURCE_CONFLICT");
                if (!row.is("sample_origin","MEASURED")) continue;
                if (row.get("source_session")==null||row.get("sample_seq")==null) throw invalid("MISSING_FRAME_IDENTITY");
                groups.computeIfAbsent(frameKey(row),ignored->new ArrayList<>()).add(row);
            }
            var observed=new ArrayList<Observed>();
            var participant=runRow==null?Map.<String,Object>of():db.map(runRow.get("participant_snapshot"));
            for (var batch:groups.entrySet()) observed.add(observe(batch.getKey(),batch.getValue(),run,participant,findings,days));
            boolean changed=observed.stream().anyMatch(group->!group.corrected().isEmpty());
            if (!changed) return unit(key,record,code,"NO_VERIFIED_CORRECTION",days,before,findings);
            if (!scope.includeProtectedDates() && days.stream().anyMatch(HistoricalHeightStore::protectedDate))
                return unit(key,record,code,"PROTECTED_DATE_REVIEW_REQUIRED",days,before,findings);
            if (run!=null) {
                if (!referencesVerified(before,observed))
                    return unit(key,record,code,"REFERENCE_DEPENDENCY_REVIEW_REQUIRED",days,before,findings);
                if (findings.stream().anyMatch(item->"UNPROVEN".equals(item.decision())||"OTHER_MAPPING_VERSION".equals(item.reason())))
                    return unit(key,record,code,"RUN_HAS_UNPROVEN_HEIGHTS",days,before,findings);
            }
            var rebuilt=HistoricalHeightFrames.rebuild(compression,run,observed.stream().map(Observed::batch).toList(),
                    run==null || hasCompleteEvidence(run.recordCode()));
            Set<LocalDate> affectedDays=Set.copyOf(days);
            if (run!=null) {
                var summaries=HistoricalHeightRunSummaries.prepare(run,observed.stream().map(Observed::frame).toList(),
                        rebuilt.stream().map(HistoricalHeightFrames.Rebuilt::snapshot).toList());
                affectedDays=summaries.affectedDays();
            }
            var samples=new ArrayList<Change>();
            var totals=new ArrayList<Change>();
            for (int i=0;i<observed.size();i++) {
                var group=observed.get(i);
                var result=rebuilt.get(i);
                collect(group,result,samples,findings);
            }
            Map<FrameKey,Observed> byKey=new HashMap<>();
            observed.forEach(group->byKey.put(group.key(),group));
            for (var total:before.totals()) {
                var group=byKey.get(frameKey(total));
                if (group==null) continue;
                var axis=axes.get(Long.parseLong(total.get("device_id")));
                if (axis==null) throw invalid("TOTAL_DEVICE_BINDING_CONFLICT");
                var next=group.corrected().get(axis.key());
                if (next==null||total.get("height_m")==null) continue;
                var old=group.frame().sample().winches().stream().filter(w->axis.key().equals(w.winchId())).findFirst().orElseThrow();
                var detail=group.frame().detailPoints().get(axis.slot());
                boolean fromV3Detail=scope.rule()==Rule.VERIFIED_LOWEST_100 && detail!=null && group.rows().stream()
                        .anyMatch(row->row.is("device_id",total.get("device_id")) && row.is("detail_rule_version","METER_FORCE_V3"));
                var value=fromV3Detail ? correctedDetailTotalHeight(total.get("height_m"),detail.height(),next)
                        : correctedField(total.get("height_m"),old.heightMeters(),next);
                if (!value.equals(total.get("height_m"))) totals.add(new Change(total.id(),Map.of("height_m",value)));
            }
            return new Unit(key,record,code,"READY",affectedDays,before,List.copyOf(findings),List.copyOf(samples),List.copyOf(totals));
        } catch (IllegalArgumentException invalid) {
            return unit(key,record,code,invalid.getMessage()==null?"INVALID_HISTORY_EVIDENCE":invalid.getMessage(),days,before,findings);
        } catch (IllegalStateException | java.time.DateTimeException invalidSnapshot) {
            return unit(key,record,code,"UNREADABLE_HISTORY_SNAPSHOT",days,before,findings);
        }
    }

    private Observed observe(FrameKey key,List<Row> rows,Run run,Map<String,Object> participant,List<Finding> findings,
                             Set<LocalDate> days) {
        var anchors=rows.stream().filter(row->row.is("batch_anchor","1")).toList();
        if (anchors.size()!=1 || anchors.get(0).get("batch_snapshot")==null) throw invalid("MISSING_OR_DUPLICATE_FRAME_ANCHOR");
        var anchor=anchors.get(0);
        var storedFrame=db.read(anchor.get("batch_snapshot"),SavedFrame.class);
        boolean v3 = !storedFrame.detailPoints().isEmpty() && rows.stream().allMatch(row -> row.is("detail_rule_version","METER_FORCE_V3"));
        var frame = run!=null && v3 && storedFrame.recordCode()==null ? storedFrame.withRun(run.recordCode()) : storedFrame;
        var correction=db.read(anchor.get("batch_snapshot"),JsonNode.class).path(CORRECTION);
        if (frame.sampledAt()==null||frame.sample()==null||frame.sequence()!=key.sequence()
                ||!target.sourceCode().equals(frame.sample().deviceId())
                ||!sameTime(frame.sampledAt(),rowTime(anchor.get("sampled_at")))
                ||rows.stream().anyMatch(row->!sameTime(frame.sampledAt(),rowTime(row.get("sampled_at"))))
                ||(run!=null&&!run.recordCode().equals(frame.recordCode())))
            throw invalid("FRAME_IDENTITY_CONFLICT");
        if (frame.sampledAt().isBefore(scope.from()) || !frame.sampledAt().isBefore(scope.to()))
            throw invalid("RUN_CROSSES_REQUESTED_INTERVAL");
        boolean independent = scope.rule()==Rule.VERIFIED_LOWEST_100
                && frame.sample().operationMode()==OperationMode.AUTO
                && rows.stream().allMatch(row -> row.is("detail_rule_version","METER_FORCE_V3"));
        if (run==null&&frame.sample().operationMode()!=OperationMode.MANUAL&&!independent)
            throw invalid("UNASSIGNED_FORCE_DETAIL_UNPROVEN");
        days.add(day(frame.sampledAt()));

        var raw=frame.raw();
        if (raw!=null && (!target.sourceCode().equals(raw.deviceId())||raw.sequence()!=key.sequence()
                ||!sameTime(frame.sampledAt(),raw.sampledAt())))
            throw invalid("RAW_BATCH_IDENTITY_CONFLICT");
        if (scope.rule()==Rule.VERIFIED_LOWEST_100 && raw!=null && !Objects.equals(key.session(),raw.acquisition().sessionId()))
            throw invalid("ENCODER_SESSION_CONFLICT");
        Long version=raw==null?null:raw.acquisition().mappingVersion();
        Calibration proof=version==null?legacyRunProof(run,participant,raw):null;
        Map<String,BigDecimal> corrected=new LinkedHashMap<>();
        var sampleRows=new ArrayList<HistoricalHeightFrames.SampleRow>();
        Map<String,List<Row>> byWinch=new LinkedHashMap<>();
        for (var row:rows) {
            var axis=axes.get(Long.parseLong(row.get("device_id")));
            if (axis==null||!axis.key().equals(target.winches().get(axis.slot()))) throw invalid("DEVICE_BINDING_CONFLICT");
            byWinch.computeIfAbsent(axis.key(),ignored->new ArrayList<>()).add(row);
            sampleRows.add(new HistoricalHeightFrames.SampleRow(row.id(),axis.key(),row.get("metric_code"),row.get("sample_origin"),
                    row.get("quality"),row.get("direction"),decimal(row.get("selected_height_m")),
                    row.get("selection_reason"),row.get("force_no"),row.get("segment_id")));
        }
        Set<String> seen=new HashSet<>();
        for (var winch:frame.sample().winches()) {
            if (winch.winchId()==null||winch.winchId().isBlank()) continue;
            var winchRows=byWinch.get(winch.winchId());
            if (winchRows==null) continue;
            if (!seen.add(winch.winchId())) throw invalid("DUPLICATE_DEVICE_FRAME");
            var axis=axes.get(Long.parseLong(winchRows.get(0).get("device_id")));
            if (!scope.slots().contains(axis.slot())) continue;
            var point=encoderSample(raw,axis);
            var heightRows=winchRows.stream().filter(row->row.is("metric_code","HEIGHT")).toList();
            if (heightRows.size()>1) throw invalid("DUPLICATE_ENCODER_HEIGHT_ROWS");
            var heightRow=heightRows.isEmpty()?null:heightRows.get(0);
            BigDecimal rawCount=point==null?null:point.rawValue();
            BigDecimal rowRaw=heightRow==null?null:decimal(heightRow.get("raw_value"));
            if (rowRaw!=null && rawCount!=null && !numberEquals(rowRaw,rawCount)) throw invalid("ENCODER_RAW_CONFLICT");
            if (rawCount==null && scope.rule()!=Rule.VERIFIED_LOWEST_100) rawCount=rowRaw;
            BigDecimal height=storedHeight(winchRows,heightRow,winch);
            var quality=quality(frame,winch,axis,point,heightRow,rawCount);
            if (proof!=null&&rawCount==null) proof=null; // 只有同批原码可佐证旧轮缺少映射字段的路径。
            int scale=independent || v3 && scope.rule()==Rule.VERIFIED_LOWEST_100
                    ? 6 : height==null?2:Math.max(2,Math.min(6,height.stripTrailingZeros().scale()));
            var result=HistoricalHeightEvidence.evaluate(evidence,new Sample(Long.toString(scope.systemId()),
                    Long.toString(scope.sourceId()),winch.winchId(),axis.slot(),key.session(),key.sequence(),frame.sampledAt(),
                    version,height,scale,rawCount,quality,proof,alreadyCorrected(correction,axis.key(),winch.heightMeters())));
            if (result.corrected()) corrected.put(axis.key(),result.exactCorrectedHeight());
            var selection=frame.selections().get(axis.slot());
            var detail=frame.detailPoints().get(axis.slot());
            var review=scope.rule()==Rule.VERIFIED_LOWEST_100 && detail!=null && result.corrected()
                    ? speedReview(frame,key,axis,point,detail) : null;
            findings.add(new Finding(key.session(),key.sequence(),frame.sampledAt(),axis.key(),axis.slot(),version,
                    result.decision().name(),result.reason(),rawCount,result.oldHeight(),result.correctedHeight(),
                    selection==null?null:selection.plotHeight(),null,detail==null?null:detail.gridHeight(),null,review));
        }
        if (!seen.containsAll(byWinch.keySet())) throw invalid("MISSING_DEVICE_FRAME");
        return new Observed(key,anchor,frame,rows,corrected,
                new HistoricalHeightFrames.Batch(frame,corrected,ringBasis(frame),sampleRows,
                        scope.rule()==Rule.VERIFIED_LOWEST_100?target.corrected().device().getHeightMin():null));
    }

    private void collect(Observed original,HistoricalHeightFrames.Rebuilt result,List<Change> changes,List<Finding> findings) {
        for (var row:original.rows()) {
            var axis=axes.get(Long.parseLong(row.get("device_id")));
            var corrected=original.corrected().get(axis.key());
            var values=new TreeMap<String,String>();
            if (corrected!=null) {
                var winch=original.frame().sample().winches().stream().filter(w->axis.key().equals(w.winchId())).findFirst().orElseThrow();
                var detail=result.snapshot().detailPoints().get(axis.slot());
                if (scope.rule()==Rule.VERIFIED_LOWEST_100 && detail!=null && row.get("detail_rule_version")!=null) {
                    var originalDetail=original.frame().detailPoints().get(axis.slot());
                    if (!numberEquals(decimal(row.get("context_height_m")),originalDetail.height())
                            || !numberEquals(decimal(row.get("detail_height_m")),originalDetail.gridHeight()))
                        throw invalid("DETAIL_HEIGHT_REPRESENTATIONS_DISAGREE");
                    values.put("context_height_m",detail.height().toPlainString());
                    values.put("detail_height_m",detail.gridHeight()==null?null:detail.gridHeight().toPlainString());
                } else changeHeight(values,row,"context_height_m",winch.heightMeters(),corrected);
                if (row.is("metric_code","HEIGHT")) {
                    changeHeight(values,row,"actual_value",winch.heightMeters(),corrected);
                    changeHeight(values,row,"display_value",winch.heightMeters(),corrected);
                }
            }
            var selection=result.rowSelections().get(row.id());
            if (selection!=null) {
                if (!numberEquals(decimal(row.get("selected_height_m")),selection.selectedHeight()))
                    values.put("selected_height_m",selection.selectedHeight()==null?null:selection.selectedHeight().toPlainString());
                values.put("selection_reason",selection.selectionReason());
                values.put("force_no",selection.forceNo());
                values.put("segment_id",selection.segmentId());
            }
            if (row.id()==original.anchor().id() || row.get("selection_mask")!=null&&!row.is("selection_mask","0"))
                values.put("selection_mask",Long.toString(result.selectionMask()));
            if (row.id()==original.anchor().id() && !original.frame().equals(result.snapshot())) {
                values.put("batch_snapshot",preserveRawSnapshot(row.get("batch_snapshot"),original,result.snapshot()));
            }
            values.entrySet().removeIf(value->Objects.equals(row.get(value.getKey()),value.getValue()));
            if (!values.isEmpty()) changes.add(new Change(row.id(),values));
        }
        for (int i=0;i<findings.size();i++) {
            var item=findings.get(i);
            if (!item.session().equals(original.key().session())||item.sequence()!=original.key().sequence()) continue;
            var selection=result.snapshot().selections().get(item.slot());
            var detail=result.snapshot().detailPoints().get(item.slot());
            findings.set(i,new Finding(item.session(),item.sequence(),item.sampledAt(),item.winch(),item.slot(),
                    item.mappingVersion(),item.decision(),item.reason(),item.rawCount(),item.oldHeight(),item.correctedHeight(),
                    item.oldRepresentative(),selection==null?null:selection.plotHeight(),item.oldDetailGrid(),
                    detail==null?null:detail.gridHeight(),item.speedReview()));
        }
    }

    private boolean alreadyCorrected(JsonNode correction,String winch,BigDecimal storedHeight) {
        var recorded=correction.path("devices").path(winch);
        if (recorded.isMissingNode()) return false;
        if (!Objects.equals(correction.path("targetVersion").longValue(),scope.targetMappingVersion())
                || !recorded.isNumber()||!numberEquals(recorded.decimalValue(),storedHeight))
            throw invalid("EXISTING_CORRECTION_RECEIPT_CONFLICT");
        return true;
    }

    private String preserveRawSnapshot(String json,Observed original,SavedFrame frame) {
        var before=(ObjectNode)db.read(json,JsonNode.class);
        var oldSelections=(ObjectNode)before.get("selections");
        var slots=new TreeSet<>(original.frame().selections().keySet());
        slots.addAll(frame.selections().keySet());
        for (int slot:slots) {
            var selection=frame.selections().get(slot);
            if (Objects.equals(original.frame().selections().get(slot),selection)) continue;
            String key=Integer.toString(slot);
            if (selection==null) oldSelections.remove(key);
            else oldSelections.set(key,db.mapper.valueToTree(selection));
        }
        if (!original.frame().detailPoints().equals(frame.detailPoints()))
            before.set("detailPoints",db.mapper.valueToTree(frame.detailPoints()));
        if (!original.corrected().isEmpty()) {
            var earlier=(ObjectNode)before.get("sample");
            var oldSample=original.frame().sample();
            var sample=frame.sample();
            replaceHeight(earlier,"groupAverageHeight",oldSample.groupAverageHeight(),sample.groupAverageHeight());
            replaceHeight(earlier,"heightSpread",oldSample.heightSpread(),sample.heightSpread());
            replaceHeight(earlier,"ringHeightMeters",oldSample.ringHeightMeters(),sample.ringHeightMeters());
            var marker=before.path(CORRECTION) instanceof ObjectNode existing ? existing : before.putObject(CORRECTION);
            marker.put("oldVersion",scope.oldMappingVersion());
            marker.put("targetVersion",scope.targetMappingVersion());
            var devices=marker.path("devices") instanceof ObjectNode existing ? existing : marker.putObject("devices");
            var oldWinches=earlier.path("winches");
            for (int i=0;i<sample.winches().size();i++) {
                var winch=sample.winches().get(i);
                if (!original.corrected().containsKey(winch.winchId())) continue;
                var old=(ObjectNode)oldWinches.get(i);
                if (!winch.winchId().equals(old.path("winchId").asText())) throw invalid("SNAPSHOT_DEVICE_ORDER_CHANGED");
                old.put("heightMeters",winch.heightMeters());
                devices.put(winch.winchId(),winch.heightMeters());
            }
        }
        return db.json(before);
    }

    private static void replaceHeight(ObjectNode snapshot,String field,BigDecimal earlier,BigDecimal updated) {
        if (!numberEquals(earlier,updated)) snapshot.put(field,updated);
    }

    private static void changeHeight(Map<String,String> values,Row row,String field,BigDecimal old,BigDecimal corrected) {
        String value=row.get(field);
        if (value!=null) values.put(field,correctedField(value,old,corrected));
    }

    private static String correctedField(String stored,BigDecimal old,BigDecimal corrected) {
        BigDecimal value=decimal(stored);
        int precision=Math.max(2,Math.min(6,value.stripTrailingZeros().scale()));
        if (old==null||!numberEquals(value,old.setScale(precision,RoundingMode.HALF_UP)))
            throw invalid("ENGINEERING_HEIGHT_REPRESENTATIONS_DISAGREE");
        return corrected.setScale(precision,RoundingMode.HALF_UP).toPlainString();
    }

    static String correctedDetailTotalHeight(String stored,BigDecimal old,BigDecimal corrected) {
        // 总力读取已保存的六位小数明细高度，再按总力的两位小数精度入库。
        if (!numberEquals(decimal(stored),ForceReadingPrecision.height(old)))
            throw invalid("ENGINEERING_HEIGHT_REPRESENTATIONS_DISAGREE");
        return ForceReadingPrecision.height(corrected.setScale(6,RoundingMode.HALF_UP)).toPlainString();
    }

    private static BigDecimal storedHeight(List<Row> rows,Row height,WinchSample winch) {
        if (height!=null && height.get("actual_value")!=null) return decimal(height.get("actual_value"));
        return rows.stream().map(row->decimal(row.get("context_height_m"))).filter(Objects::nonNull).findFirst()
                .orElse(winch.heightMeters());
    }

    private Quality quality(SavedFrame frame,WinchSample winch,Axis axis,PlcDeviceSnapshotBo.Point point,
                            Row height,BigDecimal rawCount) {
        if (!winch.heightValid()||winch.heightMeters()==null||height!=null&&!height.is("quality","GOOD")) return Quality.INVALID;
        if (!winch.online()||frame.sample().status()==null||!frame.sample().status().online()
                ||frame.raw()!=null&&!frame.raw().online()) return Quality.RETAINED;
        if (point!=null) {
            if (!point.valid()||point.value()==null||point.value().signum()==0
                    ||rawCount!=null&&!numberEquals(point.value(),rawCount)) return Quality.INVALID;
            if (scope.rule()==Rule.VERIFIED_LOWEST_100 && (point.observedAt()==null
                    || point.observedAt().isAfter(frame.sampledAt())
                    || java.time.Duration.between(point.observedAt(),frame.sampledAt()).compareTo(java.time.Duration.ofSeconds(5))>0))
                return Quality.UNKNOWN;
            var expected=encoders.get(axis.slot());
            return Objects.equals(expected.getId(),point.pointId()) ? Quality.ENCODER_MEASURED : Quality.UNKNOWN;
        }
        boolean direct=target.old().device().getPoints().stream().anyMatch(p->p.isEnabled()
                &&p.getIndex()==axis.slot()&&"winchHeight".equals(p.getField()));
        return direct?Quality.DIRECT_MEASURED:Quality.ENCODER_MEASURED;
    }

    private static PlcDeviceSnapshotBo.Point encoderSample(PlcDeviceSnapshotBo raw,Axis axis) {
        if (raw==null) return null;
        var matches=raw.points().stream().filter(point->"encoderCount".equals(point.field())&&point.index()==axis.slot()).toList();
        if (matches.size()>1 || !matches.isEmpty()&&!axis.key().equals(matches.get(0).winchId()))
            throw invalid("ENCODER_DEVICE_BINDING_CONFLICT");
        return matches.isEmpty()?null:matches.get(0);
    }

    private SpeedReview speedReview(SavedFrame frame,FrameKey key,Axis axis,PlcDeviceSnapshotBo.Point current,DetailPoint detail) {
        var basis=detail.speedBasis();
        if (detail.speedReferenceSlot()!=null)
            return new SpeedReview(basis.name(),"PRESERVED_REFERENCE_SPEED",detail.priorSequence(),detail.priorHeightAt(),
                    detail.heightAt(),detail.speed(),null);
        String result="PRESERVED_ORIGINAL_BASIS";
        BigDecimal speed=null;
        if (basis==DetailSpeedBasis.HEIGHT_DELTA) {
            speed=verifiedDelta(frame,key,axis,current,detail);
            result=speed==null?"MISSING_OR_CONFLICTING_PRIOR_ENCODER":"VERIFIED_SAME_DRUM_CURVE";
        }
        return new SpeedReview(basis.name(),result,detail.priorSequence(),detail.priorHeightAt(),detail.heightAt(),detail.speed(),speed);
    }

    private BigDecimal verifiedDelta(SavedFrame frame,FrameKey key,Axis axis,PlcDeviceSnapshotBo.Point current,DetailPoint detail) {
        if (current==null || detail.priorSequence()==null || detail.priorHeightAt()==null || detail.heightAt()==null
                || detail.priorSequence()>=frame.sequence() || !detail.heightAt().equals(current.observedAt())) return null;
        var elapsed=Duration.between(detail.priorHeightAt(),detail.heightAt());
        if (elapsed.isNegative() || elapsed.isZero() || elapsed.compareTo(Duration.ofSeconds(5))>0) return null;
        var snapshots=db.jdbc.queryForList("""
                SELECT batch_snapshot FROM component_sample
                WHERE source_id=:source AND system_id=:system AND source_session=:session AND sample_seq=:seq
                  AND sample_origin='MEASURED' AND batch_anchor=1 AND batch_snapshot IS NOT NULL
                """,args("source",scope.sourceId(),"system",scope.systemId(),"session",key.session(),"seq",detail.priorSequence()),String.class);
        if (snapshots.size()!=1) return null;
        var prior=db.read(snapshots.get(0),SavedFrame.class).raw();
        if (prior==null || !prior.online() || !target.sourceCode().equals(prior.deviceId())
                || prior.sequence()!=detail.priorSequence() || !Objects.equals(prior.acquisition().sessionId(),key.session())
                || !Objects.equals(prior.acquisition().mappingVersion(),frame.raw().acquisition().mappingVersion())) return null;
        var point=encoderSample(prior,axis);
        if (point==null || !point.valid() || point.value()==null || point.rawValue()==null
                || !numberEquals(point.rawValue(),point.value()) || !encoders.get(axis.slot()).getId().equals(point.pointId())
                || !detail.priorHeightAt().equals(point.observedAt())) return null;
        var old=Calibration.fromDevice(target.old().device());
        var updated=Calibration.fromDevice(target.corrected().device());
        var oldFirst=height(old,axis.slot(),point.rawValue());
        var newFirst=height(updated,axis.slot(),point.rawValue());
        if (oldFirst==null || newFirst==null) return null;
        var oldDelta=height(old,axis.slot(),current.rawValue()).subtract(oldFirst);
        var newDelta=height(updated,axis.slot(),current.rawValue()).subtract(newFirst);
        if (detail.motion()==DetailMotion.UP?newDelta.signum()<=0:newDelta.signum()>=0) return null;
        var seconds=BigDecimal.valueOf(elapsed.toNanos(),9);
        var original=oldDelta.abs().multiply(BigDecimal.valueOf(60)).divide(seconds,MathContext.DECIMAL128);
        if (detail.speed()==null || original.subtract(detail.speed()).abs().compareTo(new BigDecimal("0.000001"))>0) return null;
        return newDelta.abs().multiply(BigDecimal.valueOf(60)).divide(seconds,MathContext.DECIMAL128);
    }

    private Calibration legacyRunProof(Run run,Map<String,Object> participant,PlcDeviceSnapshotBo raw) {
        if (run==null||raw==null||!hasCompleteEvidence(run.recordCode())) return null;
        for (String key:List.of("encoderReferenceHeight","encoderBottomCounts","verifiedLowestEncoderCounts","verifiedLowestHeight"))
            if (!db.mapper.valueToTree(run.configuration().get(key)).equals(db.mapper.valueToTree(participant.get(key)))) return null;
        var facts=participant;
        var reference=facts.get("encoderReferenceHeight");
        if (!(reference instanceof Number)||!(facts.get("encoderBottomCounts") instanceof Map<?,?> old)) return null;
        var verified=facts.get("verifiedLowestEncoderCounts") instanceof Map<?,?> values?values:Map.of();
        var anchorHeight = facts.get("verifiedLowestHeight");
        return new Calibration(null,new BigDecimal(reference.toString()),counts(old),counts(verified),DRUM_CURVE,
                anchorHeight == null ? BigDecimal.ONE : new BigDecimal(anchorHeight.toString()));
    }

    /** 未改动设备的引用仍核对原行身份。受影响的借用依赖由单独资料联合核实。 */
    private boolean referencesVerified(State before,List<Observed> observed) {
        var affected=new HashSet<String>();
        observed.forEach(batch->affected.addAll(batch.corrected().keySet()));
        var references=new LinkedHashMap<Long,Row>();
        before.samples().stream().filter(row->row.is("sample_origin","REFERENCE")).forEach(row->references.put(row.id(),row));
        before.references().forEach(row->references.put(row.id(),row));
        for (var reference:references.values()) {
            var axis=axes.get(Long.parseLong(reference.get("device_id")));
            if (axis==null || affected.contains(axis.key())||reference.get("origin_snapshot")==null) return false;
            var origin=db.read(reference.get("origin_snapshot"),JsonNode.class);
            String sample=origin.path("sampleId").asText();
            String run=origin.path("runId").asText();
            if (!sample.matches("[1-9][0-9]{0,18}")||!run.matches("[1-9][0-9]{0,18}")) return false;
            long matches=db.id("""
                    SELECT COUNT(*) FROM component_sample
                    WHERE id=:id AND run_id=:run AND system_id=:system AND source_id=:source
                      AND device_id=:device AND component_id=:component AND metric_code=:metric AND sample_origin='MEASURED'
                      AND sampled_at=:at AND selected_height_m <=> :height
                    """,args("id",sample,"run",run,"system",scope.systemId(),"source",scope.sourceId(),"device",
                    reference.get("device_id"),"component",reference.get("component_id"),"metric",reference.get("metric_code"),
                    "at",reference.get("sampled_at"),"height",reference.get("selected_height_m")));
            if (matches!=1) return false;
        }
        return true;
    }

    private static Map<Integer,BigDecimal> counts(Map<?,?> input) {
        var values=new TreeMap<Integer,BigDecimal>();
        input.forEach((key,value)->values.put(Integer.parseInt(key.toString()),new BigDecimal(value.toString())));
        return values;
    }

    private boolean hasCompleteEvidence(String key) {
        String note=scope.completeRunEvidence().get(key);
        return note!=null&&!note.isBlank();
    }

    private Run readRun(Key key,Row row) {
        if (key.runId()==null) return null;
        if (row==null||!row.is("state","ENDED")||row.is("deleted","1")||row.get("voided_at")!=null||row.get("runtime_pending_owner")!=null
                ||row.get("runtime_snapshot")==null||row.get("record_key")==null
                ||row.get("operation_mode")!=null&&!row.is("operation_mode","1"))
            throw invalid("RUN_NOT_CONFIRMED");
        var run=db.read(row.get("runtime_snapshot"),Run.class);
        if (!row.is("record_key",run.recordCode())||!target.sourceCode().equals(run.deviceId())
                ||run.startedAt()==null||run.endedAt()==null||run.startedAt().isBefore(scope.from())||run.endedAt().isAfter(scope.to()))
            throw invalid("RUN_IDENTITY_OR_INTERVAL_MISMATCH");
        return new Run(run.recordCode(),run.deviceId(),run.startedAt(),run.endedAt(),run.observedThrough(),run.state(),
                run.result(),run.endReason(),run.hadAbnormal(),run.hadAbnormalEnd(),run.lastSequence(),run.measures(),
                run.motionMillis(),run.eventCodes(),run.configuration(),run.extrema(),run.pendingHeightFrames(),
                row.get("run_code"),run.startPoints(),run.timing(),run.settledMotionMs(),run.timingBasis(),run.archivedElapsedMs());
    }

    private static HistoricalHeightFrames.RingHeightBasis ringBasis(SavedFrame frame) {
        var raw=frame.raw();
        if (raw!=null && raw.online()) {
            if (raw.points().stream().anyMatch(p->p.index()==1
                    &&("systemState".equals(p.field())||"winchUp".equals(p.field()))))
                return HistoricalHeightFrames.RingHeightBasis.DERIVED;
            if (raw.points().stream().anyMatch(p->p.index()==1&&"ringHeight".equals(p.field())&&p.valid()&&p.value()!=null))
                return HistoricalHeightFrames.RingHeightBasis.INDEPENDENT;
        }
        return HistoricalHeightFrames.RingHeightBasis.UNKNOWN;
    }

    private static Point encoder(Device definition,int slot,String winch) {
        var points=definition.getPoints().stream().filter(p->p.isEnabled()&&"encoderCount".equals(p.getField())
                &&p.getIndex()==slot&&winch.equals(p.getWinchId())).toList();
        if (points.size()!=1) throw invalid("动力槽位 "+slot+" 缺少唯一的编码器绑定");
        var point=points.get(0);
        if (point.getDataType()!=DataType.INT32||!numberEquals(point.getScale(),BigDecimal.ONE)
                ||!numberEquals(point.getOffset(),BigDecimal.ZERO)) throw invalid("编码器必须使用有符号原始 DINT 计数");
        return point;
    }

    static boolean matchesOldReference(Calibration old,Set<Integer> slots) {
        var expected=Map.of(1,810518,2,114606,3,710827,4,716125);
        return numberEquals(old.referenceHeight(),new BigDecimal("1.20")) && slots.stream()
                .allMatch(slot->numberEquals(old.referenceCounts().get(slot),BigDecimal.valueOf(expected.get(slot)))
                        &&(!old.verifiedLowestCounts().containsKey(slot)||old.verifiedLowestCounts().get(slot).signum()==0));
    }

    private static Unit unit(Key key,String record,String code,String reason,Set<LocalDate> days,State before,List<Finding> findings) {
        return new Unit(key,record,code,reason,days,before,List.copyOf(findings),List.of(),List.of());
    }
    private static FrameKey frameKey(Row row) { return new FrameKey(row.get("source_session"),Long.parseLong(row.get("sample_seq"))); }
    private static BigDecimal decimal(String value) { return value==null?null:new BigDecimal(value); }
    private static LocalDate day(Instant time) { return time.atZone(BUSINESS_ZONE).toLocalDate(); }
    private static Instant rowTime(String value) { return LocalDateTime.parse(value.replace(' ','T')).toInstant(ZoneOffset.UTC); }
    static boolean sameTime(Instant sample,Instant stored) {
        // Connector/J 的微秒精度可在 DATETIME(3) 的半毫秒边界发生两次舍入。
        return sample!=null&&stored!=null&&(sample.toEpochMilli()==stored.toEpochMilli()
                ||sample.plusNanos(500_500).toEpochMilli()==stored.toEpochMilli());
    }
    private static boolean numberEquals(BigDecimal a,BigDecimal b) { return a==null?b==null:b!=null&&a.compareTo(b)==0; }
    private static IllegalArgumentException invalid(String reason) { return new IllegalArgumentException(reason); }
}
