package com.company.project.repository.cleaning;

import com.company.project.config.PlcAccessProperties;
import com.company.project.domain.bo.plc.PlcEngineering;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/** 仅从同来源、同设备的已核实旧标定证据回算实测高度。 */
public final class HistoricalHeightEvidence {
    public static final String DRUM_CURVE = "ENCODER_DRUM_V1";
    private static final BigDecimal OLD_REFERENCE = new BigDecimal("1.20");
    private static final BigDecimal NEW_REFERENCE = new BigDecimal("1.00");
    private static final Map<Integer, BigDecimal> REFERENCE_COUNTS = Map.of(
            1, BigDecimal.valueOf(810518), 2, BigDecimal.valueOf(114606),
            3, BigDecimal.valueOf(710827), 4, BigDecimal.valueOf(716125));
    private static final Map<Integer, BigDecimal> PREVIOUS_LOWEST = Map.of(
            1, BigDecimal.valueOf(800577), 2, BigDecimal.valueOf(104681),
            3, BigDecimal.valueOf(701059), 4, BigDecimal.valueOf(706367));
    static final Map<Integer, BigDecimal> CONFIRMED_LOWEST = Map.of(
            1, BigDecimal.valueOf(813892), 2, BigDecimal.valueOf(117975),
            3, BigDecimal.valueOf(714159), 4, BigDecimal.valueOf(719503));

    private HistoricalHeightEvidence() {}

    public enum Quality { ENCODER_MEASURED, DIRECT_MEASURED, REFERENCE, RETAINED, INVALID, UNKNOWN }
    public enum Decision { CORRECTED_FROM_RAW, CORRECTED_FROM_STORED, ALREADY_CORRECTED, SKIPPED, UNPROVEN }
    public enum Rule { REFERENCE_120_TO_100, VERIFIED_LOWEST_100 }

    public record Calibration(Long mappingVersion, BigDecimal referenceHeight, Map<Integer, BigDecimal> referenceCounts,
                              Map<Integer, BigDecimal> verifiedLowestCounts, String curveKey, BigDecimal verifiedLowestHeight) {
        public Calibration(Long version, BigDecimal reference, Map<Integer, BigDecimal> counts,
                           Map<Integer, BigDecimal> lowest, String curve) {
            this(version, reference, counts, lowest, curve, BigDecimal.ONE);
        }
        public Calibration {
            if (verifiedLowestHeight == null) verifiedLowestHeight = BigDecimal.ONE;
            referenceCounts = referenceCounts == null ? Map.of() : Map.copyOf(referenceCounts);
            verifiedLowestCounts = verifiedLowestCounts == null ? Map.of() : Map.copyOf(verifiedLowestCounts);
        }

        public static Calibration fromDevice(PlcAccessProperties.Device device) {
            return new Calibration(device.getConfigurationVersion(), device.getEncoderReferenceHeight(),
                    device.getEncoderBottomCounts(), device.getVerifiedLowestEncoderCounts(), DRUM_CURVE, device.getVerifiedLowestHeight());
        }
    }

    public record Scope(String systemId, String sourceId, Instant fromInclusive, Instant toExclusive,
                        Calibration oldCalibration, Calibration targetCalibration, Map<Integer, String> devicesBySlot, Rule rule) {
        public Scope(String systemId,String sourceId,Instant from,Instant to,Calibration oldCalibration,
                     Calibration targetCalibration,Map<Integer,String> devicesBySlot) {
            this(systemId,sourceId,from,to,oldCalibration,targetCalibration,devicesBySlot,Rule.REFERENCE_120_TO_100);
        }
        public Scope {
            rule = rule == null ? Rule.REFERENCE_120_TO_100 : rule;
            if (blank(systemId) || blank(sourceId) || fromInclusive == null || toExclusive == null
                    || !toExclusive.isAfter(fromInclusive))
                throw new IllegalArgumentException("历史高度校正范围缺少系统、来源或合法采样区间");
            Objects.requireNonNull(oldCalibration, "请提供已核实的旧标定");
            Objects.requireNonNull(targetCalibration, "请提供已核实的新标定");
            devicesBySlot = Map.copyOf(devicesBySlot);
            if (devicesBySlot.isEmpty() || devicesBySlot.entrySet().stream().anyMatch(entry ->
                    !REFERENCE_COUNTS.containsKey(entry.getKey()) || blank(entry.getValue()))
                    || devicesBySlot.values().stream().distinct().count() != devicesBySlot.size())
                throw new IllegalArgumentException("须提供已核实、互不重复的设备槽位和档案标识");
            if (oldCalibration.mappingVersion() != null
                    && Objects.equals(oldCalibration.mappingVersion(), targetCalibration.mappingVersion()))
                throw new IllegalArgumentException("旧标定和新标定应为不同发布版本");
        }
    }

    /**
     * mappingVersion 来自同一采集批次实际使用的点表。
     * corroboratedCalibration 只接受由调用方独立核实覆盖该批次的标定，不能只按日期推断。
     * correctedToTarget 仅由已有校正登记和前像校验确认。
     */
    public record Sample(String systemId, String sourceId, String deviceId, int slot, String captureId, long sequence,
                         Instant sampledAt, Long mappingVersion, BigDecimal persistedHeight, int persistedScale,
                         BigDecimal rawCount, Quality quality, Calibration corroboratedCalibration,
                         boolean correctedToTarget) {}

    public record Result(Decision decision, String reason, BigDecimal oldHeight, BigDecimal correctedHeight,
                         BigDecimal rawCount, BigDecimal exactCorrectedHeight) {
        public boolean corrected() {
            return decision == Decision.CORRECTED_FROM_RAW || decision == Decision.CORRECTED_FROM_STORED;
        }
    }

    public static Result evaluate(Scope scope, Sample sample) {
        if (!scope.systemId().equals(sample.systemId()) || !scope.sourceId().equals(sample.sourceId()))
            return preserve(sample, Decision.SKIPPED, "OTHER_SYSTEM_OR_SOURCE");
        if (sample.sampledAt() == null)
            return preserve(sample, Decision.UNPROVEN, "MISSING_SAMPLE_TIME");
        if (sample.sampledAt().isBefore(scope.fromInclusive()) || !sample.sampledAt().isBefore(scope.toExclusive()))
            return preserve(sample, Decision.SKIPPED, "OUTSIDE_CALIBRATION_INTERVAL");
        if (blank(sample.captureId()) || sample.sequence() < 0)
            return preserve(sample, Decision.UNPROVEN, "MISSING_BATCH_IDENTITY");
        if (blank(sample.deviceId()) || !sample.deviceId().equals(scope.devicesBySlot().get(sample.slot())))
            return preserve(sample, Decision.UNPROVEN, "DEVICE_BINDING_CONFLICT");
        if (sample.correctedToTarget() || matchesVersion(sample.mappingVersion(), scope.targetCalibration().mappingVersion()))
            return preserve(sample, Decision.ALREADY_CORRECTED, "TARGET_CALIBRATION");
        var quality = sample.quality() == null ? Quality.UNKNOWN : sample.quality();
        if (quality != Quality.ENCODER_MEASURED)
            return preserve(sample, quality == Quality.UNKNOWN ? Decision.UNPROVEN : Decision.SKIPPED, quality.name());
        if (sample.rawCount() != null && !validRaw(sample.rawCount()))
            return preserve(sample, Decision.UNPROVEN, "INVALID_ENCODER_COUNT");

        var old = scope.oldCalibration();
        var target = scope.targetCalibration();
        var corroborated = sample.corroboratedCalibration();
        if (sample.mappingVersion() != null && !matchesVersion(sample.mappingVersion(), old.mappingVersion()))
            return preserve(sample, corroborated == null ? Decision.SKIPPED : Decision.UNPROVEN,
                    corroborated == null ? "OTHER_MAPPING_VERSION" : "CONFLICTING_MAPPING_PROOF");
        if (corroborated != null && !sameCalibration(old, corroborated, sample.slot()))
            return preserve(sample, Decision.UNPROVEN, "CONFLICTING_CALIBRATION_PROOF");
        if (sample.mappingVersion() == null && corroborated == null)
            return preserve(sample, Decision.UNPROVEN, "MISSING_BATCH_CALIBRATION");
        if (scope.rule() == Rule.VERIFIED_LOWEST_100) return evaluateVerifiedLowest(scope, sample);
        if (verifiedLowest(old, sample.slot()) != null)
            return preserve(sample, Decision.ALREADY_CORRECTED, "VERIFIED_LOWEST_ANCHORED_AT_ONE_METRE");

        var expected = REFERENCE_COUNTS.get(sample.slot());
        if (!DRUM_CURVE.equals(old.curveKey()) || !DRUM_CURVE.equals(target.curveKey())
                || !sameNumber(old.referenceHeight(), OLD_REFERENCE) || !sameNumber(target.referenceHeight(), NEW_REFERENCE)
                || !sameNumber(old.referenceCounts().get(sample.slot()), expected)
                || !sameNumber(target.referenceCounts().get(sample.slot()), expected))
            return preserve(sample, Decision.UNPROVEN, "NOT_THE_CONFIRMED_REFERENCE_TRANSLATION");
        var newLowest = verifiedLowest(target, sample.slot());
        if (newLowest != null && (!sameNumber(newLowest, expected) || !sameNumber(target.verifiedLowestHeight(), NEW_REFERENCE)))
            return preserve(sample, Decision.UNPROVEN, "TARGET_LOWEST_REFERENCE_DIFFERS");
        if (!validPrecision(sample.persistedHeight(), sample.persistedScale()))
            return preserve(sample, Decision.UNPROVEN, "MISSING_OR_INCONSISTENT_ACTUAL_HEIGHT_PRECISION");

        if (sample.rawCount() != null) {
            var displacement = PlcEngineering.height(sample.rawCount(), expected);
            var oldExact = OLD_REFERENCE.add(displacement);
            if (!sameNumber(sample.persistedHeight(), rounded(oldExact, sample.persistedScale())))
                return preserve(sample, Decision.UNPROVEN, "RAW_DOES_NOT_REPRODUCE_PERSISTED_HEIGHT");
            return corrected(sample, Decision.CORRECTED_FROM_RAW, "VERIFIED_RAW", NEW_REFERENCE.add(displacement));
        }
        return corrected(sample, Decision.CORRECTED_FROM_STORED, "VERIFIED_STORED_ENGINEERING_HEIGHT",
                sample.persistedHeight().subtract(OLD_REFERENCE.subtract(NEW_REFERENCE)));
    }

    private static Result evaluateVerifiedLowest(Scope scope, Sample sample) {
        var old = scope.oldCalibration();
        var target = scope.targetCalibration();
        if (!matchesVerifiedLowest(old,false) || !matchesVerifiedLowest(target,true))
            return preserve(sample, Decision.UNPROVEN, "LOWEST_CALIBRATION_MISMATCH");
        if (sample.mappingVersion() == null || sample.rawCount() == null)
            return preserve(sample, Decision.UNPROVEN, "MISSING_SAME_BATCH_ENCODER");
        if (!validPrecision(sample.persistedHeight(), sample.persistedScale()))
            return preserve(sample, Decision.UNPROVEN, "MISSING_OR_INCONSISTENT_ACTUAL_HEIGHT_PRECISION");
        var previous = height(old, sample.slot(), sample.rawCount());
        if (!sameNumber(sample.persistedHeight(), rounded(previous, sample.persistedScale())))
            return preserve(sample, Decision.UNPROVEN, "RAW_DOES_NOT_REPRODUCE_PERSISTED_HEIGHT");
        return corrected(sample,Decision.CORRECTED_FROM_RAW,"VERIFIED_1M_ANCHOR_AND_ENCODER",
                height(target,sample.slot(),sample.rawCount()));
    }

    static BigDecimal height(Calibration calibration, int slot, BigDecimal raw) {
        var reference = calibration.referenceCounts().get(slot);
        var reading = PlcEngineering.height(raw,reference);
        var lowest = PlcEngineering.height(calibration.verifiedLowestCounts().get(slot),reference);
        return reading == null || lowest == null ? null : calibration.verifiedLowestHeight().add(reading.subtract(lowest));
    }

    static boolean matchesVerifiedLowest(Calibration calibration, boolean target) {
        return DRUM_CURVE.equals(calibration.curveKey()) && sameNumber(calibration.referenceHeight(),NEW_REFERENCE)
                && sameNumber(calibration.verifiedLowestHeight(),NEW_REFERENCE)
                && numericMapEquals(calibration.referenceCounts(),REFERENCE_COUNTS)
                && numericMapEquals(calibration.verifiedLowestCounts(),target?CONFIRMED_LOWEST:PREVIOUS_LOWEST);
    }

    private static boolean numericMapEquals(Map<Integer,BigDecimal> actual,Map<Integer,BigDecimal> expected) {
        return actual.keySet().equals(expected.keySet()) && expected.entrySet().stream()
                .allMatch(e -> sameNumber(actual.get(e.getKey()),e.getValue()));
    }

    private static boolean sameCalibration(Calibration old, Calibration evidence, int slot) {
        return (evidence.mappingVersion() == null || matchesVersion(evidence.mappingVersion(), old.mappingVersion()))
                && Objects.equals(old.curveKey(), evidence.curveKey())
                && sameNumber(old.referenceHeight(), evidence.referenceHeight())
                && sameNumber(old.verifiedLowestHeight(), evidence.verifiedLowestHeight())
                && sameNumber(old.referenceCounts().get(slot), evidence.referenceCounts().get(slot))
                && sameNumber(verifiedLowest(old, slot), verifiedLowest(evidence, slot));
    }

    private static BigDecimal verifiedLowest(Calibration calibration, int slot) {
        var value = calibration.verifiedLowestCounts().get(slot);
        return value == null || value.signum() == 0 ? null : value;
    }

    private static boolean matchesVersion(Long sampled, Long published) {
        return sampled != null && sampled.equals(published);
    }

    private static boolean sameNumber(BigDecimal a, BigDecimal b) {
        return a == null ? b == null : b != null && a.compareTo(b) == 0;
    }

    private static boolean validRaw(BigDecimal raw) {
        return raw.signum() != 0 && raw.stripTrailingZeros().scale() <= 0
                && raw.compareTo(BigDecimal.valueOf(Integer.MIN_VALUE)) >= 0
                && raw.compareTo(BigDecimal.valueOf(Integer.MAX_VALUE)) <= 0;
    }

    private static boolean validPrecision(BigDecimal height, int scale) {
        return height != null && scale >= 0 && scale <= 64
                && Math.max(0, height.stripTrailingZeros().scale()) <= scale;
    }

    private static BigDecimal rounded(BigDecimal value, int scale) {
        return value.setScale(scale, RoundingMode.HALF_UP);
    }

    private static Result preserve(Sample sample, Decision decision, String reason) {
        return new Result(decision, reason, sample.persistedHeight(), null, sample.rawCount(), null);
    }

    private static Result corrected(Sample sample, Decision decision, String reason, BigDecimal exact) {
        return new Result(decision, reason, sample.persistedHeight(), rounded(exact, sample.persistedScale()),
                sample.rawCount(), exact);
    }

    private static boolean blank(String value) { return value == null || value.isBlank(); }
}
