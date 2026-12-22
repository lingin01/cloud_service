package com.company.project.domain.bo;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Builder;
import java.time.*;
import java.math.BigDecimal;
import java.util.*;

/** 导出任务的持久化快照，记录筛选、处理阶段、行数及发布文件。 */
@Builder(toBuilder=true)
public record ExportTaskBo(String taskCode,String requestId,String systemCode,String systemId,String deviceId,
                           Long creatorUserId,String operatorId,String exportType,String unit,Selection filters,
                           String state,String phase,Instant createdAt,Instant startedAt,Instant snapshotAt,
                           Instant finishedAt,long processedRows,long outputRows,List<File> files,
                           List<TableCount> tableCounts,String storeId,String errorCode,String errorMessage,String templateVersion,
                           String exportContent) {
    public ExportTaskBo {
        files=files==null?List.of():List.copyOf(files);tableCounts=tableCounts==null?List.of():List.copyOf(tableCounts);
    }

    public static boolean isForceManagementType(String type) {
        return "FORCE_READINGS".equals(type) || "DEVICE_FORCE_TOTALS".equals(type);
    }
    /** 优先使用创建任务时记录的列版本，旧任务按类型回退。 */
    public String columnVersion(){return templateVersion!=null?templateVersion:"RUN_ARCHIVE".equals(exportType)?"RUN_HEIGHT_CSV_V2":"M106_EXPORT_V1";}
    public static boolean isRunWorkbook(String type) {
        return "RUN_SIMPLE".equals(type) || "RUN_FULL".equals(type);
    }
    public static boolean isSingleRunExport(String type) {
        return "RUN_DETAIL".equals(type) || isRunWorkbook(type);
    }

    public static String currentTemplateVersion(String type) {
        return switch (type) {
            case "RUN_SAMPLES" -> "SAMPLE_DIAGNOSTICS_V1";
            case "EXCEPTIONS" -> "BUSINESS_DISPLAY_V1";
            case "RUN_LIST" -> "RUN_LIST_TIMING_V6";
            case "RUN_MERGED" -> "RUN_MERGED_HALF_METRE_V1";
            case "FORCE_READINGS", "DEVICE_FORCE_TOTALS" -> "FORCE_MANAGEMENT_V1";
            case "RUN_SIMPLE", "RUN_FULL" -> type + "_V4";
            case "RUN_DETAIL" -> "RUN_DETAIL_V5";
            default -> "BUSINESS_DISPLAY_V2";
        };
    }

    public boolean hasCurrentFileTemplate() {
        return "RUN_SAMPLES".equals(exportType) || currentTemplateVersion(exportType).equals(columnVersion());
    }

    /** 同时保存页面筛选和解析后的设备范围，供后台复现原查询。 */
    public record Selection(Instant startTime,Instant endTime,String recordCode,List<String> recordCodes,List<String> eventCodes,
                            String winchCode,String deviceCode,String scopeId,Integer winchSlot,String motionRole,String direction,
                            String runResult,String levels,String period,LocalDate startDate,LocalDate endDate,String metric,String tensionMetric,
                            String operationMode,String source,Long deviceId,Long componentId,BigDecimal heightMin,BigDecimal heightMax,
                            List<Long> sampleIds, @JsonInclude(JsonInclude.Include.NON_NULL) String sourceKey,
                            @JsonInclude(JsonInclude.Include.NON_NULL) List<Integer> winchSlots) {
        public Selection(Instant startTime,Instant endTime,String recordCode,List<String> recordCodes,List<String> eventCodes,
                         String winchCode,String deviceCode,String scopeId,Integer winchSlot,String motionRole,String direction,
                         String runResult,String levels,String period,LocalDate startDate,LocalDate endDate,String metric,String tensionMetric) {
            this(startTime,endTime,recordCode,recordCodes,eventCodes,winchCode,deviceCode,scopeId,winchSlot,motionRole,direction,
                    runResult,levels,period,startDate,endDate,metric,tensionMetric,null,null,null,null,null,null,null,null,null);
        }
        public Selection {recordCodes=recordCodes==null?List.of():recordCodes.stream().distinct().toList();eventCodes=eventCodes==null?List.of():List.copyOf(eventCodes);
            sampleIds = sampleIds == null ? List.of() : sampleIds.stream().distinct().sorted().toList();
            if (winchSlots != null) {
                if (winchSlots.isEmpty() || winchSlots.stream().anyMatch(i -> i == null || i < 1 || i > 4)
                        || new HashSet<>(winchSlots).size() != winchSlots.size())
                    throw new IllegalArgumentException("请选择有效且不重复的动力设备");
                winchSlots = winchSlots.stream().sorted().toList();
            }
        }
    }
    /** 已发布文件的下载身份、相对路径、大小和实际数据行数。 */
    public record File(String fileCode,String fileName,String relativePath,String mediaType,long sizeBytes,long dataRows,String rowKind) { }
    public record TableCount(String tableName,String rowKind,long rows) { }
}
