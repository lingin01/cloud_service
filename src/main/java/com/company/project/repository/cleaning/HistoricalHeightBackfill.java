package com.company.project.repository.cleaning;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.Set;

/** 离线历史高度回算入口，不启动 Spring 服务或现场通信。 */
public final class HistoricalHeightBackfill {
    public static final String COMMAND = "--backfill-historical-height";

    public record Scope(String database, long systemId, long sourceId, long oldMappingVersion,
                        Long targetMappingVersion, Instant from, Instant to, Set<Integer> slots,
                        Map<String,String> completeRunEvidence, boolean includeProtectedDates, HistoricalHeightEvidence.Rule rule) {
        public Scope(String database,long systemId,long sourceId,long oldMappingVersion,Long targetMappingVersion,
                     Instant from,Instant to,Set<Integer> slots,Map<String,String> completeRunEvidence,boolean includeProtectedDates) {
            this(database,systemId,sourceId,oldMappingVersion,targetMappingVersion,from,to,slots,completeRunEvidence,
                    includeProtectedDates,HistoricalHeightEvidence.Rule.REFERENCE_120_TO_100);
        }
        public Scope {
            rule = rule == null ? HistoricalHeightEvidence.Rule.REFERENCE_120_TO_100 : rule;
            slots = slots == null ? Set.of() : Set.copyOf(slots);
            completeRunEvidence = completeRunEvidence == null ? Map.of() : Map.copyOf(completeRunEvidence);
            if (database == null || !database.matches("[A-Za-z0-9_]+") || systemId < 1 || sourceId < 1
                    || oldMappingVersion < 1 || targetMappingVersion != null && targetMappingVersion <= oldMappingVersion
                    || from == null || to == null || !from.isBefore(to)
                    || slots.isEmpty() || slots.stream().anyMatch(slot -> slot < 1 || slot > 4))
                throw new IllegalArgumentException("回算范围缺少有效的库名、来源、旧新映射版本、设备槽位或时间区间");
        }
    }

    private HistoricalHeightBackfill() {}

    public static void run(String[] args, HistoricalCalculations rules) {
        if (args.length != 4 || !Set.of("--draft", "--dry-run", "--apply", "--rollback",
                "--recover-dry-run","--recover-apply","--recover-rollback").contains(args[1]))
            throw new IllegalArgumentException("用法：" + COMMAND
                    + " --draft|--dry-run|--recover-dry-run 输入.json 输出.json "
                    + "或 --apply|--rollback|--recover-apply|--recover-rollback 审核清单.json SHA256");
        var mode = args[1];
        var mapper = new ObjectMapper().findAndRegisterModules()
                .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .enable(JsonGenerator.Feature.WRITE_BIGDECIMAL_AS_PLAIN);
        var source = new DriverManagerDataSource(env("SPRING_DATASOURCE_URL"),
                env("SPRING_DATASOURCE_USERNAME"), env("SPRING_DATASOURCE_PASSWORD"));
        var db = new SchemaJdbc(new NamedParameterJdbcTemplate(source), mapper);
        var transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        var job = new HistoricalHeightStore(db, transaction, rules);
        Path input = Path.of(args[2]);
        if ("--recover-dry-run".equals(mode)) {
            var request=HistoricalHeightFiles.read(input,mapper,HistoricalRunRecovery.Request.class,null);
            transaction.setReadOnly(true);
            var output=transaction.execute(status->new HistoricalRunRecovery(db,job,transaction).plan(request));
            String sha=HistoricalHeightFiles.write(Path.of(args[3]),mapper,output);
            System.out.println("已保存 "+args[3]+" SHA256="+sha);
        } else if ("--draft".equals(mode) || "--dry-run".equals(mode)) {
            var scope = HistoricalHeightFiles.read(input, mapper, Scope.class, null);
            transaction.setReadOnly(true);
            Object output = transaction.execute(status -> "--draft".equals(mode) ? job.draft(scope) : job.plan(scope));
            String sha = HistoricalHeightFiles.write(Path.of(args[3]), mapper, output);
            System.out.println("已保存 " + args[3] + " SHA256=" + sha);
        } else {
            if (!args[3].matches("[a-fA-F0-9]{64}")) throw new IllegalArgumentException("需提供已审核清单的 SHA256");
            String sha=args[3].toLowerCase(java.util.Locale.ROOT);
            if (mode.startsWith("--recover-")) {
                var report=HistoricalHeightFiles.read(input,mapper,HistoricalRunRecovery.Report.class,sha);
                new HistoricalRunRecovery(db,job,transaction).execute(report,sha,"--recover-rollback".equals(mode),
                        input.toAbsolutePath().getParent().resolve("historical-recovery"));
            } else {
                var report = HistoricalHeightFiles.read(input, mapper, HistoricalHeightStore.Report.class, sha);
                job.execute(report, input, sha, "--rollback".equals(mode));
            }
        }
    }

    private static String env(String key) {
        var value = System.getenv(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("缺少环境变量 " + key);
        return value;
    }
}
