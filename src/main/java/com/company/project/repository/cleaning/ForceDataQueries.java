package com.company.project.repository.cleaning;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.company.project.domain.exception.PageApiException;
import com.company.project.domain.bo.plc.PlcReadGroup;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static com.company.project.repository.cleaning.SchemaJdbc.*;

/** 从已保存的业务数值读取拉力与总力。 */
@Repository
public class ForceDataQueries {
    public static final String SAVED_TOTAL_BASIS = "SAVED_05M_SYNCHRONOUS";
    private static final String REPRESENTATIVE_HEIGHT = "COALESCE(rep.representative_height_m,p.selected_height_m)";
    private static final String ACTUAL_HEIGHT = "p.context_height_m";
    // 老记录和未归格的停住、手动采样沿用当批归档高度。
    static final String DETAIL_HEIGHT = "COALESCE(p.detail_height_m,p.context_height_m)";
    private static final String FORCE_FROM = """
            FROM component_sample p JOIN data_source d ON d.id=p.source_id AND d.system_id=p.system_id
            JOIN site_system s ON s.id=p.system_id
            JOIN power_device w ON w.id=p.device_id AND w.system_id=p.system_id
            JOIN device_component c ON c.id=p.component_id AND c.device_id=p.device_id
            LEFT JOIN run_record r ON r.id=p.run_id AND r.system_id=p.system_id AND r.deleted=0 AND r.voided_at IS NULL
            LEFT JOIN run_force_representative rep ON rep.source_sample_id=p.id AND rep.run_id=p.run_id
            WHERE d.source_code=:d AND s.deleted=0
              AND (p.run_id IS NULL OR (r.id IS NOT NULL AND r.runtime_pending_owner IS NULL))
              AND p.metric_code IN ('ROPE_FORCE','MOTOR_FORCE') AND p.unit='kg'
            """;
    private static final String FORCE_FIELDS = """
            SELECT p.id,s.system_code,w.id device_id,
              COALESCE(JSON_UNQUOTE(JSON_EXTRACT(p.object_name_snapshot,'$.deviceName')),w.device_name) device_name,
              c.id component_id,
              COALESCE(JSON_UNQUOTE(JSON_EXTRACT(p.object_name_snapshot,'$.componentName')),c.component_name) component_name,
              IF(p.metric_code='ROPE_FORCE','SENSOR','MOTOR') force_source,
              CASE p.operation_mode WHEN 0 THEN 'MANUAL' WHEN 1 THEN 'AUTO' END operation_mode,
              %s height_m,%s display_value,%s speed_mpm,p.sampled_at,r.record_key,r.run_code,p.force_no,p.segment_id
            """;
    private final SchemaJdbc db;
    private final ForceManagementData management;

    public ForceDataQueries(NamedParameterJdbcTemplate jdbc, ObjectMapper mapper) {
        this(jdbc,mapper,true);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ForceDataQueries(NamedParameterJdbcTemplate jdbc,ObjectMapper mapper,
            @org.springframework.beans.factory.annotation.Value("${cleaning.history.collection-day-registry-enabled:true}") boolean registeredDates) {
        db = new SchemaJdbc(jdbc, mapper);
        management = new ForceManagementData(db,java.time.Clock.system(BUSINESS_ZONE),registeredDates);
    }

    public ForceManagementData management() { return management; }

    public record ForceFilter(Instant from, Instant to, String operationMode, String source,
                              Long deviceId, Long componentId, String recordCode, BigDecimal heightMin,
                              BigDecimal heightMax, String deviceRuntimeKey, Integer ropeSlot) { }
    public record Cursor(Instant at, long id) { }
    public record Slice<T>(List<T> entries, long total) { }
    public record DeviceChoice(String id, String name) { }
    public record ForceRow(String id, String systemCode, String deviceId, String deviceName,
                           String componentId, String componentName, String source, String operationMode,
                           BigDecimal heightM, BigDecimal displayValue, BigDecimal speedMPerMinute,
                           Instant sampledAt, String recordCode, String runNo, String forceNo, String segmentId) { }
    public record ForceDiagnosticRow(ForceRow display, BigDecimal actualValue, BigDecimal rawValue,
                                     BigDecimal signedValue, String sourceCode, String pointKey,
                                     String readGroupKey, String timeBasis, String quality, String qualityReason) { }
    public record TotalRow(String id, String systemCode, String recordCode, String runNo, String result,
                           Instant startedAt, BigDecimal minimum, BigDecimal maximum, BigDecimal average,
                           BigDecimal minimumHeightM, BigDecimal maximumHeightM, Instant asOf) { }
    public record HeightRow(String id, BigDecimal heightM, BigDecimal displayValue, Instant sampledAt) { }
    public record BehaviorRow(String id, String systemCode, String deviceName, String behaviorType,
                              String message, Instant sampledAt, String sourceCode,List<String> mainGroups,
                              Integer pointCount,List<String> pointIds,List<BehaviorPreviewPoint> previewPoints,
                              List<String> subjectDeviceKeys,boolean hasSystemSubject,boolean hasUnknownSubject,
                              boolean parameterReadback) {
        public BehaviorRow(String id,String systemCode,String deviceName,String behaviorType,String message,Instant sampledAt) {
            this(id,systemCode,deviceName,behaviorType,message,sampledAt,null,List.of(),null,List.of(),
                    List.of(),List.of(),false,false,false);
        }
    }
    public record BehaviorPreviewPoint(String pointId,String group,Long mappingVersion,String field,String symbol,
                                       Integer address,String deviceKey,String componentKey,boolean systemSubject,
                                       String encoding,String quality,String logMode,PointValue before,PointValue after) {}
    public record BehaviorDetail(BehaviorRow summary,String group,Long policyVersion,Long mappingVersion,
                                 Instant groupObservedAt,boolean mainGroup,List<BehaviorPoint> points) { }
    public record BehaviorPoint(String pointId,String field,String deviceKey,String componentKey,String symbol,
                                Integer address,Integer functionCode,String dataType,BigDecimal rawValue,
                                String rawUnit,String encoding,String byteOrder,BigDecimal scale,BigDecimal offset,
                                BigDecimal value,String unit,BigDecimal heightMeters,
                                String quality,String interpretation,String timeBasis,Instant observedAt,
                                boolean recorded,boolean changed,PointValue before,PointValue after,
                                BigDecimal delta,Long elapsedMs,String logMode,boolean systemSubject) { }
    public record PointValue(String rawValue,BigDecimal value,String unit,Instant observedAt,String timeBasis) { }
    private record BehaviorRecord(BehaviorRow summary,JsonNode raw,JsonNode converted,JsonNode before,JsonNode after,
                                  JsonNode pointMetadata) { }


    public Slice<ForceRow> forces(String sourceCode, ForceFilter filter, List<Long> selectedIds,
                                  Cursor after, int offset, int limit) {
        return forces(sourceCode,filter,selectedIds,after,offset,limit,false);
    }

    public List<ForceRow> forceSeries(String sourceCode, ForceFilter filter, Cursor after, int limit) {
        return forces(sourceCode,filter,List.of(),after,0,limit,true).entries();
    }

    private Slice<ForceRow> forces(String sourceCode, ForceFilter filter, List<Long> selectedIds,
                                   Cursor after, int offset, int limit, boolean curve) {
        var p = args("d", sourceCode, "offset", offset, "limit", limit);
        boolean representative = representatives(filter,curve);
        String height = representative ? REPRESENTATIVE_HEIGHT : DETAIL_HEIGHT;
        var sql = forceConditions(filter, representative, height, p);
        if (selectedIds != null && !selectedIds.isEmpty()) {
            sql.append(" AND p.id IN (:selectedIds)");
            p.addValue("selectedIds", selectedIds);
        }
        long total = after == null && !curve ? db.id("SELECT COUNT(*) " + sql, p) : 0;
        if (after != null) {
            sql.append(" AND (p.sampled_at<:cursorAt OR (p.sampled_at=:cursorAt AND p.id<:cursorId))");
            p.addValue("cursorAt", time(after.at())).addValue("cursorId", after.id());
        }
        return new Slice<>(db.jdbc.query(forceFields(representative,height) + sql + " ORDER BY p.sampled_at DESC,p.id DESC LIMIT :limit OFFSET :offset",
                p, (r, n) -> force(r)), total);
    }

    private static StringBuilder forceConditions(ForceFilter filter, boolean representative, String height,
                                                 org.springframework.jdbc.core.namedparam.MapSqlParameterSource p) {
        var sql = new StringBuilder(FORCE_FROM);
        if (filter.recordCode() == null || filter.from() != null || filter.to() != null)
            sql.append(" AND p.sample_origin='MEASURED'");

        if (representative) sql.append(" AND ").append(RunDataStore.representativeSource());
        if (filter.from() != null) { sql.append(" AND p.sampled_at>=:from"); p.addValue("from", time(filter.from())); }
        if (filter.to() != null) { sql.append(" AND p.sampled_at<:to"); p.addValue("to", time(filter.to())); }
        if (filter.operationMode() != null) {
            sql.append(" AND p.operation_mode=:mode");
            p.addValue("mode", switch (filter.operationMode()) {
                case "AUTO" -> 1;
                case "MANUAL" -> 0;
                default -> throw new IllegalArgumentException("运行模式无效");
            });
        }
        if (filter.source() != null) {
            sql.append(" AND p.metric_code=:metric");
            p.addValue("metric", switch (filter.source()) {
                case "SENSOR" -> "ROPE_FORCE";
                case "MOTOR" -> "MOTOR_FORCE";
                default -> throw new IllegalArgumentException("拉力来源无效");
            });
        }
        if (filter.deviceId() != null) { sql.append(" AND w.id=:device"); p.addValue("device", filter.deviceId()); }
        if (filter.componentId() != null) { sql.append(" AND c.id=:component"); p.addValue("component", filter.componentId()); }
        if (filter.deviceRuntimeKey() != null) { sql.append(" AND w.runtime_key=:deviceKey"); p.addValue("deviceKey", filter.deviceRuntimeKey()); }
        if (filter.ropeSlot() != null) {
            sql.append(" AND p.metric_code='ROPE_FORCE' AND c.slot_no=:ropeSlot");
            p.addValue("ropeSlot", filter.ropeSlot());
        }
        if (filter.recordCode() != null) {
            sql.append("""
                     AND (r.record_key=:record OR r.run_code=:record)
                    """);
            p.addValue("record", filter.recordCode());
        }
        if (filter.heightMin() != null) { sql.append(" AND ").append(height).append(">=:heightMin"); p.addValue("heightMin", filter.heightMin()); }
        if (filter.heightMax() != null) { sql.append(" AND ").append(height).append("<=:heightMax"); p.addValue("heightMax", filter.heightMax()); }
        return sql;
    }

    private static boolean representatives(ForceFilter filter,boolean curve) {
        return filter.recordCode()!=null || curve && "AUTO".equals(filter.operationMode());
    }

    private static String forceFields(boolean representatives, String height) {
        return FORCE_FIELDS.formatted(height,
                representatives?"COALESCE(rep.display_kg,p.display_value)":"p.display_value",
                representatives?"IF(rep.source_sample_id IS NULL,p.speed_mpm,rep.speed_mpm)":"p.speed_mpm");
    }

    public Slice<ForceDiagnosticRow> forceDiagnostics(String sourceCode, ForceFilter filter, int offset, int limit) {
        var p = args("d", sourceCode, "offset", offset, "limit", limit);
        boolean representative = representatives(filter,false);
        String height = representative ? REPRESENTATIVE_HEIGHT : ACTUAL_HEIGHT;
        var conditions = forceConditions(filter, representative, height, p);
        long total = db.id("SELECT COUNT(*) " + conditions, p);
        String fields = forceFields(representative,height).stripTrailing() + """
                ,p.actual_value,p.raw_value,p.signed_value,d.source_code,p.point_key,p.read_group_key,
                  p.time_basis,p.quality,p.quality_reason
                """;
        var rows = db.jdbc.query(fields + conditions + " ORDER BY p.sampled_at DESC,p.id DESC LIMIT :limit OFFSET :offset",
                p, (r, n) -> new ForceDiagnosticRow(force(r), r.getBigDecimal("actual_value"),
                        r.getBigDecimal("raw_value"), r.getBigDecimal("signed_value"), r.getString("source_code"),
                        r.getString("point_key"), r.getString("read_group_key"), r.getString("time_basis"),
                        r.getString("quality"), r.getString("quality_reason")));
        return new Slice<>(rows, total);
    }

    public Optional<ForceRow> force(String sourceCode, long id) {
        return db.jdbc.query(forceFields(false,DETAIL_HEIGHT) + FORCE_FROM + " AND p.id=:id",
                args("d", sourceCode, "id", id), (r, n) -> force(r)).stream().findFirst();
    }

    private static ForceRow force(ResultSet r) throws SQLException {
        return new ForceRow(r.getString("id"), r.getString("system_code"), r.getString("device_id"), r.getString("device_name"),
                r.getString("component_id"), r.getString("component_name"), r.getString("force_source"), r.getString("operation_mode"),
                r.getBigDecimal("height_m"), r.getBigDecimal("display_value"), r.getBigDecimal("speed_mpm"),
                readTime(r, "sampled_at"), r.getString("record_key"), r.getString("run_code"), r.getString("force_no"),
                r.getString("segment_id"));
    }

    public List<DeviceChoice> devices(String sourceCode) {
        return db.jdbc.query("""
                SELECT w.id,w.device_name FROM power_device w JOIN site_system s ON s.id=w.system_id
                JOIN data_source d ON d.system_id=s.id
                WHERE d.source_code=:d AND d.deleted=0 AND s.deleted=0 ORDER BY w.slot_no,w.id
                """, args("d", sourceCode), (r, n) -> new DeviceChoice(r.getString(1), r.getString(2)));
    }

    public Slice<TotalRow> totals(String sourceCode, Instant from, Instant to, List<String> recordCodes,
                                  String runResult, Cursor after, int offset, int limit) {
        // 概况按轮读取。缺少实测摘要的核定历史轮次也能参与分页，不冒用半米极值发生高度。
        var p = args("d", sourceCode, "offset", offset, "limit", limit);
        var sql = new StringBuilder("""
                FROM run_record r
                JOIN data_source d ON d.id=r.source_id AND d.system_id=r.system_id
                JOIN site_system s ON s.id=r.system_id
                LEFT JOIN run_metric_summary m ON r.id=m.run_id AND r.system_id=m.scope_id
                  AND m.scope='SYSTEM' AND m.metric_code='ROPE_TOTAL' AND m.aggregation_key='RUN_PARTICIPANTS'
                  AND m.value_basis=IF(r.force_display_policy='ACTUAL','ACTUAL','DISPLAY') AND m.valid_count>0
                WHERE d.source_code=:d AND d.deleted=0 AND s.deleted=0 AND r.deleted=0 AND r.voided_at IS NULL AND r.runtime_pending_owner IS NULL
                  AND (m.id IS NOT NULL OR (r.run_evidence->>'$.confirmedRunForces.policy'=r.force_display_policy
                    AND r.run_evidence->'$.confirmedRunForces.fields."SYSTEM/ROPE_TOTAL"' IS NOT NULL))
                """);
        if (from != null) { sql.append(" AND r.started_at>=:from"); p.addValue("from", time(from)); }
        if (to != null) { sql.append(" AND r.started_at<:to"); p.addValue("to", time(to)); }
        if (recordCodes != null && !recordCodes.isEmpty()) {
            sql.append(" AND (r.record_key IN (:codes) OR r.run_code IN (:codes))"); p.addValue("codes", recordCodes);
        }
        if ("COMPLETED".equals(runResult)) sql.append(" AND r.result IN ('NORMAL_COMPLETED','ABNORMAL_COMPLETED')");
        else if (runResult != null) {
            sql.append(" AND r.result=:result");
            p.addValue("result", List.of("INCOMPLETE", "FAULT_TERMINATED").contains(runResult) ? "ABNORMAL_ENDED" : runResult);
        }
        long total = after == null ? db.id("SELECT COUNT(*) " + sql, p) : 0;
        if (after != null) {
            sql.append(" AND (r.started_at<:cursorAt OR (r.started_at=:cursorAt AND r.id<:cursorId))");
            p.addValue("cursorAt", time(after.at())).addValue("cursorId", after.id());
        }
        return new Slice<>(db.jdbc.query("""
                SELECT r.id,s.system_code,r.record_key,r.run_code,r.result,r.started_at,
                       IF(r.run_evidence->>'$.confirmedRunForces.policy'=r.force_display_policy,
                          r.run_evidence->'$.confirmedRunForces.fields."SYSTEM/ROPE_TOTAL"',NULL) confirmed,
                       m.min_value,m.max_value,m.sum_value/NULLIF(m.valid_count,0) average_value,
                       JSON_UNQUOTE(JSON_EXTRACT(m.min_evidence,'$.height')) min_height,
                       JSON_UNQUOTE(JSON_EXTRACT(m.max_evidence,'$.height')) max_height,COALESCE(m.updated_at,r.updated_at) updated_at
                """ + sql + " ORDER BY r.started_at DESC,r.id DESC LIMIT :limit OFFSET :offset", p,
                (r, n) -> {
                    var confirmed=r.getString("confirmed")==null ? null :
                            db.read(r.getString("confirmed"),com.company.project.domain.bo.telemetry.RunHistoryBo.ForceSummary.class);
                    boolean min=confirmed!=null && confirmed.minimum()!=null;
                    boolean max=confirmed!=null && confirmed.maximum()!=null;
                    return new TotalRow(r.getString("id"), r.getString("system_code"), r.getString("record_key"),
                            r.getString("run_code"),r.getString("result"),readTime(r,"started_at"),
                            min ? confirmed.minimum() : r.getBigDecimal("min_value"),
                            max ? confirmed.maximum() : r.getBigDecimal("max_value"),
                            confirmed!=null && confirmed.average()!=null ? confirmed.average() : r.getBigDecimal("average_value"),
                            min ? null : decimalOrNull(r.getString("min_height")),
                            max ? null : decimalOrNull(r.getString("max_height")),readTime(r,"updated_at"));
                }), total);
    }

    public List<HeightRow> totalHeights(String sourceCode, String recordCode, BigDecimal heightMin,
                                       BigDecimal heightMax, Long after, int limit) {
        var p = args("d", sourceCode, "k", recordCode, "basis", SAVED_TOTAL_BASIS, "limit", limit);
        var sql = new StringBuilder("""
                SELECT h.id,h.height_m,h.sum_value/NULLIF(h.valid_count,0) average_value,h.data_through
                FROM run_height_summary h JOIN run_record r ON r.id=h.run_id AND r.system_id=h.system_id
                JOIN data_source d ON d.id=r.source_id AND d.system_id=r.system_id
                JOIN site_system s ON s.id=r.system_id
                WHERE d.source_code=:d AND d.deleted=0 AND s.deleted=0 AND r.deleted=0 AND r.voided_at IS NULL AND r.runtime_pending_owner IS NULL
                  AND (r.record_key=:k OR r.run_code=:k) AND h.scope='SYSTEM' AND h.scope_id=h.system_id
                  AND h.metric_code='ROPE_TOTAL' AND h.aggregation_key=IF(JSON_UNQUOTE(JSON_EXTRACT(r.participant_snapshot,'$.sharedHeightRule'))='COMMON_UP_V1','COMMON_UP_V1',:basis) AND h.valid_count>0
                  AND h.value_basis=CASE WHEN r.force_display_policy='ACTUAL' THEN 'ACTUAL' ELSE 'DISPLAY' END
                """);
        if (heightMin != null) { sql.append(" AND h.height_m>=:min"); p.addValue("min", heightMin); }
        if (heightMax != null) { sql.append(" AND h.height_m<=:max"); p.addValue("max", heightMax); }
        if (after != null) { sql.append(" AND h.id>:after"); p.addValue("after", after); }
        return db.jdbc.query(sql + " ORDER BY h.id LIMIT :limit", p, (r, n) -> new HeightRow(r.getString("id"),
                r.getBigDecimal("height_m"), r.getBigDecimal("average_value"), readTime(r, "data_through")));
    }

    /** 保留旧查询签名，调用方可以区分已停用与查询成功但没有记录。 */
    public static PageApiException behaviorHistoryRetired() {
        return new PageApiException(410, "BEHAVIOR_HISTORY_RETIRED", "现场行为历史查询已停用，请查看现场日志文件");
    }

    public Slice<BehaviorRow> behaviors(String sourceCode,Instant from,Instant to,Long device,String behavior,
                                       int offset,int limit) {
        throw behaviorHistoryRetired();
    }

    public Slice<BehaviorRow> behaviors(String sourceCode,Instant from,Instant to,Long device,String behavior,
                                       PlcReadGroup group,String pointId,int offset,int limit) {
        throw behaviorHistoryRetired();
    }

    public Optional<BehaviorDetail> behaviorDetail(String source,long id,PlcReadGroup key) {
        throw behaviorHistoryRetired();
    }

    private static Instant readTime(ResultSet r, String column) throws SQLException {
        return SchemaJdbc.instant(r.getObject(column, LocalDateTime.class));
    }

    private static BigDecimal decimalOrNull(String value) {
        return value == null || "null".equals(value) ? null : new BigDecimal(value);
    }
}
