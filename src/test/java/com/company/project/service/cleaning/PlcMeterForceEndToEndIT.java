package com.company.project.service.cleaning;

import com.company.project.Application;
import com.company.project.config.PlcAccessProperties;
import com.company.project.infrastructure.plc.ModbusTcpCodec;
import com.company.project.infrastructure.plc.PlcDeviceService;
import com.company.project.repository.cleaning.CommunicationMaintenanceStore;
import com.company.project.repository.cleaning.CommunicationMaintenanceStore.Action;
import com.company.project.repository.cleaning.CommunicationMaintenanceStore.SourceStatus;
import com.company.project.repository.cleaning.CommunicationMaintenanceStore.State;
import com.company.project.repository.cleaning.PlcPublishedConfigurationStore;
import com.company.project.dto.plc.PlcReadSnapshotDto;
import com.company.project.security.JwtTokenProvider;
import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.extension.AnnotatedElementContext;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.io.TempDirFactory;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.*;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static com.company.project.service.cleaning.MeterTestDatabase.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 21 号方案。IDE 运行全类或 mvn "-Dtest=PlcMeterForceEndToEndIT" test。
 * 需要 JDK 17、可执行的 MySQL 8 mysqld（PATH 或 METER_IT_MYSQLD 指定完整路径）及本机 TCP。
 * 所有数据库、账号、寄存器和待写文件均在本次测试中建立。
 */
class PlcMeterForceEndToEndIT {
    // 部分 Windows MySQL 8 安装无法解析用户临时目录中的非 ASCII 用户名。
    public static final class BuildTemp implements TempDirFactory {
        @Override public Path createTempDirectory(AnnotatedElementContext element,ExtensionContext context) throws java.io.IOException {
            return Files.createTempDirectory(Files.createDirectories(Path.of("target").toAbsolutePath()),"meter-network-");
        }
    }
    @TempDir(factory=BuildTemp.class) Path temporary;
    private static final List<String> UP=List.of("B02","B03","B04","B06","B07","B08","B09","B10","B11","B12","T2","T3");
    private static final List<String> DOWN=List.of("turn","D1","D2","D3","D6","D7","D10","D11");
    private record Batch(String session,long seq) {}
    private record Row(long id,Batch batch,Instant at,int slot,String component,String metric,int mode,Long run,
                       BigDecimal raw,BigDecimal actual,BigDecimal display,BigDecimal height,BigDecimal grid,
                       BigDecimal selected,BigDecimal speed,String basis,String motion,String direction,String rule,
                       String quality,String segment,long mapping,boolean anchor) {}
    private record Run(long id,String key,String state,String owner,String result,Instant start,Instant through) {}
    private record Total(Batch batch,int slot,String type,String quality,BigDecimal kg) {}
    private record Commit(List<Row> rows,List<Run> runs,List<Total> totals) {}
    private record Capture(MeterPlcScript.Frame frame,PlcReadSnapshotDto snapshot,PlcReadSnapshotDto previous) {
        Batch batch() { return new Batch(snapshot.acquisition().sessionId(),snapshot.sequence()); }
    }

    @Test void publishedFixtureMatchesTheKnownWordWidthsAndReferenceSample() {
        var d=MeterTestDatabase.mapping(15020);
        var properties=new PlcAccessProperties();
        properties.setEnabled(true); properties.setDevices(List.of(d)); properties.validate();
        PlcPublishedConfigurationStore.validatePolicy(d,d.collectionPolicy().bind(d));
        var sample=MeterPlcScript.script().stream().filter(f->f.label().equals("M-B02")).findFirst().orElseThrow();
        var motor=d.getPoints().stream().filter(p->p.getAddress()==70).findFirst().orElseThrow();
        byte[] raw=HexFormat.of().parseHex("03e8");
        assertEquals(1000,sample.word(70)); assertEquals(1,motor.getDataType().words());
        number(BigDecimal.valueOf(1000),ModbusTcpCodec.decodeRaw(motor,raw,0,false),"D70 原字");
        var kg=ModbusTcpCodec.decode(motor,raw,0,false).divide(d.getMotorForceDivisor()).setScale(2,RoundingMode.HALF_UP);
        number(new BigDecimal("363.79"),kg,"B02 公斤");
        number(new BigDecimal("0.36"),kg.movePointLeft(3).setScale(2,RoundingMode.HALF_UP),"B02 吨");
        var encoder=d.getPoints().stream().filter(p->p.getAddress()==53).findFirst().orElseThrow();
        var bytes=java.nio.ByteBuffer.allocate(4).putShort((short)sample.word(53)).putShort((short)sample.word(54)).array();
        number(BigDecimal.valueOf(811303),ModbusTcpCodec.decodeRaw(encoder,bytes,0,false),"D53/D54 CDAB");
        number(new BigDecimal("1.10"),sample.height().setScale(2,RoundingMode.HALF_UP),"B02 实测高度");
    }

    @Test void oldQueueAndNewDeliveryShareOneDurableDailyLine() throws Exception {
        var mapper=new ObjectMapper().findAndRegisterModules();
        var at=Instant.parse("2026-01-01T16:00:00Z");
        var event=new com.company.project.domain.bo.plc.FieldPointLog(SOURCE,"session",123L,1L,at,
                "POINT_CHANGE",Map.of(),Map.of("X7",new com.company.project.domain.bo.plc.FieldPointLog.PointObservation("1",at)),Map.of());
        Path pending=Files.createDirectories(temporary.resolve("pending/plc-events"));
        Files.write(pending.resolve("000001-legacy.json"),mapper.writeValueAsBytes(event));
        for (int i=0;i<2;i++) {
            var journal=new FieldEventJournal(mapper,temporary.resolve("pending").toString(),temporary.resolve("logs").toString());
            journal.enqueue(event);
            journal.drain();
            assertTrue(journal.settledForArchive());
        }
        var lines=Files.readAllLines(temporary.resolve("logs/plc-events/2026-01-02.log"));
        assertEquals(1,lines.size());
        assertTrue(lines.get(0).contains("首次发现 1"));
        assertTrue(lines.get(0).contains("现场急停（X7=1）信号未触发"));
    }

    @Test void networkTravelCommitsAndCanBeReadThroughBothPageEndpoints() throws Exception {
        try (var plc=new MeterPlcScript(); var store=new MeterTestDatabase(temporary)) {
            prepareCurrentSchema(store);
            store.publish(plc.port());
            // 暂时拒绝 B02 的伺服插入。仅在本次新建库操作，保留实际工作线程生成的完整待写文件。
            store.db.execute("CREATE TABLE meter_retry_attempt(id INT PRIMARY KEY) ENGINE=MyISAM");
            store.db.execute("""
                    CREATE TRIGGER meter_retry BEFORE INSERT ON component_sample FOR EACH ROW
                    BEGIN IF NEW.metric_code='MOTOR_FORCE' AND NEW.raw_value=1000 AND NEW.operation_mode=0
                    THEN INSERT IGNORE INTO meter_retry_attempt VALUES(1);
                    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='meter E2E retry'; END IF; END
                    """);
            Path saved=temporary.resolve("committed-work.json");
            Commit committed;
            try (var app=start(store,true)) {
                var json=app.getBean(ObjectMapper.class);
                plc.startTravel();
                await("等待首米待写任务",60,()->copyPending(json,saved),plc::last);
                await("等待真实写入失败后自动重试",20,()->store.db.queryForObject(
                        "SELECT COUNT(*) FROM meter_retry_attempt",Integer.class)==1,plc::last);
                assertEquals(0,store.db.queryForObject("SELECT COUNT(*) FROM component_sample WHERE motion_event='UP'",Integer.class),
                        "首米事务提交前，独立连接不应读到部分运动明细");
                store.db.execute("DROP TRIGGER meter_retry");
                plc.awaitTravel();
                var tx=new TransactionTemplate(new DataSourceTransactionManager(store.reader));
                tx.setReadOnly(true);
                tx.setIsolationLevel(java.sql.Connection.TRANSACTION_REPEATABLE_READ);
                Commit[] observed={null};
                await("等待手动明细和已结束的自动轮提交",55,()->{
                    observed[0]=tx.execute(status->read(store.db));
                    return observed[0].runs.stream().anyMatch(r->"ENDED".equals(r.state) && r.owner==null)
                            && observed[0].rows.stream().anyMatch(r->r.mode==0 && "UP".equals(r.motion)
                                    && r.metric.equals("MOTOR_FORCE") && r.raw.intValueExact()==1192);
                },()->plc.last()+" runs="+observed[0].runs+" rows="+observed[0].rows.size());
                committed=observed[0];
                await("等待末批进入正式原码日志",15,()->lastFrameRecorded(json),plc::last);
                var captures=captures(json,plc);
                // 不手工触发统计，也不等五分钟巡检。验证结轮提交本身能唤醒当日日报。
                await("结轮后自动更新日报",40,()->store.db.queryForObject("""
                        SELECT COUNT(*) FROM period_run_summary
                        WHERE period_type='DAY' AND requested_version=computed_version AND computed_version>0
                          AND started_count=1 AND normal_completed_count=1 AND scope_snapshots IS NOT NULL
                        """,Integer.class)==1,()->store.db.queryForList("""
                        SELECT period_type,period_start,requested_version,computed_version,started_count,normal_completed_count
                        FROM period_run_summary
                        """).toString());
                assertAll(()->assertDatabase(committed,captures,plc),()->assertPages(app,committed));
                System.out.println("数据库逐批核对通过。自动普通运动明细采用上行，自动下行用于折返和回底确认。");

            }
            // 模拟数据库已提交、确认文件丢失。重启前原样放回一个真实已结算任务。
            Path pending=temporary.resolve("inbox/operation-audit/00000000000000000001.json");
            Files.copy(saved,pending);
            try (var recovery=start(store,false)) {
                await("等待重启后的工作线程确认已结算任务",45,()->Files.notExists(pending),()->pending.toString());
                assertEquals(committed,read(store.db),"重投同一任务后明细、采集锚点、总力或运行记录有变化");
            }
            System.out.println("已结算任务重投通过。开放米段跨进程接续属于 16 号待实现项。");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void restartCollectsFromPreviouslyStoppedSource(boolean stopAlreadyConfirmed) throws Exception {
        try (var store = new MeterTestDatabase(temporary); var plc = new MeterPlcScript()) {
            prepareCurrentSchema(store);
            store.publish(plc.port());
            SourceStatus previousStop;
            try (var setup = start(store, false)) {
                var maintenance = setup.getBean(CommunicationMaintenanceStore.class);
                var source = setup.getBean(PlcPublishedConfigurationStore.class).source(
                        store.db.queryForObject("SELECT system_id FROM data_source WHERE source_code=?", Long.class, SOURCE),
                        store.db.queryForObject("SELECT id FROM data_source WHERE source_code=?", Long.class, SOURCE));
                maintenance.request(source, UUID.randomUUID().toString(), Action.STOP, USER, false);
                previousStop = maintenance.trackedSources().get(0);
                assertEquals(State.STOPPING, previousStop.status().state());
                if (stopAlreadyConfirmed)
                    assertEquals(State.STOPPED, maintenance.complete(previousStop, false, null).state());
            }

            try (var app = start(store, true)) {
                var maintenance = app.getBean(CommunicationMaintenanceStore.class);
                var devices = app.getBean(PlcDeviceService.class);
                var source = app.getBean(PlcPublishedConfigurationStore.class)
                        .source(previousStop.systemId(), previousStop.sourceId());
                await("重启自动恢复并取得 PLC 应答", 30, () -> maintenance.status(source).state() == State.RUNNING
                        && devices.connection(SOURCE).filter(PlcDeviceService.ConnectionStatus::online).isPresent(), plc::last);
                assertEquals(1, store.db.queryForObject("""
                        SELECT COUNT(*) FROM operation_record WHERE operation_type='PLC_COMMUNICATION_MAINTENANCE'
                        AND operator_user_id IS NULL AND requested_value->>'$.action'='RESUME' AND status='CONFIRMED'
                        """, Integer.class));
                assertEquals("STOPPED", store.db.queryForObject(
                        "SELECT after_value->>'$.state' FROM operation_record WHERE request_id=?", String.class,
                        previousStop.status().requestId()));
                String manualStop = UUID.randomUUID().toString();
                devices.requestMaintenance(SOURCE, () -> maintenance.request(source, manualStop, Action.STOP, USER, false));
                await("本次进程的手动停发生效", 10, () -> maintenance.status(source).state() == State.STOPPED, plc::last);
                assertEquals(manualStop, maintenance.resumeAfterRestart(previousStop).requestId());
                assertTrue(devices.communicationBlocked(SOURCE));
            }
        }
    }

    // 旧版回放测试需要早期表结构。只有启动完整应用的测试才升级空库。
    private void prepareCurrentSchema(MeterTestDatabase store) throws Exception {
        var dir=java.nio.file.Path.of("docs/database/migrations");
        var days=java.nio.file.Files.readString(dir.resolve("V20261125__force_collection_days.sql"));
        // 空测试库没有旧日期要回填，只需建表，不执行客户端 DELIMITER 指令。
        int begin=days.indexOf("CREATE TABLE");
        store.db.execute(days.substring(begin,days.indexOf(";",begin)));
        try (var connection=store.dataSource().getConnection()) {
            for (String name:java.util.List.of("V20261127__force_confirmation_password",
                    "V20261127_02__independent_force_detail","V20261127_03__allow_manual_detail_missing_speed",
                    "V20261128__confirmed_motion_stop","V20261129__device_force_total_partial_and_invalid_readings",
                    "V20261130__historical_config_references")) {
                var resource=new org.springframework.core.io.FileSystemResource(dir.resolve(name+".sql"));
                org.springframework.jdbc.datasource.init.ScriptUtils.executeSqlScript(connection,
                        new org.springframework.core.io.support.EncodedResource(resource,java.nio.charset.StandardCharsets.UTF_8));
            }
        }
    }

    private ServletWebServerApplicationContext start(MeterTestDatabase store,boolean collect) {
        return (ServletWebServerApplicationContext)new SpringApplicationBuilder(Application.class).run(
                "--spring.config.name=meter-e2e-only","--spring.profiles.active=meter-e2e",
                "--server.port=0","--server.address=127.0.0.1","--spring.sql.init.mode=never",
                "--spring.datasource.url="+store.url,"--spring.datasource.username=root","--spring.datasource.password=",
                "--jwt.secret=meter-e2e-key-used-only-with-this-temporary-test-account","--jwt.expiration=1800000",
                "--cleaning.plc.enabled="+collect,"--cleaning.plc.database-configuration=true",
                "--cleaning.plc.worker-interval-ms=10","--cleaning.plc.evidence-directory="+temporary.resolve("raw"),
                "--cleaning.history.runtime-enabled=true",
                "--cleaning.history.runtime-identity-directory="+temporary.resolve("identity"),
                "--cleaning.history.detail-evidence-directory="+temporary.resolve("detail"),
                "--cleaning.history.spool-directory="+temporary.resolve("inbox"),
                "--cleaning.exports.directory="+temporary.resolve("exports"));
    }

    private boolean copyPending(ObjectMapper json,Path destination) {
        Path dir=temporary.resolve("inbox/operation-audit");
        if (!Files.isDirectory(dir)) return false;
        try (var files=Files.newDirectoryStream(dir,"*.json")) {
            for (Path file:files) {
                byte[] bytes;
                try { bytes=Files.readAllBytes(file); } catch (NoSuchFileException consumed) { continue; }
                for (JsonNode f:json.readTree(bytes).path("additionalFrames")) {
                    for (JsonNode p:f.path("raw").path("points")) {
                        if ("winchTorque".equals(p.path("field").asText()) && p.path("index").asInt()==1
                                && p.path("rawValue").asInt()==1000) {
                            Files.write(destination,bytes,StandardOpenOption.CREATE_NEW); return true;
                        }
                    }
                }
            }
        } catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
        return false;
    }

    private static void await(String phase,int seconds,BooleanSupplier ready,Supplier<String> last) throws InterruptedException {
        long end=System.nanoTime()+Duration.ofSeconds(seconds).toNanos();
        do { if (ready.getAsBoolean()) return; Thread.sleep(150); } while (System.nanoTime()<end);
        fail(phase+"超时。最后观察 "+last.get());
    }

    private static Commit read(JdbcTemplate db) {
        var rows=db.query("""
                SELECT p.*,w.slot_no,c.runtime_key component_key,v.version_no
                FROM component_sample p JOIN site_system s ON s.id=p.system_id JOIN data_source d ON d.id=p.source_id
                JOIN power_device w ON w.id=p.device_id JOIN device_component c ON c.id=p.component_id
                LEFT JOIN system_config_version v ON v.id=p.config_version_id
                WHERE s.system_code=? AND d.source_code=? AND p.sample_origin='MEASURED'
                AND p.metric_code IN ('ROPE_FORCE','MOTOR_FORCE') ORDER BY p.id
                """,(r,n)->new Row(r.getLong("id"),new Batch(r.getString("source_session"),r.getLong("sample_seq")),
                r.getObject("sampled_at",LocalDateTime.class).toInstant(ZoneOffset.UTC),r.getInt("slot_no"),r.getString("component_key"),
                r.getString("metric_code"),r.getInt("operation_mode"),r.getObject("run_id",Long.class),
                r.getBigDecimal("raw_value"),r.getBigDecimal("actual_value"),r.getBigDecimal("display_value"),
                r.getBigDecimal("context_height_m"),r.getBigDecimal("detail_height_m"),r.getBigDecimal("selected_height_m"),
                r.getBigDecimal("speed_mpm"),r.getString("speed_basis"),r.getString("motion_event"),r.getString("direction"),
                r.getString("detail_rule_version"),r.getString("quality"),r.getString("segment_id"),r.getLong("version_no"),
                r.getBoolean("batch_anchor")),SITE,SOURCE);
        var runs=db.query("SELECT id,record_key,state,runtime_pending_owner,result,started_at,observed_through FROM run_record ORDER BY id",
                (r,n)->new Run(r.getLong(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),
                        r.getObject(6,LocalDateTime.class).toInstant(ZoneOffset.UTC),
                        r.getObject(7,LocalDateTime.class).toInstant(ZoneOffset.UTC)));
        var totals=db.query("""
                SELECT t.source_session,t.sample_seq,w.slot_no,t.total_source,t.quality,t.display_kg
                FROM device_force_total t JOIN power_device w ON w.id=t.device_id ORDER BY t.id
                """,(r,n)->new Total(new Batch(r.getString(1),r.getLong(2)),r.getInt(3),r.getString(4),r.getString(5),r.getBigDecimal(6)));
        return new Commit(rows,runs,totals);
    }

    private Map<String,Capture> captures(ObjectMapper mapper,MeterPlcScript plc) throws Exception {
        var snapshots=new ArrayList<PlcReadSnapshotDto>();
        var outages=new ArrayList<Long>();
        try (var paths=Files.newDirectoryStream(temporary.resolve("raw"),"*.jsonl")) {
            for (Path file:paths) {
                // 应用可能正在追加最后一个待机帧，只读取换行已完整写出的记录。
                String content=Files.readString(file);
                for (String line:content.substring(0,content.lastIndexOf('\n')+1).lines().toList()) {
                    var s=mapper.treeToValue(mapper.readTree(line).required("snapshot"),PlcReadSnapshotDto.class);
                    if (!s.online()) outages.add(s.sequence());
                    if (s.acquisition().readGroups().contains(com.company.project.domain.bo.plc.PlcReadGroup.SENSOR_FORCE)) snapshots.add(s);
                }
            }
        }
        var frames=MeterPlcScript.script();
        var result=new LinkedHashMap<String,Capture>();
        int index=0;
        PlcReadSnapshotDto prev=null;
        for (var s:snapshots) {
            var f=frames.get(index);
            if (index==1 && matches(frames.get(0),s)) { prev=s; continue; } // 应用启动时首个待机状态可重复读取
            assertTrue(matches(f,s),()->"应用原码与网络脚本不同 "+plc.evidence(f.label())+" seq="+s.sequence());
            assertTrue(s.operationModeAligned(),f.label());
            assertEquals(1L,s.acquisition().mappingVersion(),f.label());
            assertEquals(1L,s.acquisition().policyVersion(),f.label());
            result.put(f.label(),new Capture(f,s,prev));
            if (++index==frames.size()) break;
            prev=s;
        }
        assertEquals(frames.size(),index,"应用原码日志未收全回放。"+plc.last());
        long before=result.get("G-before").snapshot.sequence(), after=result.get("G-after").snapshot.sequence();
        assertTrue(outages.stream().anyMatch(seq->seq>before && seq<after),"断线未进入后端采集记录 "+before+".."+after);
        return result;
    }

    private boolean lastFrameRecorded(ObjectMapper mapper) {
        var frames=MeterPlcScript.script();
        var end=frames.get(frames.size()-1);
        try (var paths=Files.newDirectoryStream(temporary.resolve("raw"),"*.jsonl")) {
            for (Path file:paths) {
                String content=Files.readString(file);
                var lines=content.substring(0,content.lastIndexOf('\n')+1).lines().toList();
                for (int i=lines.size()-1;i>=0;i--) {
                    var s=mapper.treeToValue(mapper.readTree(lines.get(i)).required("snapshot"),PlcReadSnapshotDto.class);
                    if (s.acquisition().readGroups().contains(com.company.project.domain.bo.plc.PlcReadGroup.SENSOR_FORCE))
                        return matches(end,s) && !s.points().isEmpty() && raw(s,"winchUp",1,0);
                }
            }
        } catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
        return false;
    }

    private static boolean matches(MeterPlcScript.Frame f,PlcReadSnapshotDto s) {
        return raw(s,"encoderCount",1,f.count(0)) && raw(s,"ropeTension",1,f.word(30))
                && raw(s,"winchTorque",1,f.word(70)) && raw(s,"operationMode",1,f.auto()?1:0);
    }
    private static boolean raw(PlcReadSnapshotDto s,String field,int slot,int expected) {
        return s.points().stream().anyMatch(p->p.index()==slot && field.equals(p.field())
                && (expected==MeterPlcScript.INVALID ? !p.valid() && p.rawValue()==null
                        : p.valid() && p.rawValue()!=null && p.rawValue().compareTo(BigDecimal.valueOf(expected))==0));
    }
    private static Instant encoderAt(PlcReadSnapshotDto s,int slot) {
        return s.points().stream().filter(p->p.index()==slot && "encoderCount".equals(p.field())).findFirst().orElseThrow().observedAt();
    }

    private static void assertDatabase(Commit commit,Map<String,Capture> captures,MeterPlcScript plc) {
        assertEquals(1,commit.runs.size(),"回底后应结算一轮 "+commit.runs);
        var run=commit.runs.get(0);
        assertEquals("ENDED",run.state); assertNull(run.owner); assertEquals("NORMAL_COMPLETED",run.result);
        var byBatch=commit.rows.stream().collect(Collectors.groupingBy(Row::batch));
        var checked=new HashSet<Long>();
        for (var capture:captures.values()) {
            var f=capture.frame;
            var batch=byBatch.getOrDefault(capture.batch(),List.of());
            if (f.direction()==0) continue; // 停稳代表的身份由实际停稳沿决定，另行核对
            String suffix=f.label().substring(2);
            boolean keep=UP.contains(suffix) || !f.auto() && DOWN.contains(suffix) || f.label().equals("G-after") || f.label().equals("G-valid");
            int slots=f.auto()?4:1;
            String evidence=plc.evidence(f.label())+" batch="+capture.batch();
            assertEquals(keep ? slots*(f.force()==MeterPlcScript.Force.FIRST_ROPE?1:3) : 0,batch.size(),evidence);
            for (int slot=1;keep && slot<=slots;slot++) {
                final int device=slot;
                var selected=batch.stream().filter(r->r.slot==device).toList();
                Set<String> components=f.force()==MeterPlcScript.Force.FIRST_ROPE ? Set.of("S1") :
                        Set.of("S"+(slot*2-1),"S"+(slot*2),"M"+slot);
                assertEquals(components,selected.stream().map(Row::component).collect(Collectors.toSet()),"W"+slot+" "+evidence);
                for (var row:selected) {
                    checkRow(capture,row,run,evidence); checked.add(row.id);
                }
            }
        }
        // 停稳按设备、端点事件计数。出发和返回各对应一次底部停稳。
        var lookup=captures.values().stream().collect(Collectors.toMap(Capture::batch,c->c));
        var stops=new HashMap<String,Integer>();
        for (var batch:byBatch.values()) {
            assertEquals(1L,batch.stream().filter(Row::anchor).count(),"采样锚点 "+batch.get(0).batch);
            for (var row:batch) if (!checked.contains(row.id)) {
                var c=lookup.get(row.batch);
                assertNotNull(c,"库内未知采集身份 "+row);
                assertEquals(0,c.frame.direction(),"额外运动点 "+row);
                assertTrue(c.frame.auto() || row.slot==1,"手动旁带其他设备 "+row);
                String end=c.frame.cm()==100?"BOTTOM_STOP":"TOP_STOP";
                assertEquals(end,row.motion,row.toString()); assertEquals("CONFIRMED_STOP",row.basis);
                number(BigDecimal.ZERO,row.speed,row.toString()); assertNull(row.grid); assertNull(row.selected);
                checkRow(c,row,run,row.toString());
                stops.merge(row.mode+"/W"+row.slot+"/"+end+"/"+row.component,1,Integer::sum);
            }
        }
        for (int mode=0;mode<=1;mode++) for (int slot=1;slot<=(mode==0?1:4);slot++)
            for (String channel:List.of("S"+(2*slot-1),"S"+(2*slot),"M"+slot)) {
                String key=mode+"/W"+slot+"/";
                assertEquals(2,stops.get(key+"BOTTOM_STOP/"+channel),key+channel);
                assertEquals(1,stops.get(key+"TOP_STOP/"+channel),key+channel);
            }
        for (int slot=1;slot<=4;slot++) {
            final int device=slot;
            var plotted=commit.rows.stream().filter(r->r.slot==device && r.selected!=null).toList();
            var buckets=plotted.stream().collect(Collectors.groupingBy(r->r.selected.stripTrailingZeros(),
                    Collectors.mapping(Row::batch,Collectors.toSet())));
            assertTrue(buckets.keySet().containsAll(Set.of(new BigDecimal("1.5"),BigDecimal.valueOf(2))),"缺少半米代表 W"+slot+" "+buckets);
            buckets.forEach((height,ids)->assertEquals(1,ids.size(),"W"+device+" 半米代表 "+height));
            assertTrue(plotted.stream().allMatch(r->r.mode==1 && "UP".equals(r.motion)));
            for (var row:plotted) {
                var expected=row.grid.compareTo(new BigDecimal("1.5"))<=0 ? new BigDecimal("1.5")
                        : row.grid.compareTo(BigDecimal.valueOf(2))<=0 ? BigDecimal.valueOf(2) : new BigDecimal("2.12");
                number(expected,row.selected,"代表点不属于本机实际半米区间 "+row);
            }
        }
        assertTotals(commit);
    }

    private static void checkRow(Capture c,Row r,Run run,String evidence) {
        var f=c.frame;
        String msg="W"+r.slot+" "+r.component+" "+evidence;
        boolean motor=r.component.startsWith("M");
        int address=motor ? 69+r.slot : 29+Integer.parseInt(r.component.substring(1));
        BigDecimal raw=BigDecimal.valueOf(f.word(address));
        BigDecimal kg=motor?raw.multiply(new BigDecimal("36.37895267497055569435026232199579")).movePointLeft(2):raw;
        number(raw,r.raw,msg); number(kg.setScale(2,RoundingMode.HALF_UP),r.actual,msg); number(r.actual,r.display,msg);
        assertEquals(motor?"MOTOR_FORCE":"ROPE_FORCE",r.metric,msg);
        assertEquals(f.auto()?1:0,r.mode,msg);
        // 此脚本仅有一轮。开轮前和结轮后独立留存的底部停点不得挂到相邻轮。
        boolean outsideStop="BOTTOM_STOP".equals(r.motion)
                && (r.at.isBefore(run.start) || r.at.isAfter(run.through));
        assertEquals(f.auto() && !outsideStop ? Long.valueOf(run.id) : null,r.run,msg);
        assertEquals(f.auto()?"METER_FORCE_V3":"METER_FORCE_V2",r.rule,msg); assertEquals("GOOD",r.quality,msg); assertEquals(1L,r.mapping,msg);
        assertNotNull(r.segment,msg);
        assertTrue(Duration.between(r.at,c.snapshot.sampledAt()).abs().toNanos()<1_000_000,msg+" 采集时间");
        number(f.height().setScale(6,RoundingMode.HALF_UP),r.height,msg);
        if (f.direction()==0) { assertEquals("STOP",r.direction,msg); return; }
        String motion=f.direction()>0?"UP":"DOWN";
        assertEquals(motion,r.motion,msg); assertEquals(motion,r.direction,msg);
        number(BigDecimal.valueOf((f.cm()+(f.direction()>0?9:0))/10,1),r.grid,msg);
        if (!f.auto()) assertNull(r.selected,msg);
        // 换向或无有效前点时仍保留拉力，速度缺测不得填零或借用反向速度。
        if (f.label().equals("M-turn") || f.label().equals("G-after")) {
            assertEquals("UNAVAILABLE",r.basis,msg);
            assertNull(r.speed,msg);
            return;
        }
        // 这套旧点表模拟 D80～D83，当前直测速只接受 D85～D88。
        // 包括 B02 在内，逐批用两次编码器原码和实际间隔独立核对推算速度。
        assertEquals("HEIGHT_DELTA",r.basis,msg);
        BigDecimal prevCount=c.previous.points().stream().filter(p->"encoderCount".equals(p.field()) && p.index()==r.slot)
                .findFirst().orElseThrow().rawValue();
        var delta=BigDecimal.valueOf(f.count(r.slot-1)).subtract(prevCount).abs().multiply(new BigDecimal("1.043"))
                .divide(BigDecimal.valueOf(8192));
        long nanos=Duration.between(encoderAt(c.previous,r.slot),encoderAt(c.snapshot,r.slot)).toNanos();
        number(delta.multiply(BigDecimal.valueOf(60_000_000_000L)).divide(BigDecimal.valueOf(nanos),6,RoundingMode.HALF_UP),r.speed,msg);
    }

    private static void assertTotals(Commit c) {
        record Key(Batch batch,int slot,String type) {}
        var totals=new HashMap<Key,Total>();
        for (var t:c.totals) assertNull(totals.put(new Key(t.batch,t.slot,t.type),t),"重复设备总力 "+t);
        var groups=c.rows.stream().collect(Collectors.groupingBy(r->new Key(r.batch,r.slot,
                "MOTOR_FORCE".equals(r.metric)?"SERVO_TOTAL":"SENSOR_TOTAL")));
        groups.forEach((k,rows)->{
            var t=totals.remove(k);
            assertNotNull(t,"缺少设备总力 "+k);
            if ("SENSOR_TOTAL".equals(k.type) && rows.size()==1) {
                assertEquals("MISSING",t.quality,k.toString()); assertNull(t.kg);
            } else {
                assertEquals("GOOD",t.quality,k.toString());
                number(rows.stream().map(Row::display).reduce(BigDecimal.ZERO,BigDecimal::add),t.kg,k.toString());
            }
        });
        assertTrue(totals.isEmpty(),"多余的设备总力 "+totals);
    }

    private static void number(BigDecimal expected,BigDecimal actual,String evidence) {
        assertNotNull(actual,evidence);
        assertEquals(expected.stripTrailingZeros(),actual.stripTrailingZeros(),evidence);
    }

    private static void assertPages(ServletWebServerApplicationContext app,Commit c) throws Exception {
        var token=app.getBean(JwtTokenProvider.class).generateToken(USER,"NORMAL");
        var mapper=app.getBean(ObjectMapper.class);
        var client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();
        String url="http://127.0.0.1:"+app.getWebServer().getPort()+"/api/command-center/data-management/";
        var remaining=c.rows.stream().collect(Collectors.toMap(r->"sample-"+r.id,r->r));
        Instant from=c.rows.stream().map(Row::at).min(Comparator.naturalOrder()).orElseThrow().minusSeconds(1);
        Instant to=c.rows.stream().map(Row::at).max(Comparator.naturalOrder()).orElseThrow().plusSeconds(1);
        int pages=(remaining.size()+11)/12;
        for (int page=1;page<=pages;page++) {
            var data=get(client,mapper,token,url+"force-readings?systemCode="+SITE+"&fromAt="+from+"&toAt="+to+"&page="+page);
            assertEquals(c.rows.size(),data.required("total").asInt(),"HTTP 明细总数");
            for (var entry:data.required("entries")) {
                var r=remaining.remove(entry.required("rowKey").asText());
                assertNotNull(r,"HTTP 行身份缺失或重复 "+entry);
                number((r.grid==null?r.height:r.grid).setScale(2,RoundingMode.HALF_UP),entry.required("heightM").decimalValue(),entry.toString());
                number(r.display.movePointLeft(3).setScale(2,RoundingMode.HALF_UP),entry.required("forceT").decimalValue(),entry.toString());
                if (r.speed==null) assertTrue(entry.path("speedMPerMinute").isNull() || !entry.has("speedMPerMinute"),entry.toString());
                else number(r.speed.setScale(1,RoundingMode.HALF_UP),entry.required("speedMPerMinute").decimalValue(),entry.toString());
            }
        }
        assertTrue(remaining.isEmpty(),"HTTP 明细漏行 "+remaining.keySet());
        var expected=c.rows.stream().filter(r->r.selected!=null).collect(Collectors.toMap(r->Long.toString(r.id),r->r));
        String base=url+"force-series?systemCode="+SITE+"&operationMode=AUTO&recordCode="+c.runs.get(0).key;
        var cursors=new HashSet<String>(); String request=base;
        while (true) {
            var data=get(client,mapper,token,request);
            assertEquals("kg",data.required("forceUnit").asText());
            for (var series:data.required("series")) for (var point:series.required("points")) {
                var row=expected.remove(point.required("id").asText());
                assertNotNull(row,"曲线出现非代表点或重复点 "+point);
                number(row.selected,point.required("heightM").decimalValue(),point.toString());
                number(row.display,point.required("displayValue").decimalValue(),point.toString());
            }
            if (data.required("complete").asBoolean()) break;
            String cursor=data.required("nextCursor").asText(); assertTrue(cursors.add(cursor),"曲线分页游标重复");
            request=base+"&cursor="+java.net.URLEncoder.encode(cursor,java.nio.charset.StandardCharsets.UTF_8);
        }
        assertTrue(expected.isEmpty(),"HTTP 曲线缺少代表点 "+expected.keySet());
    }
    private static JsonNode get(HttpClient client,ObjectMapper mapper,String token,String url) throws Exception {
        var response=client.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(8))
                .header("Authorization","Bearer "+token).GET().build(),HttpResponse.BodyHandlers.ofString());
        assertEquals(200,response.statusCode(),"HTTP "+url+" "+response.body());
        return mapper.readTree(response.body()).required("data");
    }
}
