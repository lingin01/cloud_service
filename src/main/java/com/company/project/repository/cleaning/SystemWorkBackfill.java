package com.company.project.repository.cleaning;

import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.SystemWorkObservation;
import com.company.project.domain.bo.plc.SystemWorkObservation.Interval;
import com.company.project.domain.bo.plc.SystemWorkObservation.State;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.*;

import static com.company.project.repository.cleaning.SchemaJdbc.args;

/** 回放 application-raw JSONL 的整机状态证据，不改旧采样和实时消费游标。 */
public final class SystemWorkBackfill {
    public static final String COMMAND = "--backfill-system-work";
    private static final int WRITE_BATCH = 500;
    private static final java.util.regex.Pattern DAILY_JOURNAL = java.util.regex.Pattern.compile(
            "application-raw-[0-9]{4}-[0-9]{2}-[0-9]{2}-([0-9a-f-]{36})\\.jsonl");

    private SystemWorkBackfill() { }

    public static void run(String[] arguments) {
        if (arguments.length < 6 || !List.of("--dry-run","--apply").contains(arguments[1]))
            throw new IllegalArgumentException(COMMAND + " --dry-run|--apply 系统ID 起始时间 结束时间 原始日志.jsonl ...");
        long site = Long.parseLong(arguments[2]);
        long from = OffsetDateTime.parse(arguments[3]).toInstant().toEpochMilli();
        long to = OffsetDateTime.parse(arguments[4]).toInstant().toEpochMilli();
        if (site < 1 || from >= to) throw new IllegalArgumentException("系统ID或回补时间范围无效");
        var ds = new DriverManagerDataSource(env("SPRING_DATASOURCE_URL"),env("SPRING_DATASOURCE_USERNAME"),
                env("SPRING_DATASOURCE_PASSWORD"));
        var mapper = new ObjectMapper().findAndRegisterModules().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        var db = new SchemaJdbc(new NamedParameterJdbcTemplate(ds),mapper);
        var params = args("site",site);
        String system = db.jdbc.queryForObject("SELECT system_code FROM site_system WHERE id=:site AND deleted=0",params,String.class);
        long cutover = db.id("SELECT work_timing_cutover_ms FROM site_system WHERE id=:site AND deleted=0",params);
        if (to > cutover)
            throw new IllegalArgumentException("旧口径整机回补的结束时间须在本系统计时切换边界以内 "
                    + Instant.ofEpochMilli(cutover));
        var sources = Set.copyOf(db.jdbc.queryForList("SELECT source_code FROM data_source WHERE system_id=:site",params,String.class));
        var intervals = new TreeMap<Long,Long>();
        var files = Arrays.stream(arguments,5,arguments.length).map(Path::of).toList();
        var audit = collectJournals(files,mapper,sources,from,to,intervals);
        var confirmed = intervals.entrySet().stream().map(entry -> new Interval(entry.getKey(),entry.getValue())).toList();
        long candidateMs = confirmed.stream().mapToLong(interval -> interval.endMs() - interval.startMs()).sum();
        long addedMs = 0;
        if ("--apply".equals(arguments[1])) {
            var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
            var store = new SystemWorkStore(db);
            for (int start = 0; start < confirmed.size(); start += WRITE_BATCH) {
                var batch = confirmed.subList(start,Math.min(start + WRITE_BATCH,confirmed.size()));
                addedMs += Objects.requireNonNull(tx.execute(status -> store.backfill(site,batch)));
            }
            var first = audit.stream().map(FileAudit::firstEvidenceMs).filter(Objects::nonNull).min(Long::compareTo);
            var last = audit.stream().map(FileAudit::lastEvidenceMs).filter(Objects::nonNull).max(Long::compareTo);
            if (first.isPresent() && last.isPresent())
                tx.executeWithoutResult(status -> store.recordEvidence(site,first.get(),last.get()));
        }
        var report = Map.of("systemId",site,"systemCode",system,"mode",arguments[1],"from",Instant.ofEpochMilli(from).toString(),
                "to",Instant.ofEpochMilli(to).toString(),"sources",audit,"confirmedWorkMs",candidateMs,
                "newlyStoredWorkMs",addedMs,"confirmedIntervals",confirmed);
        try {
            System.out.println(mapper.writerWithDefaultPrettyPrinter().writeValueAsString(report));
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    static List<FileAudit> collectJournals(List<Path> files, ObjectMapper mapper, Set<String> sources, long from, long to,
                                          NavigableMap<Long,Long> intervals) {
        var audit = new ArrayList<FileAudit>();
        var perProcess = new HashMap<String,Map<String,SystemWorkObservation>>();
        // 同一进程连续两天的文件按日期回放，保留跨零点相邻采样。旧单文件沿用独立回放。
        for (Path file : files.stream().sorted(Comparator.comparing(path -> path.getFileName().toString())).toList()) {
            var match = DAILY_JOURNAL.matcher(file.getFileName().toString());
            Map<String,SystemWorkObservation> last = match.matches()
                    ? perProcess.computeIfAbsent(match.group(1),key -> new HashMap<>()) : new HashMap<>();
            audit.add(collect(file,mapper,sources,from,to,intervals,last));
        }
        return audit;
    }

    private static FileAudit collect(Path file, ObjectMapper mapper, Set<String> sources, long from, long to,
                                     NavigableMap<Long,Long> intervals, Map<String,SystemWorkObservation> last) {
        long usable = 0, unknown = 0, discontinuities = 0;
        Long first = null, through = null;
        try (var lines = Files.newBufferedReader(file)) {
            for (String line; (line = lines.readLine()) != null;) {
                if (line.isBlank()) continue;
                var evidence = mapper.readTree(line);
                String process = evidence.path("processId").asText();
                if (!process.matches("[A-Za-z0-9-]{1,64}") || !evidence.path("snapshot").isObject())
                    throw new IllegalArgumentException("原始日志缺少有效进程批次身份 " + file.getFileName());
                var snapshot = mapper.treeToValue(evidence.path("snapshot"),PlcDeviceSnapshotBo.class);
                if (!sources.contains(snapshot.deviceId())) continue;
                var observation = SystemWorkObservation.from(snapshot,process).orElse(null);
                if (observation == null) continue;
                long at = observation.timeMs();
                var previous = last.get(observation.source());
                if (previous != null && !observation.follows(previous)) continue;
                last.put(observation.source(),observation);
                if (at >= from && at < to) {
                    if (observation.state() == State.UNKNOWN) {
                        unknown++;
                    } else {
                        usable++;
                        first = first == null ? at : Math.min(first,at);
                        through = through == null ? at : Math.max(through,at);
                    }
                }
                if (previous != null && previous.timeMs() < to && at > from && !observation.continuousWith(previous))
                    discontinuities++;
                observation.workSince(previous).ifPresent(interval -> add(intervals,
                        Math.max(from,interval.startMs()),Math.min(to,interval.endMs())));
            }
        } catch (IOException failure) {
            throw new UncheckedIOException("无法读取原始采集日志 " + file.getFileName(),failure);
        }
        return new FileAudit(file.getFileName().toString(),usable,unknown,discontinuities,first,through);
    }

    static long add(NavigableMap<Long,Long> intervals, long from, long to) {
        if (from >= to) return 0;
        long alreadyStored = 0;
        var previous = intervals.floorEntry(from);
        if (previous != null && previous.getValue() >= from) {
            from = previous.getKey();
            to = Math.max(to,previous.getValue());
            alreadyStored += previous.getValue()-previous.getKey();
            intervals.remove(previous.getKey());
        }
        var next = intervals.ceilingEntry(from);
        while (next != null && next.getKey() <= to) {
            to = Math.max(to,next.getValue());
            alreadyStored += next.getValue()-next.getKey();
            intervals.remove(next.getKey());
            next = intervals.ceilingEntry(from);
        }
        intervals.put(from,to);
        return to-from-alreadyStored;
    }

    private static String env(String key) {
        String value = System.getenv(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("缺少环境变量 " + key);
        return value;
    }

    private record FileAudit(String file, long usableFrames, long unknownFrames, long discontinuities,
                             Long firstEvidenceMs, Long lastEvidenceMs) { }
}
