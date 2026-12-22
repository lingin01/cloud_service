package com.company.project.repository.cleaning;

import com.company.project.domain.bo.ForceReadingPrecision;
import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.telemetry.RunHistoryBo;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Measure;
import com.company.project.domain.bo.telemetry.RunHistoryBo.DetailPoint;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Run;
import com.company.project.domain.bo.telemetry.RunHistoryBo.SavedFrame;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Selection;
import com.company.project.repository.cleaning.HistoricalCalculations.Compression;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** 用已核实的实测值重建帧派生高度和选点关系，原始报文与力值始终取原帧。 */
final class HistoricalHeightFrames {
    private static final String REPRESENTATIVE = "HEIGHT_REPRESENTATIVE";
    private static final Set<String> HEIGHT_LINKED_METRICS = Set.of("HEIGHT", "ROPE_FORCE", "MOTOR_FORCE");

    enum RingHeightBasis { DERIVED, INDEPENDENT, UNKNOWN }

    record SampleRow(long id, String winchId, String metricCode, String sampleOrigin, String quality,
                     String direction, BigDecimal selectedHeight, String selectionReason, String forceNo, String segmentId) {}

    record Batch(SavedFrame original, Map<String, BigDecimal> correctedByWinchId, RingHeightBasis ringHeightBasis,
                 List<SampleRow> rows, BigDecimal detailBase) {
        Batch {
            correctedByWinchId = Map.copyOf(correctedByWinchId);
            rows = List.copyOf(rows);
            ringHeightBasis = Objects.requireNonNull(ringHeightBasis);
        }
    }

    record RowSelection(BigDecimal selectedHeight, String selectionReason, String forceNo, String segmentId) {}

    record Rebuilt(SavedFrame snapshot, long selectionMask, Map<Long, RowSelection> rowSelections) {
        Rebuilt { rowSelections = Map.copyOf(rowSelections); }
    }

    private HistoricalHeightFrames() {}

    static List<SavedFrame> selectRecovered(Compression compression,Run run,List<SavedFrame> frames) {
        var ordered=frames.stream().sorted(Comparator.comparingLong(SavedFrame::sequence)).toList();
        var segments=new HashMap<Long,Map<Integer,String>>();
        var directed=new ArrayList<SavedFrame>(ordered.size());
        for (var frame:ordered) {
            var segmentBySlot=new HashMap<Integer,String>();
            var winches=new ArrayList<>(frame.sample().winches());
            frame.detailPoints().forEach((slot,point)->{
                boolean up=point.motion()==RunHistoryBo.DetailMotion.UP;
                winches.set(slot-1,winches.get(slot-1).withMotion(up,up?"UP":"STOP"));
                if (up) segmentBySlot.put(slot,point.segment());
            });
            segments.put(frame.sequence(),segmentBySlot);
            directed.add(new SavedFrame(frame.sampleKey(),run.recordCode(),frame.sequence(),frame.sampledAt(),
                    Map.of(),frame.raw(),frame.sample().withWinches(winches),frame.detailPoints()));
        }
        var selections=new HashMap<Long,Map<Integer,Selection>>();
        compression.replay(directed,segments,configNumber(run,"historyJumpAbsoluteKg",true),
                configNumber(run,"historyJumpRelative",true),configNumber(run,"heightMin",false),
                configNumber(run,"heightMax",false)).forEach(f->selections.put(f.sequence(),f.selections()));
        return ordered.stream().map(frame->new SavedFrame(frame.sampleKey(),run.recordCode(),frame.sequence(),
                frame.sampledAt(),selections.getOrDefault(frame.sequence(),Map.of()),frame.raw(),frame.sample(),frame.detailPoints())).toList();
    }

    static List<Rebuilt> rebuild(Compression compression,Run run, List<Batch> batches, boolean completeCandidates) {
        var affected = new HashSet<String>();
        var seenKeys = new HashSet<String>();
        var seenRows = new HashSet<Long>();
        Map<String, SavedFrame> corrected = new HashMap<>();
        for (var batch : batches) {
            var frame = batch.original();
            if (!seenKeys.add(frame.sampleKey()) || !Objects.equals(frame.recordCode(), run == null ? null : run.recordCode()))
                throw blocked("批次身份重复或与运行不一致");
            if (frame.selections().keySet().stream().anyMatch(slot -> slot < 1 || slot > frame.sample().winches().size()))
                throw blocked("保存选点与设备槽位不一致");
            for (var row : batch.rows())
                if (!seenRows.add(row.id())) throw blocked("关系行重复");
            affected.addAll(batch.correctedByWinchId().keySet());
            corrected.put(frame.sampleKey(), withCorrectedHeights(batch));
        }
        Map<Long, Map<Integer, Selection>> changedSelections = Map.of();
        if (run != null && !affected.isEmpty()) {
            if (!completeCandidates) throw blocked("缺少完整的本轮有效上行候选");
            if (RunHistoryBo.INDEPENDENT_DETAIL_RULE.equals(run.configuration().get("detailRuleVersion"))) {
                var old=batches.stream().map(Batch::original).toList();
                var slots=checkedSlots(old,affected);
                verifyOriginalSelections(old,selectRecovered(compression,run,old),slots);
                var replayed=new HashMap<Long,Map<Integer,Selection>>();
                selectRecovered(compression,run,old.stream().map(f->corrected.get(f.sampleKey())).toList()).forEach(f->
                        replayed.put(f.sequence(),f.selections().entrySet().stream().filter(entry->slots.contains(entry.getKey()))
                                .collect(java.util.stream.Collectors.toUnmodifiableMap(Map.Entry::getKey,Map.Entry::getValue))));
                changedSelections=replayed;
            } else changedSelections = rebuildSelections(compression,run, batches, corrected, affected);
        }
        List<Rebuilt> result = new ArrayList<>(batches.size());
        for (var batch : batches) {
            var frame = corrected.get(batch.original().sampleKey());
            Map<Integer, Selection> selections = new LinkedHashMap<>(frame.selections());
            if (run != null && !affected.isEmpty()) {
                selections.entrySet().removeIf(entry -> !entry.getValue().carriedStart()
                        && affected.contains(frame.sample().winches().get(entry.getKey() - 1).winchId()));
                selections.putAll(changedSelections.getOrDefault(frame.sequence(), Map.of()));
            }
            var snapshot = new SavedFrame(frame.sampleKey(), frame.recordCode(), frame.sequence(), frame.sampledAt(),
                    selections, frame.raw(), frame.sample(),frame.detailPoints());
            result.add(new Rebuilt(snapshot, selectionMask(selections), rowSelections(run, batch, snapshot, affected)));
        }
        return List.copyOf(result);
    }

    static SavedFrame withCorrectedHeights(Batch batch) {
        var frame = batch.original();
        if (batch.correctedByWinchId().isEmpty()) return frame;
        var sample = frame.sample();
        // This migration reconstructs bins from one encoder per device. Shared 0.10/0.20 m
        // windows can only be reselected from the original full candidates and reference encoder.
        if (frame.detailPoints().values().stream().anyMatch(point->point.heightReferenceSlot()!=null))
            throw blocked("SHARED_REFERENCE_HEIGHT_REQUIRES_ORIGINAL_WINDOW_REPLAY");
        List<TelemetrySample.WinchSample> winches = new ArrayList<>(sample.winches().size());
        Set<String> corrected = new HashSet<>();
        for (var winch : sample.winches()) {
            BigDecimal height = winch.winchId() == null ? null : batch.correctedByWinchId().get(winch.winchId());
            if (height == null) {
                winches.add(winch);
                continue;
            }
            if (!corrected.add(winch.winchId()) || !validHeight(winch)
                    || sample.retainedRealtimeValues().contains(winch.winchId() + "/HEIGHT"))
                throw blocked("不能校正无有效实测高度的设备 " + winch.winchId());
            var previous = frame.selections().get(winches.size() + 1);
            if (previous != null && previous.carriedStart())
                throw blocked("近底参考起点需要独立核实 " + winch.winchId());
            winches.add(new TelemetrySample.WinchSample(winch.winchId(), height, winch.speed(), winch.tensionAverage(),
                    winch.online(), winch.running(), winch.faultCode(), winch.torqueKg(), winch.torqueValid(),
                    winch.heightValid(), winch.speedValid(), winch.status(), winch.direction(), winch.validTensionCount(),
                    winch.displayTorqueKg(), winch.signedTorqueKg()));
        }
        if (!corrected.equals(batch.correctedByWinchId().keySet())) throw blocked("设备不在原始批次中");
        var oldHeights = heights(sample.winches());
        var newHeights = heights(winches);
        // 现存 V3 快照将各轴和派生值分别写入 MySQL JSON，重放时会遇到二进制浮点末位差。
        BigDecimal jsonRoundoff = batch.detailBase()==null ? null : jsonHeightRoundoff(oldHeights);
        BigDecimal average = derived(sample.groupAverageHeight(), average(oldHeights), average(newHeights), "整机平均高度",jsonRoundoff);
        BigDecimal spread = derived(sample.heightSpread(), spread(oldHeights), spread(newHeights), "高度差",jsonRoundoff);
        BigDecimal ring = sample.ringHeightMeters();
        if (ring != null && batch.ringHeightBasis() != RingHeightBasis.INDEPENDENT) {
            if (batch.ringHeightBasis() == RingHeightBasis.UNKNOWN || !sample.heightValid() || oldHeights.size() != 4)
                throw blocked("整机高度来源待确认");
            ring = derived(ring, average(oldHeights), average(newHeights), "整机高度",jsonRoundoff);
        }
        var updated = new TelemetrySample(sample.deviceId(), sample.sequence(), sample.sampledAt(), sample.ropes(), winches,
                sample.groupAverageTension(), sample.groupAverageSpeed(), average, spread, sample.status(), ring,
                sample.heightValid(), sample.validTensionCount(), sample.validSpeedCount(), sample.groupSpeedMetersPerMinute(),
                sample.captureId(), sample.retainedRealtimeValues(), sample.actualForceDisplay(), sample.operationMode(),
                sample.lastObservedOperationMode(), sample.operationModeSampledAt(), sample.forceRuleVersion(), sample.speedDisplay(), sample.acquisitionSessionId());
        var details = new LinkedHashMap<>(frame.detailPoints());
        if (batch.detailBase()!=null) details.replaceAll((slot,point)->{
            var axis=sample.winches().get(slot-1);
            var height=batch.correctedByWinchId().get(axis.winchId());
            if (height==null) return point;
            return new DetailPoint(point.segment(),RunHistoryBo.detailGridHeight(batch.detailBase(),height,point.motion()),
                    point.motion(),height,point.speed(),point.speedBasis(),point.sensors(),point.servo(),point.heightAt(),
                    point.priorSequence(),point.priorHeightAt(),point.mappingVersion(),point.ruleVersion(),point.appliedSpeed());
        });
        return new SavedFrame(frame.sampleKey(), frame.recordCode(), frame.sequence(), frame.sampledAt(), frame.selections(),
                frame.raw(), updated,details);
    }

    private static Map<Long, Map<Integer, Selection>> rebuildSelections(Compression compression,Run run, List<Batch> batches,
                 Map<String, SavedFrame> corrected, Set<String> affected) {
        if (!RunHistoryBo.SELECTION_RULE.equals(run.configuration().get("selectionRuleVersion")))
            throw blocked("不支持该轮既有选点规则 " + run.configuration().get("selectionRuleVersion"));
        if (run.runNo() == null || run.runNo().isBlank()) throw blocked("缺少公开运行编号");
        if (batches.stream().flatMap(batch -> batch.rows().stream()).anyMatch(row -> "REFERENCE".equals(row.sampleOrigin())))
            throw blocked("引用采样需要根据原来源重新核实");
        var ordered = batches.stream().map(Batch::original).sorted(Comparator.comparingLong(SavedFrame::sequence)).toList();
        if (ordered.stream().map(SavedFrame::sequence).distinct().count() != ordered.size())
            throw blocked("采集序号不能唯一标识本轮上行批次");
        var slots = checkedSlots(ordered, affected);
        var segments = verifiedSegments(run, ordered, slots);
        var absolute = configNumber(run, "historyJumpAbsoluteKg", true);
        var relative = configNumber(run, "historyJumpRelative", true);
        var minimum = configNumber(run, "heightMin", false);
        var maximum = configNumber(run, "heightMax", false);
        var replay = compression.replay(ordered, segments, absolute, relative, minimum, maximum);
        verifyOriginalSelections(ordered, replay, slots);
        var rebased = ordered.stream().map(frame -> corrected.get(frame.sampleKey())).toList();
        var rebuilt = compression.replay(rebased, segments, absolute, relative, minimum, maximum);
        Map<Long, Map<Integer, Selection>> result = new HashMap<>();
        for (var frame : rebuilt) result.put(frame.sequence(), frame.selections());
        return result;
    }

    private static Set<Integer> checkedSlots(List<SavedFrame> ordered, Set<String> affected) {
        Map<String, Integer> slots = new HashMap<>();
        for (var frame : ordered) {
            var winches = frame.sample().winches();
            for (int i = 0; i < winches.size(); i++) {
                String winch = winches.get(i).winchId();
                if (!affected.contains(winch)) continue;
                Integer previous = slots.putIfAbsent(winch, i + 1);
                if (previous != null && previous != i + 1) throw blocked("设备对应的运行槽位发生变化");
            }
        }
        var result = Set.copyOf(slots.values());
        if (result.size() != slots.size() || slots.size() != affected.size()) throw blocked("设备槽位标识不唯一");
        for (var frame : ordered) {
            var winches = frame.sample().winches();
            for (var entry : slots.entrySet())
                if (entry.getValue() > winches.size() || !entry.getKey().equals(winches.get(entry.getValue() - 1).winchId()))
                    throw blocked("候选批次缺失有效的设备对应关系");
        }
        return result;
    }

    private static Map<Long, Map<Integer, String>> verifiedSegments(Run run, List<SavedFrame> ordered, Set<Integer> slots) {
        Map<Long, Map<Integer, String>> result = new HashMap<>();
        for (int slot : slots) {
            int count = 0;
            var span = new ArrayList<SavedFrame>();
            for (var frame : ordered) {
                var winch = frame.sample().winches().get(slot - 1);
                boolean up = "UP".equals(winch.direction());
                if (up) count++;
                if (up && validHeight(winch)) span.add(frame);
                else {
                    appendSegment(run, result, slot, span);
                    span.clear();
                }
            }
            appendSegment(run, result, slot, span);
            var evidence = run.measures().get("W" + slot + "/BATCH");
            if (evidence == null && count > 0 || evidence != null && evidence.count() != count)
                throw blocked("候选批次数与存档不符，槽位 " + slot + " 保存 " + count + " 批");
        }
        return result;
    }

    private static void appendSegment(Run run, Map<Long, Map<Integer, String>> segments, int slot, List<SavedFrame> frames) {
        if (frames.isEmpty()) return;
        Set<String> recorded = new HashSet<>();
        for (var frame : frames) {
            var selection = frame.selections().get(slot);
            if (selection != null && !selection.carriedStart() && selection.segmentCode() != null)
                recorded.add(selection.segmentCode());
        }
        if (recorded.size() > 1) throw blocked("上行连续段之间缺少原始分隔批次");
        String stable = run.recordCode() + "/" + slot + "/" + frames.get(0).sequence();
        String segment = recorded.isEmpty() ? UUID.nameUUIDFromBytes(stable.getBytes(StandardCharsets.UTF_8)).toString()
                : recorded.iterator().next();
        for (var frame : frames) segments.computeIfAbsent(frame.sequence(), ignored -> new HashMap<>()).put(slot, segment);
    }

    private static void verifyOriginalSelections(List<SavedFrame> original, List<SavedFrame> replay, Set<Integer> slots) {
        Map<Long, Map<Integer, Selection>> reproduced = new HashMap<>();
        for (var frame : replay) reproduced.put(frame.sequence(), frame.selections());
        for (var frame : original) {
            for (int slot : slots) {
                var before = frame.selections().get(slot);
                if (before != null && before.carriedStart()) before = null;
                var after = reproduced.getOrDefault(frame.sequence(), Map.of()).get(slot);
                if (before == null && after == null) continue;
                if (before == null || after == null || !sameNumber(before.plotHeight(), after.plotHeight())
                        || !Objects.equals(before.segmentCode(), after.segmentCode())
                        || !before.sources().equals(after.sources())
                        || !sameMeasures(before.intervalMeasures(), after.intervalMeasures())
                        || !sameMeasures(before.intervalSpeeds(), after.intervalSpeeds()))
                    throw blocked("原始候选未能复现旧代表及区间统计 " + frame.sampleKey() + "/" + slot);
            }
        }
    }

    private static boolean sameMeasures(Map<String, Measure> original, Map<String, Measure> replay) {
        if (!original.keySet().equals(replay.keySet())) return false;
        for (var entry : original.entrySet()) {
            var before = entry.getValue();
            var after = replay.get(entry.getKey());
            if (before.count() != after.count() || !sameNumber(before.sum(), after.sum())
                    || !sameNumber(before.minimum(), after.minimum()) || !sameNumber(before.maximum(), after.maximum()))
                return false;
        }
        return true;
    }

    private static Map<Long, RowSelection> rowSelections(Run run, Batch batch, SavedFrame frame, Set<String> affected) {
        Map<Long, RowSelection> result = new LinkedHashMap<>();
        Set<String> selectedWithForce = new HashSet<>();
        Map<String, Integer> slots = new HashMap<>();
        var winches = frame.sample().winches();
        for (int i = 0; i < winches.size(); i++) slots.put(winches.get(i).winchId(), i + 1);
        for (var row : batch.rows()) {
            RowSelection original = new RowSelection(row.selectedHeight(), row.selectionReason(), row.forceNo(), row.segmentId());
            Integer slot = slots.get(row.winchId());
            boolean linked = run != null && affected.contains(row.winchId()) && HEIGHT_LINKED_METRICS.contains(row.metricCode())
                    && "MEASURED".equals(row.sampleOrigin());
            if (!linked) {
                result.put(row.id(), original);
                continue;
            }
            if (slot == null) throw blocked("关系行缺少对应设备 " + row.id());
            var previousPick = batch.original().selections().get(slot);
            if (REPRESENTATIVE.equals(original.selectionReason()) && (previousPick == null
                    || !sameNumber(original.selectedHeight(), ForceReadingPrecision.height(previousPick.plotHeight()))
                    || !Objects.equals(original.segmentId(), previousPick.segmentCode())))
                throw blocked("旧关系行与批次代表点不一致 " + row.id());
            Selection selection = frame.selections().get(slot);
            if (selection != null && selection.carriedStart()) {
                result.put(row.id(), original);
                continue;
            }
            boolean chosen = selection != null && "UP".equals(row.direction()) && "GOOD".equals(row.quality());
            boolean force = !"HEIGHT".equals(row.metricCode());
            BigDecimal newHeight = chosen ? ForceReadingPrecision.height(selection.plotHeight()) : null;
            if (chosen && force) selectedWithForce.add(row.winchId());
            String nextNumber = force && chosen ? forceNo(run.runNo(), newHeight) : null;
            if (original.selectionReason() != null && !REPRESENTATIVE.equals(original.selectionReason()) && !chosen) {
                result.put(row.id(), original);
                continue;
            }
            if (original.selectionReason() != null && !REPRESENTATIVE.equals(original.selectionReason())
                    || original.forceNo() != null && !Objects.equals(original.forceNo(), nextNumber)
                    && !Objects.equals(original.forceNo(), forceNo(run.runNo(), original.selectedHeight())))
                throw blocked("旧行选点或编号采用其他规则 " + row.id());
            result.put(row.id(), new RowSelection(newHeight, chosen ? REPRESENTATIVE : null, nextNumber,
                    chosen ? selection.segmentCode() : null));
        }
        if (run != null) {
            for (var selected : frame.selections().entrySet()) {
                if (selected.getValue().carriedStart()) continue;
                String winch = winches.get(selected.getKey() - 1).winchId();
                if (affected.contains(winch) && !selectedWithForce.contains(winch))
                    throw blocked("新代表点缺少可核实的同批已保存力值 " + frame.sampleKey() + "/" + winch);
            }
        }
        return result;
    }

    private static String forceNo(String runNo, BigDecimal height) {
        return height == null ? null : runNo + String.format(Locale.ROOT, "%03d", height.movePointRight(1).intValue());
    }

    private static long selectionMask(Map<Integer, Selection> selections) {
        long mask = 0;
        for (int slot : selections.keySet()) {
            if (slot < 1 || slot > 63) throw blocked("选点槽位超出掩码范围");
            mask |= 1L << (slot - 1);
        }
        return mask;
    }

    private static boolean validHeight(TelemetrySample.WinchSample value) {
        return value.online() && value.heightValid() && value.heightMeters() != null;
    }

    private static List<BigDecimal> heights(List<TelemetrySample.WinchSample> winches) {
        return winches.stream().filter(HistoricalHeightFrames::validHeight).map(TelemetrySample.WinchSample::heightMeters).toList();
    }

    private static BigDecimal average(List<BigDecimal> values) {
        return values.isEmpty() ? null : values.stream().reduce(BigDecimal.ZERO, BigDecimal::add)
                .divide(BigDecimal.valueOf(values.size()), MathContext.DECIMAL128);
    }

    private static BigDecimal spread(List<BigDecimal> values) {
        if (values.isEmpty()) return null;
        return values.stream().max(BigDecimal::compareTo).orElseThrow().subtract(values.stream().min(BigDecimal::compareTo).orElseThrow());
    }

    private static BigDecimal jsonHeightRoundoff(List<BigDecimal> heights) {
        double largest=heights.stream().map(BigDecimal::abs).mapToDouble(BigDecimal::doubleValue).max().orElse(0);
        return Double.isFinite(largest)?BigDecimal.valueOf(Math.ulp(largest)).multiply(BigDecimal.valueOf(4)):BigDecimal.ZERO;
    }

    private static BigDecimal derived(BigDecimal old, BigDecimal reproduced, BigDecimal updated, String field,BigDecimal jsonRoundoff) {
        if (old == null) return null;
        if (reproduced == null || !sameNumber(old, reproduced.setScale(old.scale(), RoundingMode.HALF_UP))
                && (jsonRoundoff==null || old.subtract(reproduced).abs().compareTo(jsonRoundoff)>0))
            throw blocked(field + "无法由原始本机高度复现");
        return jsonRoundoff==null?updated.setScale(Math.max(2, old.scale()), RoundingMode.HALF_UP):updated;
    }

    private static boolean sameNumber(BigDecimal first, BigDecimal second) {
        return first == null ? second == null : second != null && first.compareTo(second) == 0;
    }

    private static BigDecimal configNumber(Run run, String field, boolean required) {
        Object value = run.configuration().get(field);
        if (value == null) {
            if (required) throw blocked("缺少该轮阈值 " + field);
            return null;
        }
        try {
            return new BigDecimal(value.toString());
        } catch (NumberFormatException failure) {
            throw blocked("该轮高度配置无法识别 " + field);
        }
    }

    private static IllegalArgumentException blocked(String reason) {
        return new IllegalArgumentException(reason);
    }
}
