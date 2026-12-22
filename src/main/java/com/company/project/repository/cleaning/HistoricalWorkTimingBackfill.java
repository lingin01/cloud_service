package com.company.project.repository.cleaning;

import com.company.project.config.PlcAccessProperties.Device;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.SystemWorkObservation.Interval;
import com.company.project.domain.bo.plc.WorkTiming;
import com.company.project.repository.cleaning.HistoricalCalculations.Automatic;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

import static com.company.project.repository.cleaning.SchemaJdbc.*;

/** 旧轮逐轮预览和提交，沿用现有工作日账与整机区间入账。 */
public final class HistoricalWorkTimingBackfill {
    public static final String COMMAND = "--backfill-historical-work-timing";
    private static final String VISIBLE = "r.state='ENDED' AND NOT(r.end_reason <=> 'ASCENT_ARCHIVED') AND r.deleted=0 AND r.voided_at IS NULL AND r.runtime_pending_owner IS NULL";
    private static final String RUN_SELECT = """
            SELECT r.id,r.record_key,r.run_code,r.started_at,r.ended_at,r.duration_ms,r.motion_ms,r.motion_timing_basis,
               r.participant_snapshot,SHA2(CAST(JSON_ARRAY(r.source_id,r.record_key,r.run_code,r.started_at,r.ended_at,
                   r.duration_ms,r.config_version_id,r.participant_snapshot,r.runtime_snapshot) AS CHAR),256),
               EXISTS(SELECT 1 FROM run_record other WHERE other.source_id=r.source_id AND other.id<>r.id
                   AND other.state='ENDED' AND other.deleted=0 AND other.voided_at IS NULL AND other.runtime_pending_owner IS NULL
                   AND other.started_at<r.ended_at AND other.ended_at>r.started_at)
            FROM run_record r WHERE r.system_id=:site AND r.source_id=:source AND COALESCE(r.operation_mode,1)=1 AND
            """ + VISIBLE;

    private final SchemaJdbc db;
    private final SystemWorkStore work;

    private final HistoricalCalculations.Work rules;

    HistoricalWorkTimingBackfill(SchemaJdbc db, HistoricalCalculations.Work rules) {
        this.rules = rules;
        this.db = db;
        work = new SystemWorkStore(db);
    }

    public record Scope(String database, long systemId, long sourceId, Instant from, Instant to, List<String> rawFiles) {
        public Scope {
            rawFiles = rawFiles == null ? List.of() : rawFiles.stream().map(file -> Path.of(file).toAbsolutePath().normalize().toString())
                    .distinct().toList();
            if (database == null || !database.matches("[A-Za-z0-9_]{1,64}") || systemId<=0 || sourceId<=0
                    || from==null || to==null || !from.isBefore(to)) throw new IllegalArgumentException("无效的历史工时补算范围");
        }
    }
    record Site(String database, String server, String systemCode, String sourceCode, long cutoverMs,
                long legacyBaselineMs, boolean curvesVerified) { }
    record RunRow(long id, String key, String code, Instant startedAt, Instant endedAt, long durationMs,
                  long motionMs, String basis, String fingerprint, boolean overlaps) { }
    private record RunInput(RunRow row, JsonNode config) { }
    record FileEvidence(String path, String sha256) { }
    record RunPreview(RunRow original, Automatic.Result evidence, String decision,
                      Long proposedMotionMs, long alreadyCoveredWorkMs, long proposedNetWorkMs) { }
    record Ledger(long totalMs, long intervalMs, Map<LocalDate,Long> days, Map<LocalDate,Long> intervalDays) {
        boolean balanced() { return totalMs==intervalMs && days.equals(intervalDays); }
    }
    record Preview(Scope scope, Site site, Ledger before, List<FileEvidence> files, List<RunPreview> runs,
                   List<Interval> manualWork, Map<LocalDate,Long> proposedNetByDay) { }
    record Outcome(Long runId, String code, String result, long addedWorkMs, String reason) { }
    record Settlement(Ledger before, Ledger after, List<Outcome> results, long netWorkMs, Map<LocalDate,Long> netByDay) { }

    public static void run(String[] args, HistoricalCalculations.Work rules) {
        boolean preview = args.length == 4 && "--dry-run".equals(args[1]);
        boolean apply = args.length == 5 && "--apply".equals(args[1]) && args[3].matches("[A-Fa-f0-9]{64}");
        if (!preview && !apply) throw new IllegalArgumentException(COMMAND
                + " --dry-run 范围.json 预览.json | --apply 预览.json SHA256 对账.json");
        var mapper = new ObjectMapper().findAndRegisterModules().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        var source = new DriverManagerDataSource(env("SPRING_DATASOURCE_URL"),env("SPRING_DATASOURCE_USERNAME"),
                Objects.toString(System.getenv("SPRING_DATASOURCE_PASSWORD"),""));
        var db = new SchemaJdbc(new NamedParameterJdbcTemplate(source),mapper);
        var job = new HistoricalWorkTimingBackfill(db,rules);
        var transactions = new TransactionTemplate(new DataSourceTransactionManager(source));
        transactions.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        Path input = Path.of(args[2]), output = Path.of(args[preview ? 3 : 4]);
        if (Files.exists(output)) throw new IllegalArgumentException("请选择一个未使用的输出文件");
        Object result;
        if (preview) {
            var scope=HistoricalHeightFiles.read(input,mapper,Scope.class,null);
            transactions.setReadOnly(true);
            result=transactions.execute(status -> job.preview(scope));
        } else {
            var plan=HistoricalHeightFiles.read(input,mapper,Preview.class,args[3]);
            result=job.apply(plan,transactions);
        }
        String sha=HistoricalHeightFiles.write(output,mapper,result);
        System.out.println("已保存 " + output + " SHA256=" + sha);
        if (result instanceof Settlement settlement && settlement.results().stream().anyMatch(outcome -> "FAILED".equals(outcome.result())))
            throw new IllegalStateException("有运行未提交，详见对账文件。可以使用同一预览续做。");
    }

    Preview preview(Scope scope) {
        Site site = site(scope);
        Ledger before = ledger(scope.systemId());
        var selected = rows(scope,null);
        var replay = selected.stream().map(this::evidence).toList();
        var manual = rules.manual().get();
        var files = new ArrayList<FileEvidence>();
        for (String name : scope.rawFiles()) files.add(readEvidence(name,site,scope,replay,manual));
        var manualIntervals = manual.finish(site.sourceCode()).stream().map(interval -> new Interval(
                Math.max(interval.startMs(),scope.from().toEpochMilli()),Math.min(interval.endMs(),scope.to().toEpochMilli())))
                .filter(interval -> interval.startMs()<interval.endMs()).toList();
        var existing = existingIntervals(scope.systemId());
        var netByDay = new TreeMap<LocalDate,Long>();
        var runs = new ArrayList<RunPreview>();
        for (int i=0; i<selected.size(); i++) {
            RunRow row = selected.get(i).row();
            var facts = replay.get(i).finish();
            boolean inScope = !row.endedAt().isAfter(scope.to()) && !row.overlaps();
            Long motion = inScope && facts.complete() && facts.intervals().motionMs()<=row.durationMs() ? facts.intervals().motionMs() : null;
            var decision = decision(row,inScope,motion,facts);
            long overlap = 0, net = 0;
            if (Set.of("READY_RUN", "WORK_ONLY").contains(decision)) {
                var intervals = facts.intervals().workIntervals();
                net = credit(existing,intervals,netByDay);
                overlap = length(intervals)-net;
            }
            runs.add(new RunPreview(row,facts,decision,motion,overlap,net));
        }
        var manualWork = new WorkTiming.Automatic(List.of(),manualIntervals).workIntervals();
        credit(existing,manualWork,netByDay);
        return new Preview(scope,site,before,List.copyOf(files),List.copyOf(runs),manualWork,netByDay);
    }

    private Automatic evidence(RunInput input) {
        var config = input.config();
        if (!config.isObject()) throw new IllegalStateException("历史轮缺少运行配置快照 " + input.row().id());
        var calibration = new Device();
        calibration.setHeightMin(decimal(config.path("heightMin")));
        calibration.setHeightMax(decimal(config.path("heightMax")));
        var reference = decimal(config.path("encoderReferenceHeight"));
        if (reference!=null) calibration.setEncoderReferenceHeight(reference);
        var anchorHeight = decimal(config.path("verifiedLowestHeight"));
        if (anchorHeight != null) calibration.setVerifiedLowestHeight(anchorHeight);
        loadCounts(config.path("encoderBottomCounts"),calibration.getEncoderBottomCounts());
        loadCounts(config.path("verifiedLowestEncoderCounts"),calibration.getVerifiedLowestEncoderCounts());
        return rules.automatic().create(input.row().startedAt(),input.row().endedAt(),calibration,
                nullableLong(config.path("plcMappingVersion")),nullableLong(config.path("plcPolicyVersion")),reference!=null);
    }

    private static java.math.BigDecimal decimal(JsonNode value) { return value.isNumber() ? value.decimalValue() : null; }

    private static Long nullableLong(JsonNode value) { return value.isIntegralNumber() && value.canConvertToLong() ? value.longValue() : null; }

    private static void loadCounts(JsonNode config, Map<Integer,java.math.BigDecimal> counts) {
        config.fields().forEachRemaining(slot -> {
            if (slot.getKey().matches("[1-4]") && slot.getValue().isNumber())
                counts.put(Integer.valueOf(slot.getKey()),slot.getValue().decimalValue());
        });
    }

    private static String decision(RunRow row, boolean inScope, Long motion, Automatic.Result facts) {
        if (row.basis()!=null) return !WorkTiming.BASIS.equals(row.basis()) || motion!=null && motion!=row.motionMs()
                ? "EXISTING_TIMING_CONFLICT" : "ALREADY_CONFIRMED";
        if (!inScope) return row.overlaps() ? "OVERLAPPING_RUN" : "RUN_END_OUTSIDE_RANGE";
        if (facts.complete() && motion==null) return "MOTION_EXCEEDS_ARCHIVED_DURATION";
        if (motion!=null) return "READY_RUN";
        return facts.intervals().workIntervals().isEmpty() ? "INSUFFICIENT_EVIDENCE" : "WORK_ONLY";
    }

    private FileEvidence readEvidence(String name,Site site,Scope scope,List<Automatic> replay,
                                      HistoricalCalculations.Manual manual) {
        var digest=sha256();
        try (var stream = new DigestInputStream(Files.newInputStream(Path.of(name)),digest);
             var lines = new BufferedReader(new InputStreamReader(stream,StandardCharsets.UTF_8))) {
            String line;
            while ((line=lines.readLine())!=null) {
                if (line.isBlank()) continue;
                JsonNode event=db.mapper.readTree(line);
                String process=event.path("processId").asText();
                var node=event.path("snapshot");
                if (!process.matches("[A-Za-z0-9-]{1,64}") || !node.isObject())
                    throw new IllegalArgumentException("原始日志缺少批次身份 " + name);
                if (!site.sourceCode().equals(node.path("deviceId").asText())) continue;
                var raw=db.mapper.treeToValue(node,PlcDeviceSnapshotBo.class);
                if (raw.sampledAt()==null) throw new IllegalArgumentException("原始日志缺少采集时间 " + name);
                var capture=new Automatic.Capture(process,raw);
                replay.forEach(tracker -> tracker.accept(capture));
                if (!raw.sampledAt().isBefore(scope.from().minusSeconds(5)) && !raw.sampledAt().isAfter(scope.to().plusSeconds(5)))
                    manual.accept(capture);
            }
        } catch (IOException failure) { throw new UncheckedIOException("读取历史现场日志失败 " + name,failure); }
        return new FileEvidence(name,HexFormat.of().formatHex(digest.digest()));
    }

    private Site site(Scope scope) {
        var site=db.jdbc.queryForObject("""
                SELECT DATABASE(),@@server_uuid,s.system_code,d.source_code,s.work_timing_cutover_ms,s.legacy_work_baseline_ms,
                    s.trend_backfill_verified_at IS NOT NULL AND s.trend_history_importing=0
                FROM site_system s JOIN data_source d ON d.system_id=s.id
                WHERE s.id=:site AND s.deleted=0 AND d.id=:source
                """,args("site",scope.systemId(),"source",scope.sourceId()),
                (r,n) -> new Site(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getLong(5),r.getLong(6),r.getBoolean(7)));
        if (site==null || !scope.database().equals(site.database()) || scope.to().toEpochMilli()>site.cutoverMs())
            throw new IllegalArgumentException("目标数据库不符或历史时间超出本系统切换边界");
        return site;
    }

    private List<RunInput> rows(Scope scope,Long lockedRun) {
        var params=args("site",scope.systemId(),"source",scope.sourceId(),"from",time(scope.from()),"to",time(scope.to()),"id",lockedRun);
        return db.jdbc.query(RUN_SELECT+" AND r.started_at>=:from AND r.started_at<:to "
                +(lockedRun==null ? " ORDER BY r.started_at,r.id" : " AND r.id=:id FOR UPDATE OF r"),params,(r,n) ->
                new RunInput(new RunRow(r.getLong(1),r.getString(2),r.getString(3),instant(r.getObject(4,LocalDateTime.class)),
                        instant(r.getObject(5,LocalDateTime.class)),r.getLong(6),r.getLong(7),r.getString(8),r.getString(10),r.getBoolean(11)),
                        db.read(r.getString(9),JsonNode.class)));
    }

    private NavigableMap<Long,Long> existingIntervals(long site) {
        var result = new TreeMap<Long,Long>();
        db.jdbc.query("SELECT start_ms,end_ms FROM system_work_interval WHERE system_id=:site ORDER BY start_ms",
                args("site",site),row -> { SystemWorkBackfill.add(result,row.getLong(1),row.getLong(2)); });
        return result;
    }

    private Ledger ledger(long site) {
        var params=args("site",site);
        long total=db.id("SELECT COALESCE(MAX(work_ms),0) FROM system_work_total WHERE system_id=:site",params);
        var days=new TreeMap<LocalDate,Long>();
        db.jdbc.query("SELECT business_date,work_ms FROM system_work_day WHERE system_id=:site AND work_ms<>0 ORDER BY business_date",params,
                row -> {days.put(row.getObject(1,LocalDate.class),row.getLong(2));});
        var intervalDays=new TreeMap<LocalDate,Long>();
        db.jdbc.query("SELECT business_date,SUM(end_ms-start_ms) FROM system_work_interval WHERE system_id=:site GROUP BY business_date",params,
                row -> {intervalDays.put(row.getObject(1,LocalDate.class),row.getLong(2));});
        long intervals=intervalDays.values().stream().mapToLong(Long::longValue).sum();
        return new Ledger(total,intervals,days,intervalDays);
    }

    static long credit(NavigableMap<Long,Long> seen,List<Interval> proposed,Map<LocalDate,Long> netByDay) {
        long added=0;
        for (var interval : new WorkTiming.Automatic(List.of(),proposed).workIntervals()) {
            for (long from=interval.startMs(); from<interval.endMs();) {
                var day=Instant.ofEpochMilli(from).atZone(BUSINESS_ZONE).toLocalDate();
                long end=Math.min(interval.endMs(),day.plusDays(1).atStartOfDay(BUSINESS_ZONE).toInstant().toEpochMilli());
                long extra=SystemWorkBackfill.add(seen,from,end);
                if (extra>0) netByDay.merge(day,extra,Long::sum);
                added+=extra;
                from=end;
            }
        }
        return added;
    }

    private static long length(List<Interval> intervals) {
        return intervals.stream().mapToLong(i -> i.endMs()-i.startMs()).sum();
    }

    Settlement apply(Preview plan,TransactionTemplate transactions) {
        Scope scope=plan.scope();
        long site=scope.systemId();
        plan.files().forEach(HistoricalWorkTimingBackfill::verifyFile);
        var before=transactions.execute(status -> { guard(plan); return ledger(site); });
        var results=new ArrayList<Outcome>();
        for (var candidate:plan.runs()) {
            var row=candidate.original();
            if (!Set.of("READY_RUN","WORK_ONLY").contains(candidate.decision())) {
                results.add(new Outcome(row.id(),row.code(),candidate.decision(),0,candidate.evidence().reason()));
                continue;
            }
            try {
                results.add(transactions.execute(status -> settle(plan,candidate)));
            } catch (RuntimeException changed) {
                results.add(new Outcome(row.id(),row.code(),"FAILED",0,changed.getMessage()));
            }
        }
        if (!plan.manualWork().isEmpty()) {
            try {
                long added=Objects.requireNonNull(transactions.execute(status -> { guard(plan); return work.backfill(site,plan.manualWork()); }));
                results.add(new Outcome(null,null,"MANUAL_WORK",added,null));
            } catch (RuntimeException changed) {
                results.add(new Outcome(null,null,"FAILED",0,changed.getMessage()));
            }
        }
        var after=transactions.execute(status -> ledger(site));
        var delta=new TreeMap<>(after.days());
        before.days().forEach((day,value) -> delta.merge(day,-value,Long::sum));
        delta.values().removeIf(value->value==0);
        return new Settlement(before,after,List.copyOf(results),results.stream().mapToLong(Outcome::addedWorkMs).sum(),delta);
    }

    private Outcome settle(Preview plan,RunPreview candidate) {
        guard(plan);
        Scope scope=plan.scope();
        var original=candidate.original();
        var current=rows(scope,original.id()).stream().findFirst().orElseThrow(() -> new IllegalStateException("运行不可补算"));
        var row=current.row();
        if (!row.fingerprint().equals(original.fingerprint()) || row.overlaps() || row.endedAt().isAfter(scope.to()))
            throw new IllegalStateException("运行身份、前像或归属已变化");
        if ("READY_RUN".equals(candidate.decision()) && WorkTiming.BASIS.equals(row.basis())
                && Objects.equals(candidate.proposedMotionMs(),row.motionMs())
                && work.matchesHistoricalSettlement(scope.systemId(),scope.sourceId(),row.id(),row.motionMs(),candidate.evidence().intervals()))
            return new Outcome(row.id(),row.code(),"ALREADY_CONFIRMED",0,null);
        if (row.motionMs()!=original.motionMs() || !Objects.equals(row.basis(),original.basis()))
            throw new IllegalStateException("已保存或已确认时长有变化");
        var intervals=candidate.evidence().intervals();
        if (candidate.proposedMotionMs()!=null && (!candidate.evidence().complete() || candidate.proposedMotionMs()!=intervals.motionMs()))
            throw new IllegalStateException("历史轮缺少完整的往返计时证据");
        if (intervals.workIntervals().stream().anyMatch(i -> i.startMs()<row.startedAt().toEpochMilli()
                || i.endMs()>row.endedAt().toEpochMilli())) throw new IllegalStateException("补算证据超出本轮时间");
        long added=candidate.proposedMotionMs()==null ? work.backfill(scope.systemId(),intervals.workIntervals())
                : work.settleHistoricalRun(scope.systemId(),scope.sourceId(),row.id(),row.key()==null?"historical-run-"+row.id():row.key(),row.motionMs(),intervals);
        return new Outcome(row.id(),row.code(),candidate.proposedMotionMs()==null?"WORK_ONLY":"SETTLED",added,candidate.evidence().reason());
    }

    private void guard(Preview plan) {
        db.lockSite(plan.scope().systemId());
        var current=site(plan.scope());
        var before=plan.site();
        if (!current.database().equals(before.database()) || !current.server().equals(before.server())
                || !current.systemCode().equals(before.systemCode()) || !current.sourceCode().equals(before.sourceCode())
                || current.cutoverMs()!=before.cutoverMs() || current.legacyBaselineMs()!=before.legacyBaselineMs() || !current.curvesVerified())
            throw new IllegalStateException("目标系统或切换边界已变化，或平均曲线尚未核验");
        if (!ledger(plan.scope().systemId()).balanced()) throw new IllegalStateException("旧工时账缺少可核对的区间，无法确认净增");
    }

    private static void verifyFile(FileEvidence file) {
        var digest=sha256();
        try (var stream=new DigestInputStream(Files.newInputStream(Path.of(file.path())),digest)) {
            stream.transferTo(java.io.OutputStream.nullOutputStream());
        } catch (IOException failure) { throw new UncheckedIOException("核对日志证据失败",failure); }
        if (!file.sha256().equals(HexFormat.of().formatHex(digest.digest())))
            throw new IllegalStateException("原始日志已变化 " + file.path());
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static String env(String key) {
        var value=System.getenv(key);
        if (value==null || value.isBlank()) throw new IllegalArgumentException("缺少环境变量 " + key);
        return value;
    }
}
