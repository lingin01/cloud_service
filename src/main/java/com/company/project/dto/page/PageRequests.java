package com.company.project.dto.page;

import com.company.project.domain.bo.ExportTaskBo;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.Data;
import lombok.EqualsAndHashCode;
import org.springframework.format.annotation.DateTimeFormat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;

/** 页面 HTTP 输入。只校验请求格式、必填条件与响应预算，不判断采样时间是否过期。 */
public final class PageRequests {
    private PageRequests() {}

    @Data
    public static class SystemQuery {
        @NotBlank private String systemCode;
    }

    @Data @EqualsAndHashCode(callSuper = true)
    public static class WinchQuery extends SystemQuery {
        @NotBlank private String winchCode;
    }

    @Data @EqualsAndHashCode(callSuper = true)
    public static class WinchAverageQuery extends WinchQuery {
        @NotBlank @Pattern(regexp = "DAY|MONTH|YEAR") private String comparisonView;
        @NotBlank @Size(max = 255)
        @Pattern(regexp = "(ROPE1|ROPE2|SERVO|ROPE_TOTAL)(,(ROPE1|ROPE2|SERVO|ROPE_TOTAL))*")
        private String sources;
    }

    /** 设备趋势查询支持按轮次或周期对比，并限制单位和曲线的分页大小。 */
    @Data @EqualsAndHashCode(callSuper = true)
    public static class WinchTrendQuery extends WinchQuery {
        @NotBlank @Pattern(regexp = "FORCE_COMPARISON") private String viewType;
        @NotBlank @Pattern(regexp = "COUNT|DAY|MONTH|QUARTER|HALF_YEAR|YEAR") private String comparisonView;
        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) private LocalDate periodStartDate;
        @NotBlank @Pattern(regexp = "OVERVIEW|RAW") private String resolution = "OVERVIEW";
        private String cursor;
        @Min(1) @Max(2000) private int maxPointsPerSeries = 500;
        @Min(1) @Max(10) private int unitPageSize = 5;
        private boolean metadataOnly;
        @Size(max = 128) private String recordCode;
        @Pattern(regexp = "(ROPE1|ROPE2|SERVO|ROPE_TOTAL|SPEED|SYSTEM_ROPE_TOTAL)(,(ROPE1|ROPE2|SERVO|ROPE_TOTAL|SPEED|SYSTEM_ROPE_TOTAL)){0,5}")
        private String sources;
    }

    @Data @EqualsAndHashCode(callSuper = true)
    public static class PagedSystemQuery extends SystemQuery {
        @Min(1) private int page = 1;
        @Min(1) @Max(100) private int pageSize = 10;
    }

    @Data @EqualsAndHashCode(callSuper = true)
    public static class RunListQuery extends PagedSystemQuery {
        @NotBlank @Pattern(regexp = "RUN") private String scope;
        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) private OffsetDateTime startTime;
        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) private OffsetDateTime endTime;
        @AssertTrue private Boolean endExclusive;
        @NotBlank @Pattern(regexp = "ENDED|INTERRUPTED|ALL") private String stateRange = "ENDED";
        @NotBlank @Pattern(regexp = "STARTED|FIRST_OBSERVED") private String dateBasis = "STARTED";
        private boolean includeAvailableDates;
        private String availableDatesCursor;
        @Pattern(regexp = "NORMAL_COMPLETED|ABNORMAL_COMPLETED|ABNORMAL_ENDED|COMPLETED|INCOMPLETE|FAULT_TERMINATED") private String runResult;
        private String winchCode;
        @AssertTrue(message = "startTime 必须早于 endTime")
        public boolean isRangeValid() {
            return startTime==null && endTime==null ? "INTERRUPTED".equals(stateRange)
                    : startTime!=null && endTime!=null && Boolean.TRUE.equals(endExclusive) && increasing(startTime,endTime);
        }
    }

    /** 单轮详情查询按设备、测量来源、时间和高度筛选。 */
    @Data @EqualsAndHashCode(callSuper = true)
    public static class RunDetailQuery extends SystemQuery {
        @NotBlank private String recordCode;
        private boolean deferRecentCompletion;
        private boolean comparisonOnly;
        @NotBlank @Pattern(regexp = "kg|t") private String forceUnit = "kg";
        @Pattern(regexp = "MONTH") private String yearGrouping;
        @NotBlank @Pattern(regexp = "OVERVIEW|RAW") private String resolution = "OVERVIEW";
        private String cursor;
        private String eventCursor;
        @Min(1) @Max(2000) private int maxPointsPerSeries = 500;
        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) private OffsetDateTime fromAt;
        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) private OffsetDateTime toAt;
        private BigDecimal heightMin;
        private BigDecimal heightMax;
        private String winchCode;
        @Pattern(regexp = "[1-4](,[1-4]){0,3}") private String groupNos;
        @Pattern(regexp = "(ROPE1|ROPE2|SERVO|ROPE_TOTAL|SPEED|SYSTEM_ROPE_TOTAL)(,(ROPE1|ROPE2|SERVO|ROPE_TOTAL|SPEED|SYSTEM_ROPE_TOTAL)){0,5}")
        private String sources;
        @AssertTrue(message = "fromAt/toAt、heightMin/heightMax 必须分别成对且范围有序")
        public boolean isRangeValid() {
            return paired(fromAt, toAt) && increasing(fromAt, toAt)
                    && paired(heightMin, heightMax)
                    && (heightMin == null || heightMin.compareTo(heightMax) <= 0);
        }
    }

    @Data @EqualsAndHashCode(callSuper = true)
    public static class SamplePointQuery extends SystemQuery {
        @NotBlank private String recordCode;
        @NotBlank private String sampleKey;
        private String winchCode;
    }

    @Data @EqualsAndHashCode(callSuper = true)
    public static class LatestAlarmQuery extends SystemQuery {
        private String deviceCode;
    }

    @Data @EqualsAndHashCode(callSuper = true)
    public static class AlarmChangesQuery extends LatestAlarmQuery {
        private String cursor;
    }

    @Data @EqualsAndHashCode(callSuper = true)
    public static class AlarmHistoryQuery extends PagedSystemQuery {
        private String deviceCode;
        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) private OffsetDateTime startTime;
        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) private OffsetDateTime endTime;
        @Pattern(regexp = "[A-Za-z0-9_-]{1,64}") private String beforeEventCode;
        @NotBlank @Pattern(regexp = "TODAY|7D|30D|CUSTOM") private String range = "30D";
        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) private LocalDate startDate;
        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) private LocalDate endDate;
        // 显式空串表示用户未选择任何等级，与省略参数不同。
        @Pattern(regexp = "(?:(?:NORMAL|SERIOUS)(?:,(?:NORMAL|SERIOUS))*)?")
        private String levels = "NORMAL,SERIOUS";
        private boolean includeUnclassified;
        @AssertTrue(message = "补查须提供首尾时间，最多24小时，页码保持为1")
        public boolean isTimeWindowValid() {
            if (startTime == null && endTime == null) return beforeEventCode == null;
            return startTime != null && endTime != null && endTime.isAfter(startTime)
                    && java.time.Duration.between(startTime,endTime).compareTo(java.time.Duration.ofHours(24))<=0
                    && getPage() == 1;
        }
        @AssertTrue(message = "CUSTOM 须提供首尾包含的日期范围，最多 366 天")
        // 自定义告警日期首尾都包含，查询层会转成左闭右开区间。
        public boolean isCustomRangeValid() {
            if (!"CUSTOM".equals(range)) return true;
            return startDate != null && endDate != null && !endDate.isBefore(startDate)
                    && ChronoUnit.DAYS.between(startDate, endDate) < 366;
        }
    }

    @Data @EqualsAndHashCode(callSuper = true)
    public static class EventHistoryQuery extends PagedSystemQuery {
        @NotNull @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) private OffsetDateTime startTime;
        @NotNull @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) private OffsetDateTime endTime;
        @NotBlank @Pattern(regexp = "ALL|NON_ALARM|ALARM") private String recordKind = "ALL";
        private String deviceCode;
        @Pattern(regexp = "UP|DOWN|STOP") private String direction;
        private String recordCode;
        @AssertTrue(message = "startTime 必须早于 endTime")
        public boolean isRangeValid() { return increasing(startTime, endTime); }
    }

    @Data @EqualsAndHashCode(callSuper = true)
    public static class ArchiveQuery extends WinchQuery {
        @NotBlank @Pattern(regexp = "TENSION|SPEED") private String metric;
        @Pattern(regexp = "WINCH_TENSION|TRACTION_ROPE_TENSION|TOTAL_TENSION") private String tensionMetric;
        @NotBlank @Pattern(regexp = "DAY|WEEK|MONTH|QUARTER|HALF_YEAR|YEAR") private String period = "WEEK";
        @NotBlank @Pattern(regexp = "SELECTED_PERIODS|PREVIOUS_RUN|HISTORY_AVERAGE|PREVIOUS_PERIOD|YEAR_ON_YEAR")
        private String comparisonType = "PREVIOUS_RUN";
        private String recordCode;
        @NotNull @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) private LocalDate changeStartDate;
        @NotNull @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) private LocalDate changeEndDate;
        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) private LocalDate currentStartDate;
        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) private LocalDate currentEndDate;
        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) private LocalDate referenceStartDate;
        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) private LocalDate referenceEndDate;
        // 接收旧别名仅用于明确拒绝，绝不猜测两个图的范围。
        private String compareStart;
        private String compareEnd;
        private String cursor;
        @Min(1) @Max(2000) private int maxPointsPerSeries = 500;
        @AssertTrue(message = "拉力查询须提供 tensionMetric")
        public boolean isTensionMetricValid() { return !"TENSION".equals(metric) || tensionMetric != null; }
        @AssertTrue(message = "RANGE_INCOMPLETE: 请按比较方式提交独立且完整的日期范围或 recordCode")
        // 不同比较方式分别要求明确的日期范围或轮次编号。
        public boolean isComparisonRangeValid() {
            if (compareStart != null || compareEnd != null || !increasing(changeStartDate, changeEndDate)) return false;
            if (!paired(currentStartDate, currentEndDate) || !increasing(currentStartDate, currentEndDate)
                    || !paired(referenceStartDate, referenceEndDate) || !increasing(referenceStartDate, referenceEndDate)) return false;
            if ("PREVIOUS_RUN".equals(comparisonType) || "HISTORY_AVERAGE".equals(comparisonType)) {
                return recordCode != null && !recordCode.isBlank() && currentStartDate == null
                        && (!"PREVIOUS_RUN".equals(comparisonType) || referenceStartDate == null);
            }
            if (recordCode != null || currentStartDate == null) return false;
            return "SELECTED_PERIODS".equals(comparisonType) ? referenceStartDate != null : referenceStartDate == null;
        }
    }

    private static final String EXPORT_TYPE_PATTERN =
            "RUN_LIST|RUN_MERGED|RUN_SAMPLES|RUN_ARCHIVE|EXCEPTIONS|PERIOD_STATISTICS|PERIOD_RUN_STATISTICS|FORCE_DATA|TOTAL_FORCE_RUNS|TOTAL_FORCE_HEIGHTS|FORCE_READINGS|DEVICE_FORCE_TOTALS|RUN_DETAIL|RUN_SIMPLE|RUN_FULL";

    @Data @EqualsAndHashCode(callSuper = true)
    public static class ExportListQuery extends PagedSystemQuery {
        @Pattern(regexp = EXPORT_TYPE_PATTERN) private String exportType;
        @Pattern(regexp = "QUEUED|RUNNING|SUCCESS|FAILED") private String state;
        public ExportListQuery() { setPageSize(20); }
    }

    public record EmergencyStopRequest(
            @NotBlank String systemCode,
            @NotBlank @Pattern(regexp = "[A-Za-z0-9._-]{1,128}") String requestId,
            @Size(max = 512) String reason,
            com.company.project.domain.param.cleaning.EmergencyStopParam.RealtimeState clientRealtimeState) {
        public EmergencyStopRequest(String systemCode,String requestId,String reason) { this(systemCode,requestId,reason,null); }
    }

    public record ParameterUnlockRequest(@NotBlank String systemCode,
                                         @NotBlank @Size(max = 72) String password) {}

    public record ParameterPasswordRequest(@NotBlank String systemCode,
                                            @NotBlank @Size(min = 4, max = 72) String password) {}

    /** 页面以小时分钟表示启动时刻，以分钟提交运行间隔。 */
    public record ParameterUpdateRequest(
            @NotBlank String systemCode,
            @NotBlank @Pattern(regexp = "[A-Za-z0-9._-]{1,128}") String requestId,
            @NotBlank String expectedVersion,
            @NotBlank @Pattern(regexp = "(?:[01][0-9]|2[0-3]):[0-5][0-9]") String startTime,
            @com.fasterxml.jackson.databind.annotation.JsonDeserialize(using=com.company.project.domain.bo.plc.AlarmRules.StrictInteger.class)
            @NotNull @Min(1) @Max(value = com.company.project.domain.bo.CleaningSettingsBo.MAX_INTERVAL_MINUTES,
                    message = "运行间隔最多为7天") Integer intervalMinutes,
            @NotNull @DecimalMin("1") @DecimalMax("10") BigDecimal speedMPerMinute,
            @com.fasterxml.jackson.databind.annotation.JsonDeserialize(using=com.company.project.domain.bo.plc.AlarmRules.StrictInteger.class)
            @Min(60) @Max(1966020) Integer topDwellSeconds,
            @com.fasterxml.jackson.databind.annotation.JsonDeserialize(using=com.company.project.domain.bo.plc.AlarmRules.StrictInteger.class)
            @Min(1) @Max(32767) Integer topStayTime,
            @DecimalMin("1") @DecimalMax("10") BigDecimal downSpeedMPerMinute,
            @Size(max=120) String expectedObservedVersion) {
        public ParameterUpdateRequest(String systemCode, String requestId, String expectedVersion, String startTime,
                Integer intervalMinutes, BigDecimal speedMPerMinute) {
            this(systemCode, requestId, expectedVersion, startTime, intervalMinutes, speedMPerMinute, null, null, null, null);
        }

        public ParameterUpdateRequest(String systemCode, String requestId, String expectedVersion, String startTime,
                Integer intervalMinutes, BigDecimal speedMPerMinute, Integer topDwellSeconds) {
            this(systemCode, requestId, expectedVersion, startTime, intervalMinutes, speedMPerMinute, topDwellSeconds, null, null, null);
        }

        @AssertTrue(message = "设定速度请输入 1～10 米/分的整数")
        public boolean isWholeSpeed() {
            return (speedMPerMinute == null || speedMPerMinute.stripTrailingZeros().scale() <= 0)
                    && (downSpeedMPerMinute == null || downSpeedMPerMinute.stripTrailingZeros().scale() <= 0);
        }

        @AssertTrue(message = "顶部停留请输入 1～32767 的整数分钟")
        public boolean isWholeDwellMinutes() {
            return topDwellSeconds == null || topDwellSeconds % 60 == 0;
        }

        public Integer effectiveTopDwellSeconds() {
            if (topStayTime == null) return topDwellSeconds;
            int seconds = Math.multiplyExact(topStayTime, 60);
            if (topDwellSeconds != null && topDwellSeconds != seconds)
                throw new IllegalArgumentException("两种顶部停留字段的值不一致");
            return seconds;
        }
    }

    /** 阈值写入单位保持t；所有响应中的阈值单位为kg。 */
    public record ThresholdValue(
            @NotBlank String sensorCode,
            @NotNull @DecimalMin(value = "0", inclusive = false) BigDecimal alarmThreshold,
            @NotNull @DecimalMin(value = "0", inclusive = false) BigDecimal safetyValue) {
        @AssertTrue(message = "预警阈值必须小于保护阈值")
        public boolean isOrderValid() {
            return alarmThreshold == null || safetyValue == null || alarmThreshold.compareTo(safetyValue) < 0;
        }
    }

    public record ThresholdUpdateRequest(
            @NotBlank String systemCode,
            @NotBlank String winchCode,
            @NotBlank @Pattern(regexp = "[A-Za-z0-9._-]{1,128}") String requestId,
            @NotBlank String expectedVersion,
            @NotNull @Size(min = 2, max = 2) List<@NotNull @Valid ThresholdValue> thresholds) {
        @AssertTrue(message = "两路传感器编号不能重复")
        public boolean isDistinctSensors() {
            return thresholds == null || thresholds.stream().anyMatch(v -> v == null || v.sensorCode() == null)
                    || thresholds.stream().map(ThresholdValue::sensorCode).distinct().count() == thresholds.size();
        }
    }

    /** 导出只接收已提交筛选条件，不接收 SQL 或页面分页参数。 */
    public record ExportFilters(
            OffsetDateTime startTime, OffsetDateTime endTime,
            String recordCode, @Size(min = 1, max = 100) List<@NotBlank String> recordCodes,
            @Size(min = 1, max = 100) List<@NotBlank String> eventCodes,
            String winchCode, String deviceCode,
            @Pattern(regexp = "ALL_UP|PRODUCTION_UP|RECOVERY_UP|MAINTENANCE_UP|UNCLASSIFIED_UP") String motionRole,
            @Pattern(regexp = "UP|DOWN|STOP") String direction,
            @Pattern(regexp = "NORMAL_COMPLETED|ABNORMAL_COMPLETED|ABNORMAL_ENDED|COMPLETED|INCOMPLETE|FAULT_TERMINATED") String runResult,
            @Pattern(regexp = "(?:(?:NORMAL|SERIOUS)(?:,(?:NORMAL|SERIOUS))*)?") String levels,
            @Pattern(regexp = "DAY|WEEK|MONTH|QUARTER|HALF_YEAR|YEAR") String period,
            LocalDate startDate, LocalDate endDate,
            @Pattern(regexp = "TENSION|SPEED") String metric,
            @Pattern(regexp = "ROPE_TENSION|SERVO_TENSION|WINCH_TENSION|TRACTION_ROPE_TENSION|TOTAL_TENSION") String tensionMetric,
            @Pattern(regexp = "MANUAL|AUTO") String operationMode,
            @Pattern(regexp = "SENSOR|MOTOR") String source,
            @Positive Long deviceId, @Positive Long componentId,
            BigDecimal heightMin, BigDecimal heightMax,
            @Size(min = 1, max = 100) List<@NotBlank @Pattern(regexp = "[1-9][0-9]{0,18}") String> sampleIds,
            @Pattern(regexp = "ROPE_[1-9][0-9]{0,4}|SERVO|SENSOR_TOTAL|SERVO_TOTAL") String sourceKey,
            @Size(min = 1, max = 4) List<@NotNull @Min(1) @Max(4) Integer> winchSlots) {
        public ExportFilters(OffsetDateTime startTime, OffsetDateTime endTime, String recordCode,
                             List<String> recordCodes, List<String> eventCodes, String winchCode, String deviceCode,
                             String motionRole, String direction, String runResult, String levels, String period,
                             LocalDate startDate, LocalDate endDate, String metric, String tensionMetric) {
            this(startTime, endTime, recordCode, recordCodes, eventCodes, winchCode, deviceCode, motionRole,
                    direction, runResult, levels, period, startDate, endDate, metric, tensionMetric,
                    null, null, null, null, null, null, null, null, null);
        }
        // 指定编号集合与按时间或日期范围导出是互斥的入口。
        public boolean isSelectionValid() {
            if (!paired(startTime, endTime) || !increasing(startTime, endTime)
                    || !paired(startDate, endDate) || !increasing(startDate, endDate)
                    || heightMin != null && heightMax != null && heightMin.compareTo(heightMax) > 0
                    || recordCode != null && recordCode.isBlank()) return false;
            if (sampleIds != null) return startTime == null && startDate == null
                    && recordCodes == null && eventCodes == null;
            if (recordCode != null && startTime != null) return recordCodes == null && eventCodes == null && startDate == null;
            int selections = (recordCode == null ? 0 : 1) + (recordCodes == null ? 0 : 1)
                    + (eventCodes == null ? 0 : 1) + (startTime == null ? 0 : 1) + (startDate == null ? 0 : 1);
            return selections == 1 && (recordCode == null || !recordCode.isBlank());
        }
    }

    public record ExportCreateRequest(
            @NotBlank String systemCode,
            @NotBlank @Pattern(regexp = "[A-Za-z0-9._-]{1,128}") String requestId,
            @NotBlank @Pattern(regexp = EXPORT_TYPE_PATTERN) String exportType,
            @Pattern(regexp = "t|kg") String unit,
            @NotNull @Valid ExportFilters filters) {
        public ExportCreateRequest { if (unit == null) unit = "t"; }

        @AssertTrue(message = "导出须选择编号集合或有序范围，不能混用")
        public boolean isSelectionValid() {
            return filters == null || ExportTaskBo.isForceManagementType(exportType) || filters.isSelectionValid();
        }

        @AssertTrue(message = "导出条件与 exportType 不匹配")
        // 每种导出类型只接受与该类数据匹配的筛选方式。
        public boolean isTypeSelectionValid() {
            if (filters == null || exportType == null) return true;
            var slots = filters.winchSlots();
            if (slots != null && (!ExportTaskBo.isRunWorkbook(exportType) || slots.isEmpty()
                    || slots.stream().distinct().count() != slots.size())) return false;
            boolean height = filters.heightMin() != null || filters.heightMax() != null;
            boolean forceIdentity = filters.operationMode() != null || filters.source() != null
                    || filters.deviceId() != null || filters.componentId() != null || filters.sampleIds() != null;
            boolean hasRange = filters.startTime() != null;
            boolean hasRecord = filters.recordCode() != null;
            boolean hasRecords = filters.recordCodes() != null;
            boolean hasDevice = filters.winchCode() != null || filters.deviceCode() != null;
            boolean hasDates = filters.startDate() != null || filters.endDate() != null;
            boolean hasEvents = filters.eventCodes() != null;
            boolean commonOnly = !forceIdentity && !height && !(hasRange && hasRecord);
            boolean noMotion = filters.motionRole() == null && filters.direction() == null && filters.levels() == null;
            boolean noPeriod = !hasDates && filters.period() == null;
            boolean noMetric = filters.metric() == null && filters.tensionMetric() == null;
            boolean management = ExportTaskBo.isForceManagementType(exportType);
            if (management || ExportTaskBo.isSingleRunExport(exportType)) {
                boolean base = "t".equals(unit) && noMotion && noPeriod && noMetric && !hasDevice
                        && !hasEvents && !hasRecords && !height && filters.runResult() == null;
                if (!base) return false;
                if (!management) return hasRecord && !hasRange && !forceIdentity && filters.sourceKey() == null;
                return !hasRecord && filters.operationMode() == null && filters.source() == null
                        && filters.componentId() == null && filters.sampleIds() == null;
            }
            if (filters.sourceKey() != null) return false;
            return switch (exportType) {
                case "FORCE_DATA" -> noMotion && noPeriod && noMetric && !hasEvents && !hasRecords
                        && filters.runResult() == null && !hasDevice
                        && (hasRange || hasRecord || filters.sampleIds() != null);
                case "TOTAL_FORCE_RUNS" -> commonOnly && noMotion && noMetric && noPeriod && !hasEvents && !hasDevice;
                case "TOTAL_FORCE_HEIGHTS" -> hasRecord && !hasRange && !forceIdentity && !hasDevice
                        && noMotion && noMetric && noPeriod && filters.runResult() == null;
                case "RUN_LIST", "RUN_SAMPLES", "RUN_ARCHIVE" -> commonOnly && !hasEvents && !hasDates;
                case "RUN_MERGED" -> commonOnly && hasRange && !hasRecord && !hasRecords && !hasEvents && !hasDevice
                        && noMotion && noPeriod && noMetric && filters.runResult()==null && "t".equals(unit);
                case "EXCEPTIONS" -> commonOnly && !hasRecord && !hasRecords && !hasDates;
                case "PERIOD_STATISTICS", "PERIOD_RUN_STATISTICS" -> commonOnly && hasDates && filters.period() != null;
                default -> false;
            };
        }
    }

    private static boolean paired(Object left, Object right) { return (left == null) == (right == null); }
    private static boolean increasing(OffsetDateTime from, OffsetDateTime to) {
        return from == null || to == null || from.toInstant().isBefore(to.toInstant());
    }
    private static boolean increasing(LocalDate from, LocalDate to) {
        return from == null || to == null || from.isBefore(to);
    }
}
