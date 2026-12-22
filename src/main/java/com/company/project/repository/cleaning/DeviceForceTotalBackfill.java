package com.company.project.repository.cleaning;

import com.company.project.domain.bo.telemetry.RunHistoryBo.SavedFrame;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.List;

import static com.company.project.repository.cleaning.SchemaJdbc.*;

/** 按明确时段审计或回补历史设备总力，独立于 HTTP 和 PLC 采集进程运行。 */
public final class DeviceForceTotalBackfill {
    public static final String COMMAND = "--backfill-device-force-totals";
    private static final int PAGE_SIZE = 250;
    private static final String ELIGIBLE = """
            FROM component_sample p
            WHERE p.source_id=:source AND p.batch_anchor=1 AND p.sample_origin='MEASURED'
              AND p.sampled_at>=:from AND p.sampled_at<:to
              AND (p.run_id IS NULL OR EXISTS (
                SELECT 1 FROM run_record r WHERE r.id=p.run_id AND r.system_id=p.system_id
                  AND r.deleted=0 AND r.voided_at IS NULL AND r.runtime_pending_owner IS NULL
              ))
            """;

    private DeviceForceTotalBackfill() { }

    public static void run(String[] args) {
        if ((args.length != 5 && args.length != 6) || !List.of("--dry-run","--apply").contains(args[1])) {
            throw new IllegalArgumentException("用法：" + COMMAND
                    + " --dry-run|--apply 来源编号 起始时间(含时区) 结束时间(含时区) [上次完成的采样ID]");
        }
        boolean persist = "--apply".equals(args[1]);
        var from = OffsetDateTime.parse(args[3]);
        var to = OffsetDateTime.parse(args[4]);
        long cursor = args.length == 6 ? Long.parseLong(args[5]) : 0;
        if (!from.isBefore(to) || cursor < 0) throw new IllegalArgumentException("时间区间或采样ID无效");
        var ds = new DriverManagerDataSource(env("SPRING_DATASOURCE_URL"), env("SPRING_DATASOURCE_USERNAME"),
                env("SPRING_DATASOURCE_PASSWORD"));
        var mapper = new ObjectMapper().findAndRegisterModules().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        var db = new SchemaJdbc(new NamedParameterJdbcTemplate(ds),mapper);
        var totals = new DeviceForceTotalStore(db);
        var transaction = new TransactionTemplate(new DataSourceTransactionManager(ds));
        transaction.setReadOnly(!persist);
        long source = db.id("SELECT id FROM data_source WHERE source_code=:code AND deleted=0",args("code",args[2]));
        long system=db.site(args[2]);
        var params = args("source",source,"from",time(from.toInstant()),"to",time(to.toInstant()),"limit",PAGE_SIZE);
        long upper = db.id("SELECT COALESCE(MAX(p.id),0) " + ELIGIBLE, params);
        params.addValue("upper",upper);
        long frames = 0, sensor = 0, servo = 0, missingSensor = 0, missingServo = 0, noEvidence = 0;
        while (cursor < upper) {
            var ids = db.jdbc.queryForList("SELECT p.id " + ELIGIBLE + " AND p.id>:cursor AND p.id<=:upper ORDER BY p.id LIMIT :limit",
                    params.addValue("cursor",cursor),Long.class);
            if (ids.isEmpty()) break;
            for (long id : ids) {
                var counts = transaction.execute(status -> {
                    if (persist) db.lockSite(system);
                    return db.jdbc.query(
                        "SELECT p.system_id,p.source_session,p.sample_seq,p.batch_snapshot " + ELIGIBLE
                                + " AND p.id=:id" + (persist ? " FOR UPDATE" : ""),
                        args("id",id,"source",source,"from",time(from.toInstant()),"to",time(to.toInstant())),
                        (r,n) -> {
                            var frame = new DeviceForceTotalStore.Frame(r.getLong(1),source,args[2],r.getString(2),r.getLong(3));
                            String snapshot = r.getString(4);
                            return new SavedInput(frame,snapshot == null ? null : db.read(snapshot,SavedFrame.class));
                        }).stream().findFirst().map(input -> totals.project(input.frame(),
                                input.saved() == null ? null : input.saved().raw(),persist)).orElse(null);
                });
                cursor = id;
                if (counts == null) continue;
                frames++;
                sensor += counts.sensor();
                servo += counts.servo();
                missingSensor += counts.missingSensor();
                missingServo += counts.missingServo();
                noEvidence += counts.framesWithoutEvidence();
            }
            print(args[1],cursor,upper,frames,sensor,servo,missingSensor,missingServo,noEvidence);
        }
        print(args[1],cursor,upper,frames,sensor,servo,missingSensor,missingServo,noEvidence);
    }

    private static void print(String mode, long cursor, long upper, long frames, long sensor, long servo,
                              long missingSensor, long missingServo, long noEvidence) {
        System.out.printf("%s lastSampleId=%d upperSampleId=%d frames=%d sensor=%d servo=%d missingSensor=%d missingServo=%d framesWithoutEvidence=%d%n",
                mode,cursor,upper,frames,sensor,servo,missingSensor,missingServo,noEvidence);
    }

    private static String env(String key) {
        String value = System.getenv(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("缺少环境变量 " + key);
        return value;
    }

    private record SavedInput(DeviceForceTotalStore.Frame frame, SavedFrame saved) { }
}
