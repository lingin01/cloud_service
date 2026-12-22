package com.company.project.vo.page;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.company.project.domain.bo.telemetry.RunHistoryBo.HistoricalTiming;
import com.company.project.domain.bo.telemetry.HistoryTimingDisplay;
import lombok.Builder;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

/** 新页面的公开返回契约。力值统一为kg，高度m，速度m/min；不按页面小数位舍入。
 * 可空字段明确输出null，未知事实不填默认测量值。导出文件遵循任务显式选择的单位。 */
public final class PageResponses {
    private PageResponses() {}

    /** 首页完整快照，采集时间和推送时间分别提供。 */
    @Builder(toBuilder = true) @JsonInclude(JsonInclude.Include.ALWAYS)
    public record HomeSnapshot(
            String systemCode, String systemName, boolean available, String operationMode, boolean operationModeConfirmed, String automaticRunStage,
            String systemStatus, String systemStatusText, boolean statusValid, Boolean online, String startTime, String nextStartTime,
            String nextStartDate, boolean nextStartTimeRetained,
            BigDecimal systemHeight, BigDecimal systemCurrentHeight, String systemHeightQuality, Boolean isMoving, String movementDirection,
            BigDecimal averageTension, BigDecimal averageSpeed, String averageSpeedSource, String averageSpeedQuality,
            @JsonInclude(JsonInclude.Include.NON_NULL) Instant averageSpeedObservedAt, String captureId, String sequence,
            String sourceCode, String acquisitionSessionId,
            @JsonInclude(JsonInclude.Include.NON_NULL) Instant updatedAt, Instant asOf,
            @JsonInclude(JsonInclude.Include.NON_NULL) Instant pushedAt,
            List<Winch> winches, List<Sensor> sensors, List<FaultSource> faultSources, List<Notice> notices,
            BigDecimal totalTension, java.util.Map<String,BigDecimal> plcValues, String forceUnit,HeightLimits heightLimits,String heightPositionText,
            BigDecimal initialHeight) {
        public HomeSnapshot { forceUnit = "kg"; }
    }

    @Builder(toBuilder = true) @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Winch(
            String winchCode, String winchName, Integer groupNo,
            String operatingStatus, String statusText, boolean statusValid,
            String direction, String directionText, BigDecimal speed, String speedSource, String speedQuality, String speedMissingReason,
            @JsonInclude(JsonInclude.Include.NON_NULL) Instant speedObservedAt, List<String> sensorCodes,
            BigDecimal totalTension, BigDecimal currentHeight, String heightQuality, BigDecimal torqueForce, String forceUnit,String heightPositionText,
            BigDecimal initialHeight) {
        public Winch { forceUnit = "kg"; }
    }

    @Builder(toBuilder = true) @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Sensor(
            String sensorCode, String sensorName, String winchCode, Integer groupNo, Integer ropeNo,
            String metric, String position, BigDecimal pressure, String unit,
            String status, String statusText, boolean statusValid, String quality, String missingReason, Instant observedAt,
            BigDecimal alarmThreshold, BigDecimal safetyValue) {}

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record FaultSource(String objectType, String objectCode, String objectName,
                              String faultCode, String reasonCode, String message) {}

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Notice(String code, String message, String objectType, String objectCode) {}

    /** 命令当前状态和现场执行确认分别返回。 */
    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record CommandReceipt(
            String systemCode, String requestId, String commandCode, String commandStatus,
            String phase, boolean requestSent, boolean writeAcknowledged, boolean deviceExecutionConfirmed,
            String message, Instant createdAt, Instant updatedAt, String errorCode, boolean pointReadbackConfirmed,
            @JsonInclude(JsonInclude.Include.NON_NULL) Integer confirmedWriteCount,
            @JsonInclude(JsonInclude.Include.NON_NULL) Integer expectedWriteCount,
            @JsonInclude(JsonInclude.Include.NON_NULL) ParameterReadback parameterReadback,
            boolean parameterDispatchConfirmed, boolean parameterDispatchRejected) {}

    public record ParameterReadback(Instant sampledAt, String quality) {}

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Settings(String startTime, Integer intervalMinutes, BigDecimal speedMPerMinute, Integer topDwellSeconds,
                           BigDecimal downSpeedMPerMinute) {
        public Settings(String startTime, Integer intervalMinutes, BigDecimal speedMPerMinute, Integer topDwellSeconds) {
            this(startTime, intervalMinutes, speedMPerMinute, topDwellSeconds, null);
        }
        @com.fasterxml.jackson.annotation.JsonProperty("topStayTime")
        public Integer topStayTime() {
            return topDwellSeconds == null || topDwellSeconds % 60 != 0 ? null : topDwellSeconds / 60;
        }

        public Settings(String startTime, Integer intervalMinutes, BigDecimal speedMPerMinute) {
            this(startTime, intervalMinutes, speedMPerMinute, null);
        }
    }

    /** 平台保存值与 PLC 生效值分开，编辑权限和工况限制单独返回。 */
    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ParameterSettingsResponse(
            String systemCode, String startTime, Integer intervalMinutes, BigDecimal speedMPerMinute,
            String savedVersion, Settings savedSettings, String appliedVersion, Settings appliedSettings,
            java.util.Map<String, com.company.project.domain.bo.StoredSettingsBo.Observation> appliedObservations,
            String applyStatus, String requestId, String commandCode, String message, Instant asOf,
            boolean canEdit, String editBlockedReason, boolean topDwellMapped, String topDwellReadbackQuality,
            boolean canAttemptWrite, String writeBlockedReason, String errorCode, CommandReceipt receipt, String observedVersion,
            boolean fullParameterSubmission) {}

    /** 响应阈值为kg；写请求ThresholdValue仍为t，编辑表单需换算后提交。 */
    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Threshold(String sensorCode, BigDecimal alarmThreshold, BigDecimal safetyValue) {}

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ThresholdSettings(
            String savedVersion, List<Threshold> savedThresholds, String appliedVersion,
            List<Threshold> effectiveThresholds, String applyStatus, String commandCode, String message, String forceUnit) {
        public ThresholdSettings { forceUnit = "kg"; }
    }

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ThresholdApplyResponse(
            String systemCode, String winchCode, String requestId, String commandCode, String status,
            String savedVersion, String configurationVersion, List<Threshold> effectiveThresholds,
            String confirmationState, String message, boolean demo, String forceUnit) {
        public ThresholdApplyResponse { forceUnit = "kg"; }
    }

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Measurement(BigDecimal value, String unit, String sourceName, String quality, String missingReason) {}

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record WinchDetailResponse(
            String systemCode, Winch winch, List<Sensor> sensors, BigDecimal currentHeight, String currentMode,
            BigDecimal setSpeedMPerMinute, String configurationVersion, Long todayCompletedCount,
            String countBasis, String countText, BigDecimal runningHours, String motionCoverage,
            Instant maintenanceAt, Measurement torqueForce, ThresholdSettings thresholdSettings,
            String statisticsState, List<Notice> notices, Instant updatedAt, Instant asOf, String forceUnit) {
        public WinchDetailResponse { forceUnit = "kg"; }
    }

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record TimeRange(Instant startAt, Instant endAt, boolean endExclusive) {}

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record DateRange(LocalDate startDate, LocalDate endDate, boolean endInclusive) {}

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record HeightLimits(BigDecimal min, BigDecimal max, String source, String configurationVersion) {}

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Aggregation(String method, BigDecimal heightBucketSize, String heightRuleVersion,
                              String computedVersion, String message) {}

    /** 可追溯到保存采样的曲线点，区分图上高度与实测高度。 */
    @Builder(toBuilder = true) @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ChartPoint(
            String sampleKey, String sampleFrameId, String sequence, Instant time,
            BigDecimal height, BigDecimal heightFrom, BigDecimal heightTo, BigDecimal value, BigDecimal speed,
            String direction, String motionRole, String quality, Boolean valueValid, Boolean speedValid,
            String missingReason, Long sampleCount, Long speedSampleCount,
            String heightRuleVersion, String computedVersion, BigDecimal actualHeight,
            BigDecimal minimum, BigDecimal maximum, Long contributingRuns, String segmentCode) {}

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ChartSegment(String segmentCode, String motionRole, boolean gapBefore, List<ChartPoint> points) {}

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ChartUnit(
            String id, String name, String recordCode, String periodType,
            Instant startAt, Instant endAt, boolean endExclusive, String rangeLabel, Instant dataThrough,
            String runState, String recordState, String runResult, String runResultText,
            Boolean abnormal, boolean empty, String emptyReason, Long includedRunCount, PeriodCounts counts,
            boolean statisticsPending, BigDecimal systemWorkSeconds) {}

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record PeriodCounts(long started, long normalCompleted, long abnormalCompleted, long abnormalEnded,
                               long completed, long finished, long running) {}

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record TrendSeries(
            String id, String unitId, String winchCode, String sourceRole, String sourceCode,
            String sourceSensorCode, String sourceSensorName, String metric, String periodRole,
            String name, String unit, boolean empty, String emptyReason, String rangeLabel, List<ChartSegment> segments,
            List<ChartPoint> points) {}

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record WinchTrendResponse(
            String systemCode, String winchCode, String kind, String comparisonView,
            List<ChartUnit> units, List<TrendSeries> series, BigDecimal heightMin, BigDecimal heightMax,
            HeightLimits heightLimits, TimeRange dataRange, Instant asOf, Instant updatedAt,
            String resolution, boolean complete, String nextCursor, Long totalUnits, Integer loadedUnits,
            Integer loadedPointCount, Aggregation aggregation, List<Notice> notices) {}

    public record WinchAverageResponse(List<AveragePeriod> periods) {}

    public record AveragePeriod(String id, String name, String periodType, LocalDate startDate,
                                OffsetDateTime dataThrough,
                                @JsonInclude(JsonInclude.Include.NON_NULL) String rangeLabel,
                                List<AverageSeries> series) {}

    public record AverageSeries(String source, List<AveragePoint> points) {}

    public record AveragePoint(BigDecimal heightM, BigDecimal valueT, BigDecimal valueKg,
                               @JsonInclude(JsonInclude.Include.NON_NULL) BigDecimal avgSpeedMPerMin) {}

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record EventSummary(
            String eventCode, String alarmCode, Boolean isAlarm, String recordCode,
            String objectType, String objectCode, String objectName, String direction,
            Instant occurredAt, String timeBasis, Instant actualOccurredAt, Instant firstObservedAt,
            String outcome, String outcomeText, Instant returnedAt, Instant resumedAt,
            Integer attemptCount, String reason, Boolean hasSnapshots,
            Integer faultCode, java.util.Map<String,BigDecimal> faultDetails, String message,
            Instant endedAt, Instant updatedAt, Long revision, String runCode, AlarmDriverDetails driverDetails) {}

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Coverage(String objectCode, String sourceRole, String coverage, Long validSamples,
                           Long invalidSamples, String message) {}

    @Builder(toBuilder = true) @JsonInclude(JsonInclude.Include.ALWAYS)
    public record RunEntry(
            String id, String runNo, String kind, String name, LocalDate startDate, @JsonInclude(JsonInclude.Include.NON_NULL) LocalDate endDate,
            Instant startedAt, @JsonInclude(JsonInclude.Include.NON_NULL) Instant endedAt, Instant firstObservedAt, Instant lastObservedAt,
            String state, String runResult, String completionKind, String runResultText, String statusText,
            String endReason, String endReasonText, String startMethod, String startMethodText, Long sequenceNo,
            Long durationSeconds, String durationText, Long motionDurationSeconds, @JsonInclude(JsonInclude.Include.NON_NULL) String timingBasis, @JsonInclude(JsonInclude.Include.NON_NULL) Long elapsedDurationSeconds,
            BigDecimal setSpeedMPerMinute, Integer intervalMinutes,
            @JsonInclude(JsonInclude.Include.NON_NULL) Long configuredIntervalSeconds, String startTime, String parameterVersion, @JsonInclude(JsonInclude.Include.NON_NULL) Integer topDwellSeconds,
            BigDecimal maxTension, BigDecimal minTension, BigDecimal averageTension, String unit, String extremaScope,
            Long waitDurationSeconds, String waitSettlement, Boolean waitEvidenceComplete, Boolean waitHasGap,
            @JsonInclude(JsonInclude.Include.NON_NULL) Instant waitSettledAt, @JsonInclude(JsonInclude.Include.NON_NULL) HistoricalTiming historicalTiming, HistoryTimingDisplay timingDisplay,
            @JsonInclude(JsonInclude.Include.NON_NULL) HistoryTimingDisplay.Breakdown timingEvidence,
            Integer abnormalCount, Integer alarmCount, Integer handlingAttemptCount,
            Integer runCount, Integer completedCount, Integer normalCompletedCount, Integer recoveredCount,
            Integer faultTerminatedCount, Integer incompleteCount, List<EventSummary> exceptionEvents,
            boolean exceptionEventsComplete, Long eventTotal, Boolean hasDataGap, Boolean boundaryConfirmed,
            String operatorName, List<Coverage> dataCoverage) {}

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record RunFilters(String scope, Instant startTime, Instant endTime, boolean endExclusive,
                             String dateBasis, String runResult, String winchCode, String stateRange) {}

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record RunListResponse(
            String systemCode, List<RunEntry> entries, long total, int page, int pageSize, RunFilters filters,
            List<LocalDate> availableDates, boolean availableDatesComplete, String availableDatesNextCursor,
            String datesBasis, Instant asOf, Instant enabledFrom, TimeRange dataRange) {}

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record RunSeries(
            String id, String name, String winchCode, Integer groupNo, Integer ropeNo,
            String sensorCode, String sourceRole, String unit, boolean empty, String emptyReason,
            String quality, BigDecimal displayMin, BigDecimal displayMax,
            List<ChartSegment> segments, List<ChartPoint> points) {}

    /** 单轮曲线、关联事件及彼此独立的分页进度。 */
    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record RunDetailResponse(
            String systemCode, RunEntry entry, List<RunSeries> sensors, List<RunSeries> servos,
            BigDecimal heightMin, BigDecimal heightMax, HeightLimits heightLimits,
            Instant asOf, TimeRange dataRange, String resolution, boolean complete, String nextCursor,
            Integer loadedPointCount, Aggregation aggregation, List<EventSummary> exceptionEvents,
            Long eventTotal, boolean eventsComplete, String eventNextCursor, List<Notice> notices,
            List<RunSeries> winchTotals, List<RunSeries> systemTotals, List<RunSeries> speeds,
            @JsonInclude(JsonInclude.Include.NON_NULL) Long detailRetryAfterMs) {}

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record SourceReading(String sourceRole, String sensorCode, BigDecimal value,
                                String unit, String quality, String missingReason) {}

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record WinchReadings(String winchCode, BigDecimal height, BigDecimal speed,
                                String direction, List<SourceReading> sources) {}

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record SamplePointResponse(
            String systemCode, String recordCode, String sampleKey, String sampleFrameId, Instant time,
            List<WinchReadings> winchReadings, String quality, String message) {}

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record AlarmItem(
            String alarmCode, String eventCode, String systemCode, String deviceCode, String deviceName,
            String source, String type, String content, String runCode, String level, boolean levelConfirmed,
            Instant occurredAt, String timeBasis, Instant actualOccurredAt, Instant firstObservedAt,
            Instant updatedAt, Long revision, String eventState, Instant endedAt, String continuity,
            BigDecimal triggerValue, BigDecimal peakValue, Instant peakAt, String unit,
            String peakSource, String peakCoverage, Boolean hasDataGap,
            BigDecimal threshold, String thresholdKind, String configurationVersion,
            String direction, BigDecimal occurredHeight, String message, Integer faultCode, java.util.Map<String,BigDecimal> faultDetails,
            String popupType, String reason, String handlingText, String contactPhone, Boolean autoDismiss, Integer dismissAfterMs,
            String contactName, String displayMode, String reminderPhase, String objectType, String objectCode,
            String objectName, Long ruleVersion, String detailLabel, AlarmDriverDetails driverDetails) {}

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record AlarmDriverDetails(AlarmDriverCode current, AlarmDriverCode firstNonZero, AlarmDriverCode lastNonZero) {}

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record AlarmDriverCode(BigDecimal code, String label) {}

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record LatestAlarmResponse(
            String systemCode, Instant asOf, List<AlarmItem> recent, boolean hasAttention,
            String attentionScope, String nextCursor, boolean complete, boolean demo) {}

    public record AlarmChangeItem(String kind, AlarmItem event) {}

    public record AlarmChangesResponse(List<AlarmChangeItem> changes, String nextCursor, boolean hasMore) {}

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record AlarmHistoryResponse(
            String systemCode, Instant asOf, DateRange historyRange, TimeRange effectiveRange,
            List<AlarmItem> list, long total, int page, int pageSize, boolean demo, String nextEventCode) {}

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record EventFilters(Instant startTime, Instant endTime, String recordKind,
                               String deviceCode, String direction, String recordCode) {}

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record EventHistoryResponse(
            String systemCode, List<EventSummary> list, long total, int page, int pageSize,
            Instant asOf, EventFilters filters) {}

    /** 事件触发或解除时已保存的一批设备读数。 */
    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record EventSnapshot(String stage, String sampleKey, String sampleFrameId, String sequence,
                                Instant time, String direction, List<WinchReadings> winchReadings,
                                String coverage, String message) {}

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record EventDetailResponse(
            String systemCode, EventSummary event, AlarmItem alarm, List<EventSnapshot> snapshots, Instant asOf) {}

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ArchivePoint(
            String axisKey, String label, Instant time, BigDecimal progressPercent,
            BigDecimal tension, BigDecimal speed, Long normalAlarms, Long seriousAlarms, BigDecimal height,
            Long sampleCount, Long contributingRuns) {}

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ArchiveRanges(ArchiveDateRange change, ArchiveDateRange current, ArchiveDateRange reference) {}

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ArchiveDateRange(LocalDate startDate, LocalDate endDate, boolean endExclusive) {}

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record MetricStatistics(BigDecimal sum, Long count, BigDecimal average,
                                   BigDecimal maximum, BigDecimal minimum, String unit) {}

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ArchiveSummary(
            BigDecimal average, BigDecimal maximum, BigDecimal minimum, String unit,
            BigDecimal changeRate, boolean comparable, String comparisonReason,
            MetricStatistics currentStatistics, MetricStatistics referenceStatistics) {}

    /** 数据变化、当前与参考曲线，以及实际使用的范围和统计状态。 */
    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ArchiveResponse(
            String systemCode, String winchCode, String metric, String tensionMetric, String period,
            String comparisonType, String comparisonTitle, String comparisonAxis, Long historySampleCount,
            List<ArchivePoint> changePoints, List<ArchivePoint> comparisonCurrent, List<ArchivePoint> comparisonPrevious,
            ArchiveRanges requestedRanges, ArchiveRanges effectiveRanges, List<String> referenceRecordCodes,
            TimeRange dataRange, Instant asOf, ArchiveSummary summary, String statisticsState,
            boolean complete, String nextCursor, Aggregation aggregation, List<Notice> notices) {}

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ExportSelection(
            Instant startTime, Instant endTime, String recordCode, List<String> recordCodes, List<String> eventCodes,
            String winchCode, String deviceCode, String motionRole, String direction, String runResult, String levels,
            String period, LocalDate startDate, LocalDate endDate, String metric, String tensionMetric,
            String operationMode, String source, String deviceId, String componentId, BigDecimal heightMin,
            BigDecimal heightMax, List<String> sampleIds, @JsonInclude(JsonInclude.Include.NON_NULL) String sourceKey,
            @JsonInclude(JsonInclude.Include.NON_NULL) List<Integer> winchSlots) {}

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ExportFile(String fileCode, String fileName, String mediaType, Long sizeBytes,
                             Long dataRows, String rowKind, boolean downloadable) {}

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ExportTableCount(String tableName, String rowKind, Long rows) {}

    /** 导出进度和发布文件清单，供前端轮询和下载。 */
    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ExportTaskResponse(
            String taskCode, String systemCode, String exportType, String state, String phase,
            ExportSelection filters, String unit, String templateVersion,
            Instant createdAt, Instant startedAt, Instant snapshotAt, Instant finishedAt,
            Long processedRows, Long outputRows, List<ExportFile> files, List<ExportTableCount> tableCounts,
            String errorCode, String errorMessage) {}

    @Builder @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ExportListResponse(List<ExportTaskResponse> list, long total, int page, int pageSize) {}
}
