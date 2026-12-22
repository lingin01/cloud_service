package com.company.project.repository.cleaning;

import com.company.project.domain.bo.ForceReadingPrecision;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Height;
import com.company.project.domain.bo.telemetry.RunHistoryBo.DetailMotion;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Run;
import com.company.project.domain.exception.PageApiException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import static com.company.project.repository.cleaning.SchemaJdbc.*;

/** 两个吨值列表和对应文件共用已归档的高度和力值。 */
public final class ForceManagementData {
    private static final LocalDate FIRST_ALLOWED_DATE = LocalDate.of(2026, 11, 1);
    private static final Instant FIRST_ALLOWED_INSTANT = FIRST_ALLOWED_DATE.atStartOfDay(BUSINESS_ZONE).toInstant();
    private static final String SLOT_KEY = "IF(p.metric_code='MOTOR_FORCE','SERVO',CONCAT('ROPE_',c.slot_no))";
    private static final String COMPONENT_NAME = "COALESCE(JSON_UNQUOTE(JSON_EXTRACT(p.object_name_snapshot,'$.componentName')),c.component_name)";
    private static final String SYSTEM_FILTER = " AND p.system_id=(SELECT system_id FROM data_source WHERE source_code=:scope AND deleted=0)";
    private static final String VISIBLE_RUN = "(p.run_id IS NULL OR (r.id IS NOT NULL AND r.deleted=0 AND r.voided_at IS NULL AND r.runtime_pending_owner IS NULL))";
    private static final String DETAIL_FILTER = " WHERE p.metric_code IN ('ROPE_FORCE','MOTOR_FORCE') AND p.unit='kg' ";
    private static final String FRAME_ORDER = "p.sampled_at DESC,p.source_id DESC,p.source_session DESC,p.sample_seq DESC,";
    private static final String DETAIL_JOINS = """
                JOIN data_source d ON d.id=p.source_id AND d.system_id=p.system_id AND d.deleted=0
                JOIN power_device w ON w.id=p.device_id AND w.system_id=p.system_id
                JOIN device_component c ON c.id=p.component_id AND c.device_id=p.device_id
                LEFT JOIN run_record r ON r.id=p.run_id AND r.system_id=p.system_id
                """;
    private static final String DETAIL_FROM = " FROM component_sample p\n" + DETAIL_JOINS;
    private static final String TOTAL_FROM = """
                FROM device_force_total p
                JOIN data_source d ON d.id=p.source_id AND d.system_id=p.system_id AND d.deleted=0
                JOIN power_device w ON w.id=p.device_id AND w.system_id=p.system_id
                LEFT JOIN run_record r ON r.id=p.run_id AND r.system_id=p.system_id
                """;
    private final SchemaJdbc db;
    private final RunDataStore runs;
    private final Clock clock;
    private final boolean registeredDates;

    ForceManagementData(SchemaJdbc db) {
        this(db, Clock.system(BUSINESS_ZONE));
    }

    ForceManagementData(SchemaJdbc db, Clock clock) {
        this(db,clock,true);
    }

    ForceManagementData(SchemaJdbc db,Clock clock,boolean registeredDates) {
        this.db = db;
        this.runs = new RunDataStore(db);
        this.clock = clock.withZone(BUSINESS_ZONE);
        this.registeredDates=registeredDates;
    }

    public record Filter(Instant from, Instant to, Long deviceId, String sourceKey, String runKey) { }

    public static void requireManagementWindow(Instant fromInclusive,Instant toExclusive) {
        if (fromInclusive == null || toExclusive == null)
            throw new PageApiException(400, "INVALID_RANGE", "请提供完整的采集起止时间");
        if (!fromInclusive.isBefore(toExclusive))
            throw new PageApiException(400, "INVALID_RANGE", "结束时间应晚于开始时间");
        LocalDate first=fromInclusive.atZone(BUSINESS_ZONE).toLocalDate();
        LocalDate last=toExclusive.minusNanos(1).atZone(BUSINESS_ZONE).toLocalDate();
        if(java.time.temporal.ChronoUnit.DAYS.between(first,last)>=5)
            throw new PageApiException(400,"INVALID_RANGE","拉力查询和导出每次最多选择连续 5 个自然日，请分段处理");
    }

    public Filter validateRange(String scope, Instant fromInclusive, Instant toExclusive, Long deviceId, String sourceKey,
                                boolean totals) {
        requireManagementWindow(fromInclusive,toExclusive);
        Instant tomorrow = LocalDate.now(clock).plusDays(1).atStartOfDay(BUSINESS_ZONE).toInstant();
        if (fromInclusive.isBefore(FIRST_ALLOWED_INSTANT) || toExclusive.isAfter(tomorrow))
            throw new PageApiException(400, "INVALID_RANGE", "请选择 2026-11-01 至北京时间今天的范围");
        LocalDate first = fromInclusive.atZone(BUSINESS_ZONE).toLocalDate();
        LocalDate last = toExclusive.minusNanos(1).atZone(BUSINESS_ZONE).toLocalDate();
        if (!hasCollectionDate(scope, first, totals) || !first.equals(last) && !hasCollectionDate(scope, last, totals))
            throw new PageApiException(400, "COLLECTION_DATE_UNAVAILABLE", "所选日期已无该列表的采集数据，请刷新日期后重新查询");
        return new Filter(fromInclusive, toExclusive, deviceId, sourceKey, null);
    }

    /** 系统与列表各自的采集日，不按运行日期或当前设备／来源筛选限制日历。 */
    public List<LocalDate> collectionDates(String scope, boolean totals) {
        if (!registeredDates) return collectionDatesFromSamples(scope,totals);
        return db.jdbc.query("""
                SELECT collection_day FROM force_collection_day
                WHERE system_id=(SELECT system_id FROM data_source WHERE source_code=:scope AND deleted=0)
                  AND list_kind=:kind AND collection_day>=:first AND collection_day<=:today
                ORDER BY collection_day
                """,args("scope",scope,"kind",ForceCollectionDayStore.kind(totals),
                "first",FIRST_ALLOWED_DATE,"today",LocalDate.now(clock)),
                (r,n) -> r.getObject(1,LocalDate.class));
    }

    /** 首次回填、维护和对账使用；正常日期请求只读登记表。 */
    List<LocalDate> collectionDatesFromSamples(String scope, boolean totals) {
        Instant tomorrow = LocalDate.now(clock).plusDays(1).atStartOfDay(BUSINESS_ZONE).toInstant();
        return db.jdbc.query("SELECT DISTINCT CAST(p.sampled_at + INTERVAL '8' HOUR AS DATE) AS collection_day "
                        + collectionRows(totals) + " AND p.sampled_at>=:from AND p.sampled_at<:to ORDER BY collection_day",
                args("scope",scope,"from",time(FIRST_ALLOWED_INSTANT),"to",time(tomorrow)),
                (r,n) -> r.getObject("collection_day", LocalDate.class));
    }

    private boolean hasCollectionDate(String scope, LocalDate day, boolean totals) {
        return db.id("SELECT EXISTS(SELECT 1 " + collectionRows(totals)
                        + " AND p.sampled_at>=:from AND p.sampled_at<:to LIMIT 1)",
                args("scope",scope,"from",time(day.atStartOfDay(BUSINESS_ZONE).toInstant()),
                        "to",time(day.plusDays(1).atStartOfDay(BUSINESS_ZONE).toInstant()))) == 1;
    }

    private static String visibleRows(boolean totals, boolean joinRepresentatives) {
        return visibleRows(totals,joinRepresentatives,false);
    }

    private static String visibleRows(boolean totals, boolean joinRepresentatives, boolean systemId) {
        return (totals ? TOTAL_FROM : DETAIL_FROM
                + (joinRepresentatives ? " LEFT JOIN run_force_representative rep ON rep.source_sample_id=p.id AND rep.run_id=p.run_id " : ""))
                + (totals ? " WHERE p.quality IN ('GOOD','PARTIAL') " : DETAIL_FILTER)
                + (systemId ? " AND p.system_id=:system" : SYSTEM_FILTER) + " AND " + VISIBLE_RUN;
    }

    private static String collectionRows(boolean totals) {
        return visibleRows(totals, false) + (totals ? "" : " AND p.sample_origin='MEASURED'");
    }

    static String collectionRowsForSystem(boolean totals) {
        return visibleRows(totals,false,true) + (totals ? "" : " AND p.sample_origin='MEASURED'");
    }
    public record Cursor(LocalDateTime time, long sourceId, String session, long sequence,
                         int deviceSlot, long deviceId, int sourceSlot, long rowId) { }
    public record Row(Cursor cursor, String deviceName, String sourceName, BigDecimal heightM, BigDecimal actualHeightM,
                      BigDecimal forceT, BigDecimal speedMPerMinute, OffsetDateTime sampledAt, boolean reference, String quality, String provenance,
                      BigDecimal effectiveHeightM, BigDecimal encoderCount, BigDecimal originalHeightM) {
        public Row(Cursor cursor,String device,String source,BigDecimal height,BigDecimal actual,
                   BigDecimal force,BigDecimal speed,OffsetDateTime time,boolean reference,String quality,String provenance) {
            this(cursor,device,source,height,actual,force,speed,time,reference,quality,provenance,actual,null,null);
        }
        public Row(Cursor cursor,String device,String source,BigDecimal height,BigDecimal actual,
                   BigDecimal force,BigDecimal speed,OffsetDateTime time,boolean reference,String quality) {
            this(cursor,device,source,height,actual,force,speed,time,reference,quality,null);
        }
    }
    public record Entry(String rowKey, String deviceName, String sourceName, BigDecimal heightM, BigDecimal forceT,
                        BigDecimal speedMPerMinute, OffsetDateTime sampledAt, String quality) {
        public Entry(String rowKey,String deviceName,String sourceName,BigDecimal heightM,BigDecimal forceT,
                     BigDecimal speedMPerMinute,OffsetDateTime sampledAt) {
            this(rowKey,deviceName,sourceName,heightM,forceT,speedMPerMinute,sampledAt,null);
        }
    }
    public record SourceChoice(String deviceId, String sourceKey, String sourceName) { }
    public record Options(List<ForceDataQueries.DeviceChoice> entries, List<SourceChoice> sources,
                          List<SourceChoice> totalSources) { }
    public record SystemTotal(long id, String basis, BigDecimal heightM, BigDecimal forceT, Instant sampledAt) { }

    public Optional<Run> run(String scope, String code) {
        return runs.query("""
                AND r.system_id=(SELECT system_id FROM data_source WHERE source_code=:scope AND deleted=0)
                AND d.deleted=0 AND (r.record_key=:code OR r.run_code=:code)
                """, args("scope",scope,"code",com.company.project.domain.bo.telemetry.RunHistoryBo.storedRunKey(code)), "ORDER BY (r.record_key=:code) DESC LIMIT 1").stream().findFirst();
    }

    public record ArchivedSpeeds(BigDecimal up, BigDecimal down, boolean independent) {}

    public String mergedExportVersion(String scope, Instant from, Instant to) {
        return RunDataStore.mergedExportVersion(db,scope,from,to);
    }

    /** 只查本轮归档及当时绑定的点表。独立下行点缺测时不能把上行设置当成下行回读。 */
    public Optional<ArchivedSpeeds> archivedSpeeds(String scope, String recordKey) {
        return db.jdbc.query("""
                SELECT COALESCE(JSON_VALUE(r.participant_snapshot,'$.settingsApplied.groupSpeedMetersPerMinute'
                           RETURNING DECIMAL(18,6)),r.set_speed_mpm) up_speed,
                       JSON_VALUE(r.participant_snapshot,'$.settingsApplied.downSpeedMetersPerMinute'
                           RETURNING DECIMAL(18,6)) down_speed,
                       JSON_SEARCH(JSON_EXTRACT(v.config_json,CONCAT('$.plcSources."',r.source_id,'"')),
                           'one','settingsDownSpeed') IS NOT NULL independent_speed
                FROM run_record r
                LEFT JOIN system_config_version v ON v.id=r.config_version_id AND v.system_id=r.system_id
                WHERE r.system_id=(SELECT system_id FROM data_source WHERE source_code=:scope AND deleted=0)
                  AND r.record_key=:run AND r.deleted=0 AND r.voided_at IS NULL AND r.runtime_pending_owner IS NULL
                """, args("scope",scope,"run",recordKey), (rs,i) -> new ArchivedSpeeds(
                        rs.getBigDecimal("up_speed"),rs.getBigDecimal("down_speed"),
                        rs.getBoolean("independent_speed"))).stream().findFirst();
    }

    public List<SystemTotal> systemTotals(String scope, String recordKey, long after, int limit) {
        return db.jdbc.query("""
                SELECT h.id,h.aggregation_key,h.height_m,h.sum_value/NULLIF(h.valid_count,0) display_kg,
                       h.valid_count,h.height_snapshot
                FROM run_height_summary h JOIN run_record r ON r.id=h.run_id AND r.system_id=h.system_id
                WHERE r.system_id=(SELECT system_id FROM data_source WHERE source_code=:scope AND deleted=0)
                  AND r.record_key=:run AND r.deleted=0 AND r.voided_at IS NULL AND r.runtime_pending_owner IS NULL
                  AND h.scope='SYSTEM' AND h.scope_id=h.system_id AND h.metric_code='ROPE_TOTAL' AND h.valid_count>0
                  AND h.value_basis=CASE WHEN r.force_display_policy='ACTUAL' THEN 'ACTUAL' ELSE 'DISPLAY' END
                  AND IF(JSON_UNQUOTE(JSON_EXTRACT(r.participant_snapshot,'$.sharedHeightRule'))='COMMON_UP_V1', h.aggregation_key='COMMON_UP_V1',h.aggregation_key IN ('SAVED_05M_SYNCHRONOUS','RUN_PARTICIPANTS')) AND h.id>:after
                ORDER BY h.id LIMIT :limit
                """,args("scope",scope,"run",recordKey,"after",after,"limit",limit),(r,n) -> {
            String snapshot = r.getString("height_snapshot");
            Instant sampledAt = null;
            if (r.getLong("valid_count") == 1 && snapshot != null) {
                Height height = db.read(snapshot, Height.class);
                if (height.value() != null) sampledAt = height.value().lastAt();
            }
            return new SystemTotal(r.getLong("id"),r.getString("aggregation_key"),
                    ForceReadingPrecision.height(r.getBigDecimal("height_m")),
                    ForceReadingPrecision.tonnes(r.getBigDecimal("display_kg")),sampledAt);
        });
    }

    public Options options(String sourceCode) {
        var params = args("scope",sourceCode);
        String devices = """
                FROM power_device w
                WHERE w.system_id=(SELECT system_id FROM data_source WHERE source_code=:scope AND deleted=0) AND w.deleted=0
                """;
        var entries = db.jdbc.query("SELECT w.id,w.device_name " + devices + " ORDER BY w.slot_no,w.id", params,
                (r,n) -> new ForceDataQueries.DeviceChoice(r.getString(1),r.getString(2)));
        var details = db.jdbc.query("""
                SELECT w.id,IF(c.component_type='DRIVE_MOTOR','SERVO',CONCAT('ROPE_',c.slot_no)),c.component_name
                FROM power_device w JOIN device_component c ON c.device_id=w.id AND c.deleted=0 AND c.enabled=1
                WHERE w.system_id=(SELECT system_id FROM data_source WHERE source_code=:scope AND deleted=0) AND w.deleted=0
                  AND c.component_type IN ('TENSION_SENSOR','DRIVE_MOTOR')
                ORDER BY w.slot_no,w.id,c.component_type='DRIVE_MOTOR',c.slot_no,c.id
                """,params,(r,n) -> new SourceChoice(r.getString(1),r.getString(2),r.getString(3)));
        var totals = entries.stream().flatMap(device -> details.stream().filter(source -> source.deviceId().equals(device.id()))
                        .map(source -> "SERVO".equals(source.sourceKey()) ? "SERVO_TOTAL" : "SENSOR_TOTAL").distinct()
                        .map(key -> new SourceChoice(device.id(),key,totalLabel(key)))).toList();
        return new Options(entries, details, totals);
    }

    public String exportLabel(String scope, Filter filter, boolean totals) {
        var options = options(scope);
        String id = Objects.toString(filter.deviceId(), null);
        String name = id == null ? "全部动力设备" : options.entries().stream()
                .filter(device -> id.equals(device.id())).map(ForceDataQueries.DeviceChoice::name).findFirst()
                .orElseThrow(() -> new PageApiException(400,"INVALID_FORCE_DEVICE","该系统中没有所选动力设备"));
        if (filter.sourceKey() != null) {
            var choices = totals ? options.totalSources() : options.sources();
            var matches = choices.stream().filter(source -> filter.sourceKey().equals(source.sourceKey())
                    && (id == null || id.equals(source.deviceId()))).toList();
            if (matches.isEmpty())
                throw new PageApiException(400,"INVALID_FORCE_SOURCE","拉力来源与所选系统或动力设备不匹配");
            return name + (totals ? matches.get(0).sourceName() : id == null ? sourceLabel(filter.sourceKey()) : matches.get(0).sourceName() + "明细");
        }
        return name + (totals ? "总拉力" : "拉力明细");
    }

    public ForceDataQueries.Slice<Row> rows(String scope, Filter filter, boolean totals, Cursor after,
                                            int offset, int limit, boolean count) {
        return rows(scope,filter,totals,false,after,offset,limit,count,null);
    }

    public ForceDataQueries.Slice<Row> representativeRows(String scope,Filter filter,Cursor after,int limit) {
        if (filter.runKey()==null) throw new IllegalArgumentException("运行代表点查询需要运行编号");
        return rows(scope,filter,false,true,after,0,limit,false,null);
    }

    /** 按采样时间和采集身份连续返回，供单轮报表逐批合并三路拉力。 */
    public record SheetValue(DetailMotion motion, BigDecimal height, LocalDateTime time, long source, String session,
                             long sequence, long device, int channel, BigDecimal tonnes, BigDecimal speed) {
        public boolean sameBatch(SheetValue other) {
            return time.equals(other.time) && source==other.source && Objects.equals(session,other.session)
                    && sequence==other.sequence && device==other.device;
        }
    }

    public void streamRunSheet(String scope, String runKey, int slot, boolean simple,
                               java.util.function.Consumer<SheetValue> output) {
        String height = simple ? "COALESCE(rep.representative_height_m,p.selected_height_m)" : ForceDataQueries.DETAIL_HEIGHT;
        String force = simple ? "COALESCE(rep.display_kg,p.display_value)" : "p.display_value";
        String speed = simple ? "CASE WHEN rep.source_sample_id IS NULL THEN p.speed_mpm ELSE rep.speed_mpm END" : "p.speed_mpm";
        // 旧轮次的回底点也可能标记为 BOTTOM_STOP。只有开轮前的实测批次可以作为起点。
        String endpoint = """
                (p.direction='STOP' AND p.sample_origin='MEASURED' AND p.speed_mpm=0
                  AND p.context_height_m IS NOT NULL AND p.display_value IS NOT NULL AND p.quality='GOOD'
                  AND ((p.motion_event='BOTTOM_STOP' AND p.sampled_at<r.started_at)
                    OR (p.motion_event='TOP_STOP' AND p.sampled_at>r.started_at)))
                """;
        String sql = "SELECT p.direction,p.motion_event,"
                + "ROUND(CASE WHEN p.direction='STOP' THEN p.context_height_m ELSE " + height + " END,2) report_height,"
                + "p.sampled_at,p.source_id,p.source_session,p.sample_seq,p.device_id,"
                + "CASE WHEN p.metric_code='MOTOR_FORCE' THEN 3 ELSE c.slot_no END channel_no,"
                + "CASE WHEN p.direction='STOP' THEN p.display_value ELSE " + force + " END kg,"
                + "CASE WHEN p.direction='STOP' THEN p.speed_mpm ELSE " + speed + " END speed"
                + visibleRows(false, simple)
                + " AND r.record_key=:run AND w.slot_no=:slot AND p.sample_origin IN ('MEASURED','REFERENCE')"
                + " AND (" + endpoint + " OR p.direction='DOWN' OR (COALESCE(p.direction,'UNKNOWN') NOT IN ('STOP','DOWN')"
                + " AND COALESCE(p.motion_event,'UP')='UP'"
                + (simple ? " AND " + RunDataStore.representativeSource() : "") + "))"
                + " ORDER BY p.sampled_at,p.source_id,p.source_session,p.sample_seq,p.device_id,channel_no,p.id";
        db.jdbc.execute(sql, args("scope",scope,"run",runKey,"slot",slot), statement -> {
            // 只对本次导出启用 MySQL 流式读取，不改变采集和普通查询的连接设置。
            if ("MySQL".equals(statement.getConnection().getMetaData().getDatabaseProductName()))
                statement.setFetchSize(Integer.MIN_VALUE);
            try (var rs = statement.executeQuery()) {
                // 每台只缓存最后一个底部批次。顶部首批的各通道全部输出后结束。
                var bottom=new java.util.ArrayList<SheetValue>(3);
                SheetValue top=null;
                boolean ascending=false;
                while (rs.next()) {
                    String direction=rs.getString("direction");
                    if ("DOWN".equals(direction)) {
                        if (ascending || top!=null) break;
                        continue;
                    }
                    var motion="STOP".equals(direction) ? DetailMotion.valueOf(rs.getString("motion_event")) : DetailMotion.UP;
                    var at = instant(rs.getObject("sampled_at", LocalDateTime.class)).atZone(BUSINESS_ZONE);
                    var value=new SheetValue(motion,ForceReadingPrecision.height(rs.getBigDecimal("report_height")),
                            at.toLocalDateTime(), rs.getLong("source_id"), rs.getString("source_session"),
                            rs.getLong("sample_seq"), rs.getLong("device_id"), rs.getInt("channel_no"),
                            ForceReadingPrecision.tonnes(rs.getBigDecimal("kg")), ForceReadingPrecision.speed(rs.getBigDecimal("speed")));
                    if (top!=null && !top.sameBatch(value)) break;
                    if (motion==DetailMotion.BOTTOM_STOP) {
                        if (ascending) continue;
                        if (!bottom.isEmpty() && !bottom.get(0).sameBatch(value)) bottom.clear();
                        bottom.add(value);
                        continue;
                    }
                    if (!bottom.isEmpty()) {
                        bottom.forEach(output);
                        bottom.clear();
                    }
                    if (motion==DetailMotion.TOP_STOP) top=value;
                    else ascending=true;
                    output.accept(value);
                }
                bottom.forEach(output);
            }
            return null;
        });
    }
    private ForceDataQueries.Slice<Row> rows(String scope, Filter filter, boolean totals,boolean representatives,Cursor after,
                                            int offset,int limit,boolean count,Integer runSlot) {
        var params = args("scope",scope,"limit",limit,"offset",offset);
        var sampleFilters = new StringBuilder();
        var joinedFilters = new StringBuilder();
        if (runSlot != null) {
            joinedFilters.append(" AND w.slot_no=:runSlot");
            params.addValue("runSlot", runSlot);
        }
        if (representatives) joinedFilters.append(" AND ").append(RunDataStore.representativeSource());
        if (!totals) sampleFilters.append(filter.runKey() == null
                ? " AND p.sample_origin='MEASURED'" : " AND p.sample_origin IN ('MEASURED','REFERENCE')");
        if (filter.runKey() != null) {
            joinedFilters.append(" AND r.record_key=:run");
            params.addValue("run",filter.runKey());
        }
        if (filter.from() != null) { sampleFilters.append(" AND p.sampled_at>=:from"); params.addValue("from",sampleTimeBoundary(filter.from())); }
        if (filter.to() != null) { sampleFilters.append(" AND p.sampled_at<:to"); params.addValue("to",sampleTimeBoundary(filter.to())); }
        if (filter.deviceId() != null) { sampleFilters.append(" AND p.device_id=:device"); params.addValue("device",filter.deviceId()); }
        if (filter.sourceKey() != null) {
            joinedFilters.append(" AND ").append(totals ? "p.total_source" : SLOT_KEY).append("=:sourceKey");
            params.addValue("sourceKey",filter.sourceKey());
        } else if (!totals && filter.deviceId() != null) {
            sampleFilters.append(" AND p.metric_code='ROPE_FORCE'");
        }
        var sql = new StringBuilder(visibleRows(totals, representatives)).append(sampleFilters).append(joinedFilters);
        long total = 0;
        if (count) {
            total = !totals && !representatives && filter.from()!=null && filter.to()!=null
                    ? countBoundedDetails(sampleFilters, joinedFilters, params)
                    : db.id("SELECT /*+ MAX_EXECUTION_TIME(15000) */ COUNT(*) " + sql, params);
        }
        if (count && offset >= total) return new ForceDataQueries.Slice<>(List.of(), total);
        boolean bounded=filter.runKey()==null && filter.from()!=null && filter.to()!=null;
        String slot = totals ? "IF(p.total_source='SENSOR_TOTAL',0,1)" : "IF(p.metric_code='MOTOR_FORCE',32768,c.slot_no)";
        if (after != null) appendCursor(sql, params, slot, after);
        // Bound the expensive JSON projections and tie sorting to this page, including cursor exports.
        // A counted list has a stable read snapshot. For late pages start at the oldest end
        // and reverse every tie breaker. The outer primary-key lookup restores display order.
        boolean reverse=bounded && count && after==null && offset>0 && offset>total-offset-limit;
        if (bounded) {
            long end=(long)offset+limit;
            if(reverse){
                long size=Math.min(limit,total-offset);
                params.addValue("limit",size).addValue("offset",total-offset-size);
            }
            limitPage(sql,params,(reverse?total-offset:count?Math.min(end,total):end)-1,totals,reverse);
        }
        // A shared height locates the force on the curve, but cannot establish this axis's encoder reading.
        String actualHeight = "IF(p.sample_origin='REFERENCE' OR JSON_EXTRACT(p.origin_snapshot,'$.heightReferenceSlot')>0,NULL,COALESCE(JSON_VALUE(p.origin_snapshot,'$.originalHeight' RETURNING DECIMAL(18,6)),p.context_height_m))";
        String fields = totals ? """
                p.device_name, p.total_source source_name, p.height_m,
                p.height_m actual_height,
                p.display_kg, p.speed_mpm, 0 reference_point
                """ : """
                COALESCE(JSON_UNQUOTE(JSON_EXTRACT(p.object_name_snapshot,'$.deviceName')),w.device_name) device_name,
                %s source_name, %s height_m, %s actual_height,
                %s display_kg,%s speed_mpm,p.sample_origin='REFERENCE' reference_point
                """.formatted(COMPONENT_NAME,representatives?"COALESCE(rep.representative_height_m,p.selected_height_m)":ForceDataQueries.DETAIL_HEIGHT,
                        representatives?"IF(rep.source_sample_id IS NULL,"+actualHeight+",rep.actual_height_m)":actualHeight,
                        representatives?"COALESCE(rep.display_kg,p.display_value)":"p.display_value",
                        representatives?"IF(rep.source_sample_id IS NULL,p.speed_mpm,rep.speed_mpm)":"p.speed_mpm");
        // 合计与分项使用同一批同一台的证据。老记录没有单列采用高度时，沿用该批保存的筛选高度。
        String evidence = runSlot==null && !totals ? "NULL" : totals ? """
                (SELECT JSON_SET(o.origin_snapshot,'$.savedHeight',o.context_height_m)
                 FROM component_sample o WHERE o.source_id=p.source_id AND o.source_session=p.source_session
                   AND o.sample_seq=p.sample_seq AND o.device_id=p.device_id
                   AND o.origin_snapshot IS NOT NULL AND o.sample_origin='MEASURED' ORDER BY o.id LIMIT 1)
                """ : "JSON_SET(p.origin_snapshot,'$.savedHeight',p.context_height_m)";
        var missing=new java.util.HashSet<Batch>();
        String order=" ORDER BY "+FRAME_ORDER+"w.slot_no,p.device_id,source_slot,p.id";
        String scanOrder=reverse
                ?" ORDER BY p.sampled_at,p.source_id,p.source_session,p.sample_seq,w.slot_no DESC,p.device_id DESC,source_slot DESC,p.id DESC"
                :order;
        String page=sql+scanOrder+" LIMIT :limit OFFSET :offset";
        if (offset>0 && bounded && !representatives && runSlot==null && after==null) {
            // 深页先用窄列排出这一页的主键，再按主键读取换算证据。同一条语句保持可见性和同毫秒顺序。
            page=" FROM (SELECT p.id,"+slot+" source_slot "+page+") page_keys "
                    +(totals?"JOIN device_force_total p ON p.id=page_keys.id JOIN power_device w ON w.id=p.device_id "
                            :"JOIN component_sample p ON p.id=page_keys.id "+DETAIL_JOINS)
                    +" ORDER BY "+FRAME_ORDER+"w.slot_no,p.device_id,page_keys.source_slot,p.id";
        }
        var rows = db.jdbc.query("SELECT /*+ MAX_EXECUTION_TIME(15000) */ "+evidence+" evidence,p.id,p.sampled_at,p.source_id,p.source_session,p.sample_seq,w.slot_no,p.device_id,"
                        + slot + " source_slot,p.quality," + fields + page, params, (r,n) -> {
            LocalDateTime at = r.getObject("sampled_at", LocalDateTime.class);
            var cursor = new Cursor(at,r.getLong("source_id"),r.getString("source_session"),r.getLong("sample_seq"),
                    r.getInt("slot_no"),r.getLong("device_id"),r.getInt("source_slot"),r.getLong("id"));
            String source = r.getString("source_name");
            var origin=db.map(r.getString("evidence"));
            if (runSlot!=null && origin.isEmpty() && !r.getBoolean("reference_point")) missing.add(Batch.of(cursor));
            var original=heightNumber(origin.get("originalHeight"));
            var donor=origin.get("heightReferenceSlot");
            boolean reference=r.getBoolean("reference_point");
            String provenance=donor==null?null:"高度参考动力"+donor;
            if ("PREVIOUS_IN_RUN".equals(origin.get("reason")))
                provenance="本轮前值 · "+origin.get("sourceHeight")+" 米";
            var actual=donor!=null || reference?null:original!=null?original:r.getBigDecimal("actual_height");
            var effective=heightNumber(origin.get("effectiveHeight"));
            if (effective==null) effective=donor==null?actual:heightNumber(origin.get("savedHeight"));
            return new Row(cursor,r.getString("device_name"),totals ? totalLabel(source) : source,
                    ForceReadingPrecision.height(r.getBigDecimal("height_m")),ForceReadingPrecision.height(actual),
                    ForceReadingPrecision.tonnes(r.getBigDecimal("display_kg")),ForceReadingPrecision.speed(r.getBigDecimal("speed_mpm")),
                    instant(at).atZone(BUSINESS_ZONE).toOffsetDateTime(),reference,r.getString("quality"),provenance,
                    ForceReadingPrecision.height(effective),heightNumber(origin.get("encoderCount")),original);
        });
        if (!missing.isEmpty()) rows=withArchivedHeights(rows,runSlot,missing);
        return new ForceDataQueries.Slice<>(rows,total);
    }

    private record Batch(long source,String session,long sequence) {
        static Batch of(Cursor c) { return new Batch(c.sourceId(),c.session(),c.sequence()); }
    }
    private record Original(BigDecimal count,BigDecimal height,boolean valid) {}

    // 旧数据只在批次锚点保留编码器。按页读取，严格匹配来源、会话、序号和轴，避免逐行查库。
    private List<Row> withArchivedHeights(List<Row> rows,int slot,java.util.Set<Batch> missing) {
        var readings=new java.util.HashMap<Batch,Original>();
        var keys=missing.stream().map(k->new Object[]{k.source(),k.session(),k.sequence()}).toList();
        db.jdbc.query("""
                SELECT source_id,source_session,sample_seq,
                       JSON_EXTRACT(batch_snapshot,:axis) axis_data,
                       JSON_EXTRACT(batch_snapshot,'$.raw.points') points,
                       JSON_EXTRACT(batch_snapshot,'$.sample.retainedRealtimeValues') retained
                FROM component_sample WHERE batch_anchor=1 AND batch_snapshot IS NOT NULL
                  AND (source_id,source_session,sample_seq) IN (:keys)
                """,args("axis","$.sample.winches["+(slot-1)+"]","keys",keys),rs->{
            var axis=db.map(rs.getString("axis_data"));
            var id=axis.get("winchId");
            String points=rs.getString("points"), retained=rs.getString("retained");
            if (id==null || points==null || retained!=null && db.read(retained,List.class).contains(id+"/HEIGHT")) return;
            for (Object item:db.read(points,List.class)) {
                if (!(item instanceof java.util.Map<?,?> p) || !"encoderCount".equals(p.get("field"))
                        || !id.equals(p.get("winchId"))) continue;
                var count=heightNumber(p.get("rawValue"));
                if (count==null) count=heightNumber(p.get("value"));
                var height=heightNumber(axis.get("heightMeters"));
                boolean valid=Boolean.TRUE.equals(axis.get("heightValid")) && Boolean.TRUE.equals(p.get("valid"))
                        && count!=null && count.signum()!=0 && height!=null;
                readings.put(new Batch(rs.getLong(1),rs.getString(2),rs.getLong(3)),new Original(count,height,valid));
                break;
            }
        });
        return rows.stream().map(r->{
            var original=readings.get(Batch.of(r.cursor()));
            if (original==null || r.reference() || r.provenance()!=null) return r;
            var own=original.valid()?ForceReadingPrecision.height(original.height()):null;
            return new Row(r.cursor(),r.deviceName(),r.sourceName(),r.heightM(),own,r.forceT(),r.speedMPerMinute(),
                    r.sampledAt(),false,r.quality(),null,own,original.count(),original.height());
        }).toList();
    }

    private static BigDecimal heightNumber(Object value) {
        return value instanceof Number n ? new BigDecimal(n.toString()) : null;
    }

    private long countBoundedDetails(CharSequence sampleFilters, CharSequence joinedFilters, MapSqlParameterSource params) {
        // Group rows that share the same device, source and run visibility checks.
        return db.id("""
                SELECT /*+ MAX_EXECUTION_TIME(15000) */ COALESCE(SUM(p.row_count),0)
                FROM (
                    SELECT p.system_id,p.source_id,p.device_id,p.component_id,p.run_id,p.metric_code,COUNT(*) row_count
                    FROM component_sample p
                """ + DETAIL_FILTER + SYSTEM_FILTER + sampleFilters + """

                    GROUP BY p.system_id,p.source_id,p.device_id,p.component_id,p.run_id,p.metric_code
                ) p
                """ + DETAIL_JOINS + " WHERE " + VISIBLE_RUN + joinedFilters, params);
    }

    private void limitPage(StringBuilder sql, MapSqlParameterSource params, long lastOffset,boolean totals,boolean reverse) {
        params.addValue("pageLastOffset", lastOffset);
        String hint=totals?"JOIN_ORDER(p,d,w,r) INDEX(p ix_total_management)":"JOIN_ORDER(p,d,w,c,r) INDEX(p ix_force_management)";
        var boundary = db.jdbc.query("SELECT /*+ MAX_EXECUTION_TIME(15000) "+hint+" */ p.sampled_at " + sql
                + " ORDER BY p.sampled_at "+(reverse?"ASC":"DESC")+" LIMIT 1 OFFSET :pageLastOffset",
                params, (row, index) -> row.getObject(1, LocalDateTime.class));
        if (boundary.isEmpty()) return;
        // Keep every row at the last timestamp so the full order still resolves page-boundary ties.
        sql.append(reverse?" AND p.sampled_at<=:pageBoundary":" AND p.sampled_at>=:pageBoundary");
        params.addValue("pageBoundary", boundary.get(0));
    }

    public static Entry entry(Row row, boolean totals) {
        return new Entry((totals ? "total-" : "sample-") + row.cursor().rowId(),row.deviceName(),row.sourceName(),
                row.heightM(),row.forceT(),row.speedMPerMinute(),row.sampledAt(),row.quality());
    }

    /** 两张表的采样时间均为 DATETIME(3)，向上取整比较等价且避免驱动截断纳秒。 */
    private static LocalDateTime sampleTimeBoundary(Instant boundary) {
        Instant millis = boundary.truncatedTo(ChronoUnit.MILLIS);
        return time(millis.equals(boundary) ? boundary : millis.plusMillis(1));
    }

    private static void appendCursor(StringBuilder sql, MapSqlParameterSource params, String slot, Cursor after) {
        sql.append("""
                 AND (p.sampled_at<:lastTime OR (p.sampled_at=:lastTime AND (
                    (p.source_id,p.source_session,p.sample_seq)<(:lastSource,:lastSession,:lastSeq)
                    OR (p.source_id=:lastSource AND p.source_session=:lastSession AND p.sample_seq=:lastSeq
                        AND (w.slot_no,p.device_id,%s,p.id)>(:lastDeviceSlot,:lastDevice,:lastSlot,:lastId)))))
                """.formatted(slot));
        params.addValue("lastTime",after.time()).addValue("lastSource",after.sourceId())
                .addValue("lastSession",after.session()).addValue("lastSeq",after.sequence())
                .addValue("lastDeviceSlot",after.deviceSlot()).addValue("lastDevice",after.deviceId())
                .addValue("lastSlot",after.sourceSlot()).addValue("lastId",after.rowId());
    }

    private static String totalLabel(String key) {
        return "SENSOR_TOTAL".equals(key) ? "传感器总拉力" : "伺服电机总拉力";
    }

    private static String sourceLabel(String key) {
        return "SERVO".equals(key) ? "伺服电机拉力明细" : "钢绳" + key.substring("ROPE_".length()) + "拉力明细";
    }
}
