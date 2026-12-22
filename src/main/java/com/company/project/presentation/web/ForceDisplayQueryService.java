package com.company.project.presentation.web;

import com.company.project.domain.exception.PageApiException;
import com.company.project.repository.cleaning.ForceDataQueries;
import com.company.project.repository.cleaning.ForceDataQueries.*;
import com.company.project.repository.cleaning.ForceManagementData;
import jakarta.validation.constraints.*;
import lombok.Getter;
import lombok.Setter;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.*;

/** 拉力与总力页面读取同一套已保存数据；原运行记录继续使用命令中心接口。 */
@Service
public class ForceDisplayQueryService {
    private static final int CURVE_POINTS = 5000;

    private final PageAccess access;
    private final ForceDataQueries data;

    public ForceDisplayQueryService(PageAccess access, ForceDataQueries data) {
        this.access = access;
        this.data = data;
    }

    public DeviceChoices devices(Scope query, Authentication auth) {
        return new DeviceChoices(data.devices(read(query.systemCode, auth)));
    }

    public ForceManagementData.Options managementOptions(Scope query, Authentication auth) {
        return data.management().options(read(query.systemCode, auth));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ManagementPage managementPage(ManagementQuery query, Authentication auth, boolean totals) {
        String scope = read(query.systemCode, auth);
        var management = data.management();
        var filter = management.validateRange(scope, instant(query.fromAt), instant(query.toAt), query.deviceId, query.sourceKey, totals);
        if (query.deviceId != null || query.sourceKey != null) management.exportLabel(scope, filter, totals);
        var result = management.rows(scope, filter, totals, null, (query.page - 1) * 12, 12, true);
        return new ManagementPage(result.entries().stream().map(row -> ForceManagementData.entry(row, totals)).toList(),
                result.total(), query.page, 12);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public CollectionDates managementDates(Scope query, Authentication auth, boolean totals) {
        String scope = read(query.systemCode, auth);
        return new CollectionDates(data.management().collectionDates(scope, totals));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ManagementFilterOptions managementFilterOptions(Scope query, Authentication auth, boolean totals) {
        String scope=read(query.systemCode,auth);
        var management=data.management();
        var dates=management.collectionDates(scope,totals);
        var options=management.options(scope);
        return new ManagementFilterOptions(dates,dates.isEmpty()?null:dates.get(dates.size()-1),
                options.entries(),totals?options.totalSources():options.sources());
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Paged<ForceRow> forces(ForceQuery query, Authentication auth) {
        String device = read(query.systemCode, auth);
        var slice = data.forces(device, filter(query), List.of(), null, query.offset(), query.pageSize);
        return paged(query, slice);
    }

    public ForceRow force(long id, Scope query, Authentication auth) {
        var row = data.force(read(query.systemCode, auth), id)
                .orElseThrow(() -> new PageApiException(404, "FORCE_NOT_FOUND", "未找到此拉力记录"));
        return row;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public SeriesResponse forceSeries(ForceQuery query, Authentication auth) {
        String device = read(query.systemCode, auth);
        if (query.operationMode == null)
            throw bad("MODE_REQUIRED", "请先选择手动或自动模式");
        if (query.recordCode == null) requireRange(query);
        if ("MANUAL".equals(query.operationMode) && query.recordCode != null)
            throw bad("MANUAL_RANGE_REQUIRED", "手动曲线请按采集时间查询");
        var rows = data.forceSeries(device, filter(query), decode(query.cursor), CURVE_POINTS + 1);
        boolean complete = rows.size() <= CURVE_POINTS;
        var visible = rows.subList(0, Math.min(rows.size(), CURVE_POINTS));
        Map<String, List<ForceRow>> grouped = new LinkedHashMap<>();
        for (var row : visible) {
            // 跨轮或跨部件无法证明确属一条连续曲线。
            String key = String.join("/", row.componentId(), Optional.ofNullable(row.recordCode()).orElse("manual"));
            grouped.computeIfAbsent(key, unused -> new ArrayList<>()).add(row);
        }
        List<Series> series = new ArrayList<>();
        for (var entry : grouped.entrySet()) {
            var first = entry.getValue().get(0);
            var ordered = entry.getValue().stream().sorted(Comparator.comparing(ForceRow::sampledAt)
                    .thenComparingLong(row -> Long.parseLong(row.id())));
            series.add(new Series(entry.getKey(), first.deviceName() + " · " + first.componentName(), first.source(),
                    first.operationMode(), ordered.map(row -> new Point(row.id(), row.sampledAt(), row.heightM(),
                            row.displayValue(), row.segmentId())).toList()));
        }
        String next = complete ? null : encode(visible.get(visible.size() - 1));
        return new SeriesResponse(series, complete, next, "kg");
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Paged<TotalRow> totals(TotalQuery query, Authentication auth) {
        String device = read(query.systemCode, auth);
        validateRange(query);
        var slice = data.totals(device, instant(query.fromAt), instant(query.toAt),
                query.recordCode == null ? List.of() : List.of(query.recordCode),
                null, null, query.offset(), query.pageSize);
        return paged(query, slice);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public SeriesResponse totalSeries(TotalQuery query, Authentication auth) {
        String device = read(query.systemCode, auth);
        if (query.recordCode == null) throw bad("RUN_REQUIRED", "请选择运行记录");
        heightRange(query.heightMin, query.heightMax);
        Long after = null;
        if (query.cursor != null) {
            try { after = Long.parseLong(query.cursor); }
            catch (NumberFormatException invalid) { throw bad("INVALID_CURSOR", "曲线游标无效"); }
            if (after < 1) throw bad("INVALID_CURSOR", "曲线游标无效");
        }
        var rows = data.totalHeights(device, query.recordCode, query.heightMin, query.heightMax, after, CURVE_POINTS + 1);
        boolean complete = rows.size() <= CURVE_POINTS;
        var visible = rows.subList(0, Math.min(rows.size(), CURVE_POINTS));
        var points = visible.stream().sorted(Comparator.comparing(HeightRow::heightM))
                .map(row -> new Point(row.id(), row.sampledAt(), row.heightM(), row.displayValue(), null)).toList();
        var series = new Series(query.recordCode, "系统总拉力", "SYSTEM_TOTAL", "AUTO", points);
        return new SeriesResponse(points.isEmpty() ? List.of() : List.of(series), complete,
                complete ? null : visible.get(visible.size() - 1).id(), "kg");
    }

    private String read(String systemCode, Authentication auth) {
        return access.resolve(systemCode, null, "device:read", auth).context().deviceId();
    }

    static ForceFilter filter(ForceQuery query) {
        validateRange(query);
        heightRange(query.heightMin, query.heightMax);
        return new ForceFilter(instant(query.fromAt), instant(query.toAt), query.operationMode, query.source,
                query.deviceId, query.componentId, query.recordCode, query.heightMin, query.heightMax, null, null);
    }

    static void requireRange(PageQuery query) {
        validateRange(query);
        if (query.fromAt == null || query.toAt == null) throw bad("RANGE_REQUIRED", "请选择起止时间");
    }

    private static void validateRange(PageQuery query) {
        if ((query.fromAt == null) != (query.toAt == null)
                || query.fromAt != null && !query.fromAt.isBefore(query.toAt))
            throw bad("INVALID_RANGE", "起止时间必须同时提供，结束时间应晚于开始时间");
    }

    private static void heightRange(BigDecimal from, BigDecimal to) {
        if (from != null && to != null && from.compareTo(to) > 0)
            throw bad("INVALID_HEIGHT_RANGE", "最高高度不能小于最低高度");
    }

    static <T> Paged<T> paged(PageQuery query, Slice<T> slice) {
        return new Paged<>(slice.entries(), slice.total(), query.page, query.pageSize, "kg");
    }

    static Instant instant(OffsetDateTime value) { return value == null ? null : value.toInstant(); }

    private static PageApiException bad(String code, String message) { return new PageApiException(400, code, message); }

    private static String encode(ForceRow row) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(
                (row.sampledAt() + "/" + row.id()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static Cursor decode(String cursor) {
        if (cursor == null) return null;
        try {
            String[] parts = new String(Base64.getUrlDecoder().decode(cursor), java.nio.charset.StandardCharsets.UTF_8).split("/", 2);
            long id = Long.parseLong(parts[1]);
            if (id < 1) throw new IllegalArgumentException();
            return new Cursor(Instant.parse(parts[0]), id);
        } catch (RuntimeException invalid) {
            throw bad("INVALID_CURSOR", "曲线游标无效");
        }
    }

    public record DeviceChoices(List<DeviceChoice> entries) { }
    public record CollectionDates(List<java.time.LocalDate> dates) { }
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    public record ManagementFilterOptions(List<java.time.LocalDate> dates,java.time.LocalDate latestDate,
            List<DeviceChoice> devices,List<ForceManagementData.SourceChoice> sources) { }
    public record ManagementPage(List<ForceManagementData.Entry> entries, long total, int page, int pageSize) { }
    public record Paged<T>(List<T> entries, long total, int page, int pageSize, String forceUnit) { }
    public record SeriesResponse(List<Series> series, boolean complete, String nextCursor, String forceUnit) { }
    public record Series(String id, String name, String source, String operationMode, List<Point> points) { }
    public record Point(String id, Instant time, BigDecimal heightM, BigDecimal displayValue, String segmentId) { }

    @Getter @Setter
    public static class Scope {
        @NotBlank @Pattern(regexp = "[A-Za-z0-9._-]{1,64}") protected String systemCode;
    }

    @Getter @Setter
    public static class ManagementQuery extends Scope {
        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) private OffsetDateTime fromAt;
        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) private OffsetDateTime toAt;
        @Min(1) @Max(1000000) private int page = 1;
        @Min(12) @Max(12) private int pageSize = 12;
        @Positive private Long deviceId;
        @Pattern(regexp = "ROPE_[1-9][0-9]{0,4}|SERVO|SENSOR_TOTAL|SERVO_TOTAL") private String sourceKey;
    }

    @Getter @Setter
    public static class PageQuery extends Scope {
        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) protected OffsetDateTime fromAt;
        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) protected OffsetDateTime toAt;
        @Min(1) @Max(1000000) protected int page = 1;
        @Min(1) @Max(200) protected int pageSize = 10;
        int offset() { return (page - 1) * pageSize; }
    }

    @Getter @Setter
    public static class TotalQuery extends PageQuery {
        @Pattern(regexp = "[A-Za-z0-9._:-]{1,64}") protected String recordCode;
        @DecimalMin("0") protected BigDecimal heightMin;
        @DecimalMin("0") protected BigDecimal heightMax;
        @Size(max = 128) protected String cursor;
    }

    @Getter @Setter
    public static class ForceQuery extends TotalQuery {
        @Pattern(regexp = "AUTO|MANUAL") private String operationMode;
        @Pattern(regexp = "SENSOR|MOTOR") private String source;
        @Positive private Long deviceId;
        @Positive private Long componentId;
    }

    @Getter @Setter
    public static class BehaviorQuery extends PageQuery {
        @Positive private Long deviceId;
        @Pattern(regexp = "[A-Z_]{1,32}") private String behaviorType;
        @Pattern(regexp = "[A-Za-z0-9._:-]{1,64}") private String sourceCode;
        @Pattern(regexp = "[A-Za-z0-9._:-]{1,128}") private String pointId;
        private com.company.project.domain.bo.plc.PlcReadGroup group;
    }
}
