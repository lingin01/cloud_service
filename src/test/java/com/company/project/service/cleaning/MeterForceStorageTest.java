package com.company.project.service.cleaning;

import com.company.project.domain.bo.telemetry.SharedHeightSelection;

import com.company.project.config.PageAccessProperties;
import com.company.project.config.PlcAccessProperties;
import com.company.project.domain.bo.ForceDisplaySettings;
import com.company.project.domain.bo.OperationMode;
import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.plc.PlcAcquisition;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.PlcReadGroup;
import com.company.project.domain.bo.telemetry.RunHistoryBo;
import com.company.project.domain.bo.telemetry.RunHistoryBo.AppliedForceSpeed;
import com.company.project.domain.bo.telemetry.RunHistoryBo.DetailMotion;
import com.company.project.domain.bo.telemetry.RunHistoryBo.DetailSpeedBasis;
import com.company.project.domain.bo.telemetry.RunHistoryBo.SavedFrame;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Write;
import com.company.project.info.buffer.cleaning.DurableHistoryInbox;
import com.company.project.info.buffer.plc.PlcMessageBuffer;
import com.company.project.repository.cleaning.JdbcRuntimeHistoryDao;
import com.company.project.repository.cleaning.RuntimeHistoryDao;
import com.company.project.repository.device.PageSystemRegistry;
import com.company.project.service.statistics.CleaningStatisticsServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class MeterForceStorageTest extends HistorySpoolTestSupport {
    private static final List<String> ASCENT = List.of("1.08", "1.16", "1.25", "1.33", "1.42", "1.50",
            "1.58", "1.67", "1.75", "1.83", "1.92", "2.00");
    private static final List<String> DESCENT = List.of("1.86", "1.71", "1.57", "1.43", "1.29", "1.14", "1.00");
    private static final long MAPPING_VERSION = 3;
    private static final long POLICY_VERSION = 1;
    private static final String WINCH = "W1";
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    @TempDir Path temporary;
    private final List<ForceDetailSpool> journals = new java.util.ArrayList<>();

    private ForceDetailSpool spool(String name) {
        // 行程文件独立于临时数据库，在关闭写入句柄后按 Windows 目录释放规则清理。
        var spool = new ForceDetailSpool(mapper, directory.resolve(name).toString());
        spool.travelGzip = true;
        journals.add(spool);
        return spool;
    }

    @org.junit.jupiter.api.AfterEach
    void closeJournalsBeforeTempDirectoryCleanup() throws java.io.IOException {
        for (var spool : journals) spool.closeTravel();
    }

    @Test
    void manualMaintenanceStatusStoresBothDirectionsAndStops() {
        var writes = simulate("test-manual", OperationMode.MANUAL, Instant.parse("2026-11-23T03:00:00Z"));
        assertTrue(writes.stream().allMatch(write -> write.run() == null));
        assertFrames(writes, 7);
        assertTrue(frames(writes).stream().allMatch(frame -> frame.selections().isEmpty()));
    }

    @Test
    void automaticRunStoresAscentAndSelectsTwoHalfMeterRepresentatives() {
        var writes = simulate("test-auto", OperationMode.AUTO, Instant.parse("2026-11-23T04:00:00Z"));
        assertEquals(1, writes.size(), "自动轮完成后一次提交");
        var run = assertNotNullRun(writes.get(0));
        assertEquals("NORMAL_COMPLETED", run.result());
        assertEquals(RunHistoryBo.DETAIL_RULE, run.configuration().get("detailRuleVersion"));
        assertFrames(writes, 0);
        var representatives = frames(writes).stream().filter(frame -> frame.selections().containsKey(1)).toList();
        assertEquals(List.of(n("1.5"), n("2.0")), representatives.stream()
                .map(frame -> frame.selections().get(1).plotHeight().setScale(1)).toList());
        assertTrue(representatives.stream().allMatch(frame -> frame.detailPoints().get(1).motion() == DetailMotion.UP));
    }

    @Test
    void movingPointKeepsOnlyCausalAppliedSpeedInBothModes() {
        for (var mode : List.of(OperationMode.MANUAL, OperationMode.AUTO)) {
            var start = Instant.parse("2026-11-24T02:00:00Z");
            var setting = new AppliedForceSpeed(n("3"), start.plusSeconds(3), MAPPING_VERSION, POLICY_VERSION);
            var accepted = frames(simulate("fallback", mode, start, setting)).stream()
                    .map(frame -> frame.detailPoints().get(1))
                    .filter(point -> point.speedBasis() == DetailSpeedBasis.APPLIED_SETTING).toList();
            assertEquals(1, accepted.size(), mode.name());
            assertEquals(setting, accepted.get(0).appliedSpeed());
            assertEquals(0, n("3").compareTo(accepted.get(0).speed()));
            assertEquals(DetailMotion.UP, accepted.get(0).motion());

            var later = new AppliedForceSpeed(n("3"), start.plusSeconds(5), MAPPING_VERSION, POLICY_VERSION);
            assertTrue(frames(simulate("future", mode, start, later)).stream()
                    .noneMatch(frame -> frame.detailPoints().get(1).speedBasis() == DetailSpeedBasis.APPLIED_SETTING), mode.name());
        }
    }

    @Test
    void commonCurveRequiresEightMeasuredRopesAndOneUpwardBatch() throws Exception {
        var archive=simulate("shared",OperationMode.AUTO,Instant.parse("2026-11-30T01:00:00Z"),null,true)
                .stream().filter(w->w.run()!=null && RunHistoryBo.ASCENT_ARCHIVED.equals(w.run().endReason())).findFirst().orElseThrow();
        com.fasterxml.jackson.databind.node.ObjectNode record=mapper.valueToTree(archive.run());
        var config=record.withObject("/configuration");
        config.put("sharedHeightRule","COMMON_UP_V1");
        var keys=config.putArray("representativeRopeKeys");
        for (int i=1;i<=8;i++) keys.add("R"+i);
        var run=mapper.treeToValue(record,RunHistoryBo.Run.class);
        var frame=archive.additionalFrames().stream().filter(f->f.detailPoints().values().stream()
                .anyMatch(d->d.motion()==DetailMotion.UP)).findFirst().orElseThrow();
        com.fasterxml.jackson.databind.node.ObjectNode node=mapper.valueToTree(frame);
        node.put("recordCode",run.recordCode());
        node.withObject("/raw/acquisition").putArray("readGroups").add("HEIGHT_SPEED").add("SENSOR_FORCE");
        var ropes=node.withObject("/sample").putArray("ropes");
        for(int i=1;i<=8;i++) ropes.addObject().put("ropeId","R"+i).put("sensorId","R"+i)
                .put("winchId","W"+((i+1)/2)).put("valid",true).put("tension",100+i).put("displayTensionKg",10+i);
        var good=mapper.treeToValue(node,SavedFrame.class);
        var points=sharedPoints(run,good);
        assertEquals(1,points.size());
        assertEquals(0,n("116").compareTo(points.get(0).total()));
        assertEquals(8,points.get(0).ropes().size());
        ropes.remove(0);
        assertTrue(sharedPoints(run,mapper.treeToValue(node,SavedFrame.class)).isEmpty());
        node.withObject("/raw/acquisition").putArray("readGroups").add("SENSOR_FORCE");
        node.withObject("/sample").set("ropes",mapper.valueToTree(good.sample().ropes()));
        assertTrue(sharedPoints(run,mapper.treeToValue(node,SavedFrame.class)).isEmpty());
    }

    // 验证已冻结的八绳结果能随旧格式的单动力测试轮次一起提交，且严格同步结果不会重复计入。
    private Write withSharedSnapshot(Write w) throws Exception {
        var ropes=new java.util.TreeMap<String,BigDecimal>();
        for(int i=1;i<=8;i++) ropes.put("S"+i,n("100"));
        var point=new SharedHeightSelection.Point(n("1.5"),n("1.49"),1,"test",4,w.run().startedAt(),ropes,n("800"));
        com.fasterxml.jackson.databind.node.ObjectNode node=mapper.valueToTree(w.run());
        var cfg=node.withObject("/configuration");
        cfg.put("sharedHeightRule",SharedHeightSelection.RULE);
        cfg.set("representativeRopeKeys",mapper.valueToTree(ropes.keySet()));
        cfg.set("sharedHeightPoints",mapper.valueToTree(List.of(point)));
        // 同一个测试轮次同时提供 800 kg 的代表点与 1000 kg 的整轮合力，避免两种来源混用。
        node.withObject("/measures").set("SYSTEM/DISPLAY_ROPE_TOTAL",mapper.valueToTree(
                new RunHistoryBo.Measure(n("2000"),2,n("950"),n("1050"),
                        w.run().startedAt(),w.run().observedThrough(),null,null)));
        return new Write(w.captureId(),w.deviceId(),w.sequence(),w.observedAt(),w.latest(),
                mapper.treeToValue(node,RunHistoryBo.Run.class),w.frame(),w.events(),w.command(),w.commandStatus(),
                w.transportAcknowledgement(),w.additionalFrames(),w.manualWork(),w.roundEvidence(),w.measuredHeights());
    }

    private static List<SharedHeightSelection.Point> sharedPoints(RunHistoryBo.Run run,SavedFrame frame) {
        var curve=new SharedHeightCurve();
        curve.accept(run.configuration(),frame.raw(),frame.sample());
        return curve.selected();
    }

    @Test void reportSeesTopOnlyBetweenArrivalAndDescentAndBottomOnlyAfterConclusion() {
        var tracker=new RunHistoryTracker();
        tracker.setDetailSpool(spool("report-top"));
        tracker.enableIndependentAutoDetail();
        var start=Instant.parse("2026-11-30T00:00:00Z");
        var input=new SimulatedInput("report",OperationMode.AUTO,start,tracker);
        input.sample("1.00","STOP",false);
        input.sample("1.00","STOP",false);
        assertFalse(tracker.reportRound("report",start.plusSeconds(2)).active());
        ASCENT.forEach(height->input.sample(height,"UP",true));
        var arrival=start.plusSeconds(2*input.sequence);
        input.sample("2.00","STOP",true);
        input.sample("2.00","STOP",true);
        var top=tracker.reportRound("report",arrival.plusSeconds(2));
        assertNotNull(top);
        assertTrue(top.active());
        assertEquals(arrival,top.arrived());
        assertNull(tracker.reportRound("report",arrival.plusSeconds(7)));
        DESCENT.forEach(height->input.sample(height,"DOWN",true));
        assertNull(tracker.reportRound("report",start.plusSeconds(2*(input.sequence-1))));
        input.sample("1.00","STOP",false);
        input.sample("1.00","STOP",false);
        assertFalse(tracker.reportRound("report",start.plusSeconds(2*(input.sequence-1))).active());
    }

    @Test
    void ascentArchiveCarriesMeasuredRopeRepresentativesBeforeDescentFinishes() {
        var writes = simulate("ascent-curve", OperationMode.AUTO, Instant.parse("2026-11-30T01:00:00Z"), null, true);
        var archive = writes.stream().filter(write -> write.run() != null
                && RunHistoryBo.ASCENT_ARCHIVED.equals(write.run().endReason())).findFirst().orElseThrow();
        assertTrue(archive.additionalFrames().stream().anyMatch(frame -> {
            var selection = frame.selections().get(1);
            return selection != null && selection.heightNode() && selection.includes("ROPE1")
                    && frame.detailPoints().get(1).motion() == DetailMotion.UP;
        }));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "METER_IT_MYSQLD", matches = ".+")
    void commitsIndependentRowsInMySqlAndOnlyLinksThemAtConclusion() throws Exception {
        try (var mysql=new MeterTestDatabase(temporary)) {
            var jdbc=mysql.db;
            // The complete ascent, replay and final settlement must work without the retired table.
            jdbc.execute("RENAME TABLE field_behavior_log TO retired_behavior_fixture");
            var migrations=Path.of("docs/database/migrations");
            var dates=java.nio.file.Files.readString(migrations.resolve("V20261125__force_collection_days.sql"));
            jdbc.execute(dates.substring(0,dates.indexOf("-- Direct SQL maintenance")));
            jdbc.execute(java.nio.file.Files.readString(migrations.resolve("V20261127_02__independent_force_detail.sql")));
            jdbc.execute(java.nio.file.Files.readString(migrations.resolve("V20261127_03__allow_manual_detail_missing_speed.sql")));
            jdbc.execute(java.nio.file.Files.readString(migrations.resolve("V20261128__confirmed_motion_stop.sql")));
            String source="independent-test-plc";
            long site=createTopology(jdbc,"independent-test",source);
            var named=new NamedParameterJdbcTemplate(jdbc);
            var dao=new JdbcRuntimeHistoryDao(named,mapper,new PageAccessProperties(),"UTC",temporary.resolve("owner").toString());
            var query=new com.company.project.repository.cleaning.ForceDataQueries(named,mapper).management();
            var txn=new TransactionTemplate(new DataSourceTransactionManager(mysql.reader));
            Instant start=Instant.parse("2026-11-26T15:59:53Z");
            var all=simulate(source,OperationMode.AUTO,start,null,true);
            var archive=withSharedSnapshot(all.stream().filter(write->write.run()!=null && "ASCENT_ARCHIVED".equals(write.run().endReason()))
                    .findFirst().orElseThrow());
            var closure=withSharedSnapshot(all.stream().filter(write->write.run()!=null && "TRAVEL_COMPLETED".equals(write.run().endReason()))
                    .findFirst().orElseThrow());
            var independent=all.stream().filter(write->write.run()==null).toList();
            assertFalse(independent.isEmpty());
            assertThrows(IllegalStateException.class,()->txn.executeWithoutResult(status->dao.commitDetailWrite(closure)));
            assertEquals(0L,count(jdbc,"SELECT COUNT(*) FROM run_record WHERE system_id=?",site));

            independent.forEach(write->txn.executeWithoutResult(status->dao.commitDetailWrite(write)));
            var ids=jdbc.queryForList("SELECT id FROM component_sample WHERE system_id=? AND run_id IS NULL ORDER BY id",Long.class,site);
            assertFalse(ids.isEmpty());
            var filter=new com.company.project.repository.cleaning.ForceManagementData.Filter(start.minusSeconds(10),start.plusSeconds(100),null,null,null);
            assertEquals(ids.size(),query.rows(source,filter,false,null,0,200,true).total());
            var firstPage=query.rows(source,filter,false,null,0,100,true).entries();
            assertTrue(firstPage.size()>10);
            assertEquals(firstPage.subList(3,10),query.rows(source,filter,false,null,3,7,true).entries(),
                    "深页与首屏必须保持相同批次、同毫秒顺序和高度证据");
            assertEquals(2,count(jdbc,"SELECT COUNT(*) FROM force_collection_day WHERE system_id=? AND list_kind='FORCE_READINGS'",site));

            txn.executeWithoutResult(status->dao.commitDetailWrite(archive));
            long sameRun=jdbc.queryForObject("SELECT id FROM run_record WHERE system_id=? AND end_reason='ASCENT_ARCHIVED'",Long.class,site);
            assertEquals(1L,count(jdbc,"SELECT COUNT(*) FROM run_record WHERE system_id=? AND state='RUNNING' AND result IS NULL AND ended_at IS NULL AND duration_ms IS NULL",site));
            assertNull(dao.run(source,archive.run().recordCode()).orElseThrow().motionDurationSeconds());
            // 到顶暂存允许查看单轮，但此时的报表不应计入这轮的次数、测量值或代表点。
            assertTrue(dao.periodRuns("independent-test",start.minusSeconds(10),start.plusSeconds(100)).isEmpty());
            assertTrue(dao.measuredRuns("independent-test",start.minusSeconds(10),start.plusSeconds(100)).isEmpty());
            try (var frames=dao.periodFrames("independent-test",start.minusSeconds(10),start.plusSeconds(100))) {
                assertTrue(frames.findAny().isEmpty());
            }
            assertEquals(1,dao.historyRuns(source,start.minusSeconds(10),start.plusSeconds(100),null,"ALL",true,0,10).entries().size());
            assertTrue(dao.historyRuns(source,start.minusSeconds(10),start.plusSeconds(100),"COMPLETED","ALL",true,0,10).entries().isEmpty());
            assertEquals(1,dao.savedRepresentativeTotals(source,archive.run().recordCode()).size());
            var archivedRun=dao.run(source,archive.run().recordCode()).orElseThrow();
            assertEquals(0,n("800").compareTo(archivedRun.measures().get("SYSTEM/SAVED_05M_ROPE_TOTAL").sum()));
            assertEquals(0,n("1000").compareTo(archivedRun.displayedTotal().average()));
            assertFalse(dao.overviewFrames(source,List.of(archive.run().recordCode()),1,true)
                    .getOrDefault(archive.run().recordCode(),List.of()).isEmpty(),
                    "上行到顶提交后，详情应能读取一号动力的半米代表点");
            txn.executeWithoutResult(status->dao.commitDetailWrite(closure));
            txn.executeWithoutResult(status->dao.commitDetailWrite(closure));
            txn.executeWithoutResult(status->dao.commitDetailWrite(archive));
            assertEquals(sameRun,jdbc.queryForObject("SELECT id FROM run_record WHERE system_id=? AND end_reason='TRAVEL_COMPLETED'",Long.class,site).longValue());
            assertEquals(1,dao.periodRuns("independent-test",start.minusSeconds(10),start.plusSeconds(100)).size());
            assertEquals(1,dao.measuredRuns("independent-test",start.minusSeconds(10),start.plusSeconds(100)).size());
            independent.forEach(write->txn.executeWithoutResult(status->dao.commitDetailWrite(write)));
            assertEquals(ids,jdbc.queryForList("SELECT id FROM component_sample WHERE system_id=? ORDER BY id",Long.class,site));
            assertEquals(1L,count(jdbc,"SELECT COUNT(*) FROM run_record WHERE system_id=? AND runtime_pending_owner IS NULL",site));
            var representatives=jdbc.queryForList("SELECT source_sample_id FROM run_force_representative",Long.class);
            assertFalse(representatives.isEmpty());
            assertTrue(ids.containsAll(representatives));
            assertFalse(dao.selectedFrames(source,closure.run().recordCode(),0,20,1).isEmpty());
            var fullRun=dao.run(source,closure.run().recordCode()).orElseThrow();
            var summary=dao.comparisonRun(source,fullRun.recordCode()).orElseThrow();
            assertEquals(summary,dao.comparisonRun(source,fullRun.runNo()).orElseThrow());
            assertEquals(summary,dao.comparisonRun(source,"RUN-ARCHIVE-"+fullRun.runNo()).orElseThrow());
            assertTrue(dao.comparisonRun("other-source",fullRun.recordCode()).isEmpty());
            assertTrue(dao.comparisonRun("other-source",fullRun.runNo()).isEmpty());
            assertEquals(fullRun.displayedTotal(),summary.displayedTotal());
            assertEquals(com.company.project.domain.bo.telemetry.HistoryTimingDisplay.from(fullRun),
                    com.company.project.domain.bo.telemetry.HistoryTimingDisplay.from(summary));
            assertNull(summary.archivedElapsedMs());
            var plotted=dao.comparisonPoints(source,fullRun.recordCode(),15);
            assertEquals(representatives.size(),plotted.size());
            assertTrue(plotted.stream().allMatch(p->p.kilograms()!=null && p.height()!=null && p.sampleKey()!=null));
            assertTrue(dao.comparisonPoints(source,fullRun.recordCode(),1).stream().allMatch(p->p.winchId().equals("W1")));
            for(int bitMask=1;bitMask<=7;bitMask++){
                int selected=bitMask;
                var expected=plotted.stream().filter(p->p.winchId().equals("W1"))
                        .filter(p->(selected & switch(p.source()){
                            case "ROPE1" -> 1; case "ROPE2" -> 2; case "SERVO" -> 4;
                            default -> throw new AssertionError(p.source());
                        })!=0).toList();
                assertEquals(expected,dao.comparisonPoints(source,fullRun.recordCode(),1,selected));
            }
            txn.executeWithoutResult(status -> {
                status.setRollbackOnly();
                // 未入选 rep 的上行坏点也要触发整轮兼容读取。普通明细的坏点不改变曲线。
                long extra=jdbc.queryForObject("""
                        SELECT p.id FROM component_sample p
                        LEFT JOIN run_force_representative rep ON rep.source_sample_id=p.id
                        WHERE p.run_id=? AND p.direction='UP' AND rep.source_sample_id IS NULL LIMIT 1
                        """,Long.class,sameRun);
                jdbc.update("""
                        UPDATE component_sample SET detail_rule_version=NULL,quality='INVALID',
                            actual_value=NULL,display_value=NULL,selection_reason='FORCE_DETAIL' WHERE id=?
                        """,extra);
                assertEquals(plotted,dao.comparisonPoints(source,fullRun.recordCode(),15));
                jdbc.update("UPDATE component_sample SET selection_reason='HEIGHT_REPRESENTATIVE' WHERE id=?",extra);
                assertTrue(dao.comparisonPoints(source,fullRun.recordCode(),15).isEmpty());
                assertTrue(dao.comparisonPoints(source,fullRun.recordCode(),1,1).isEmpty());
            });
            txn.executeWithoutResult(status -> {
                status.setRollbackOnly();
                jdbc.update("""
                        UPDATE component_sample SET detail_rule_version=NULL
                        WHERE id=(SELECT MIN(source_sample_id) FROM run_force_representative WHERE run_id=?)
                        """,sameRun);
                assertTrue(dao.comparisonPoints(source,fullRun.recordCode(),15).isEmpty(),
                        "单个不合格代表点也不能返回部分曲线");
            });
            assertEquals(plotted,dao.comparisonPoints(source,fullRun.recordCode(),15));
            txn.executeWithoutResult(status -> {
                status.setRollbackOnly();
                // 补点沿用已选高度、时间和展示值。REFERENCE 行没有实测 V3 标记也应可读。
                long id=representatives.get(0);
                assertEquals(1,jdbc.update("""
                        UPDATE component_sample SET detail_rule_version=NULL,sample_origin='REFERENCE',
                            origin_snapshot=JSON_OBJECT('reason','PREVIOUS_IN_RUN')
                        WHERE id=? AND quality='GOOD'
                        """,id));
                assertEquals(plotted,dao.comparisonPoints(source,fullRun.recordCode(),15));
                jdbc.update("UPDATE component_sample SET sample_key=NULL WHERE id=?",id);
                var gap=dao.comparisonPoints(source,fullRun.recordCode(),15);
                assertEquals(plotted.size(),gap.size());
                assertEquals(1L,gap.stream().filter(point->point.sampleKey()==null).count());
                assertEquals(plotted.stream().map(point->point.kilograms()).toList(),
                        gap.stream().map(point->point.kilograms()).toList());
                for (String quality:List.of("INVALID","MISSING","STALE")) {
                    jdbc.update("UPDATE component_sample SET quality=?,actual_value=NULL,display_value=NULL WHERE id=?",quality,id);
                    assertTrue(dao.comparisonPoints(source,fullRun.recordCode(),15).isEmpty());
                }
            });
            txn.executeWithoutResult(status -> {
                // 模拟旧快照仅存零速。核定的速度优先，同批明细次之，真实的停稳零值不可被替换。
                status.setRollbackOnly();
                jdbc.update("""
                        UPDATE component_sample SET batch_snapshot=JSON_SET(JSON_REMOVE(batch_snapshot,'$.detailPoints'),
                          '$.sample.winches[0].speed',0,'$.sample.winches[0].speedValid',true)
                        WHERE run_id=? AND batch_anchor=1
                        """,sameRun);
                jdbc.update("UPDATE run_force_representative SET speed_mpm=5 WHERE run_id=?",sameRun);
                var restored=dao.selectedFrames(source,fullRun.recordCode(),0,100,1);
                assertFalse(restored.isEmpty());
                assertTrue(restored.stream().allMatch(f->n("5").compareTo(f.sample().winches().get(0).speed())==0));
                jdbc.update("UPDATE run_force_representative SET speed_mpm=0 WHERE run_id=?",sameRun);
                assertTrue(dao.selectedFrames(source,fullRun.recordCode(),0,100,1).stream()
                        .allMatch(f->f.sample().winches().get(0).speed().signum()==0));
                jdbc.update("UPDATE run_force_representative SET speed_mpm=NULL WHERE run_id=?",sameRun);
                jdbc.update("UPDATE component_sample SET speed_mpm=3 WHERE run_id=? AND direction='UP'",sameRun);
                assertTrue(dao.selectedFrames(source,fullRun.recordCode(),0,100,1).stream()
                        .allMatch(f->n("3").compareTo(f.sample().winches().get(0).speed())==0));
                jdbc.update("""
                        UPDATE run_record SET run_evidence=JSON_SET(run_evidence,'$.confirmedRunForces',
                            JSON_OBJECT('policy','STANDARD','fields',JSON_OBJECT('SYSTEM/ROPE_TOTAL',JSON_OBJECT('average',2840))))
                        WHERE id=?
                        """,sameRun);
                var detail=dao.comparisonRun(source,fullRun.recordCode()).orElseThrow();
                assertEquals(0,n("2840").compareTo(detail.displayedTotal().average()));
                assertEquals(detail.displayedTotal(),dao.run(source,fullRun.recordCode()).orElseThrow().displayedTotal());
                assertEquals(fullRun.measures(),detail.measures());
            });
            assertEquals(ids.size(),query.rows(source,filter,false,null,0,200,true).total());

            // 每批两路绳力和一路电机。独立落库、归属本轮、重放后都只能有两次停稳。
            assertEquals(List.of(2L,15L),jdbc.queryForList("""
                    SELECT DISTINCT sample_seq FROM component_sample
                    WHERE run_id=? AND direction='STOP' ORDER BY sample_seq
                    """,Long.class,sameRun));
            assertEquals(6L,count(jdbc,"SELECT COUNT(*) FROM component_sample WHERE run_id=? AND direction='STOP' AND speed_mpm=0",sameRun));
            assertEquals(0L,count(jdbc,"SELECT COUNT(*) FROM component_sample WHERE system_id=? AND sample_seq>15",site));
            for (boolean simple:List.of(true,false)) {
                var sheet=new ArrayList<com.company.project.repository.cleaning.ForceManagementData.SheetValue>();
                query.streamRunSheet(source,closure.run().recordCode(),1,simple,sheet::add);
                assertEquals(DetailMotion.BOTTOM_STOP,sheet.get(0).motion());
                assertEquals(DetailMotion.TOP_STOP,sheet.get(sheet.size()-1).motion());
                assertEquals(3,sheet.stream().filter(v->v.sequence()==2).count());
                assertEquals(3,sheet.stream().filter(v->v.sequence()==15).count());
                assertTrue(sheet.stream().anyMatch(v->v.motion()==DetailMotion.UP));
                for (int i=1;i<sheet.size();i++) assertFalse(sheet.get(i).time().isBefore(sheet.get(i-1).time()));
            }

            var original = closure.run();
            var settledAt = original.endedAt().plusSeconds(35);
            var completion = new com.company.project.domain.bo.telemetry.RoundEvidence.Observation(
                    "state-session", MAPPING_VERSION, 900, 0, original.endedAt(), 1);
            var evidence = new com.company.project.domain.bo.telemetry.RoundEvidence(original.recordCode(),original.startedAt(),
                    900,List.of(),completion,null,false,original.endedAt(),
                    new com.company.project.domain.bo.telemetry.RoundEvidence.Wait(List.of(
                            new com.company.project.domain.bo.telemetry.RoundEvidence.Interval(original.endedAt(),settledAt,"BETWEEN_RUNS")),
                            null,null,settledAt,false,"SETTLED",35L));
            var waitWrite = new Write("round-wait",source,900,settledAt,null,null,null,List.of(),null,null,false,List.of(),null,evidence);
            txn.executeWithoutResult(status->dao.save(waitWrite));
            txn.executeWithoutResult(status->dao.save(waitWrite));
            assertEquals(evidence,dao.run(source,original.recordCode()).orElseThrow().roundEvidence());
            assertEquals(1L,count(jdbc,"SELECT COUNT(*) FROM run_record WHERE system_id=?",site));

            var tracker=new RunHistoryTracker();
            tracker.setDetailSpool(spool("mid-ascent-evidence"));
            tracker.enableIndependentAutoDetail();
            var midAscent=new SimulatedInput(source,OperationMode.AUTO,start.plusSeconds(100),tracker);
            midAscent.config.setHeightMax(n("20"));
            List.of("8.18","8.28","8.40","8.50","8.60","8.70","8.80","8.90","9.00","9.10")
                    .forEach(height->midAscent.sample(height,"STOP",false));
            assertFalse(midAscent.writes.isEmpty());
            assertTrue(midAscent.writes.stream().noneMatch(write->write.run()!=null));
            midAscent.writes.forEach(write->txn.executeWithoutResult(status->dao.commitDetailWrite(write)));
            assertTrue(count(jdbc,"SELECT COUNT(*) FROM component_sample WHERE system_id=? AND run_id IS NULL AND context_height_m>=8 AND operation_mode=1",site)>0);
            assertEquals(1L,count(jdbc,"SELECT COUNT(*) FROM run_record WHERE system_id=?",site));
        }
    }

    static boolean hasMeterDatabase() {
        return System.getenv().getOrDefault("METER_IT_JDBC_URL","").matches("jdbc:mysql://.+/.+")
                || !System.getenv().getOrDefault("METER_IT_MYSQLD","").isBlank();
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIf("hasMeterDatabase")
    void writesAndReadsBackManualAndAutomaticInMySql() throws Exception {
        var url=System.getenv().getOrDefault("METER_IT_JDBC_URL","");
        if (url.matches("jdbc:mysql://.+/.+")) {
            verifyMeterDatabase(new DriverManagerDataSource(url,System.getenv("METER_IT_DB_USER"),System.getenv("METER_IT_DB_PASSWORD")));
        } else {
            try (var mysql=new MeterTestDatabase(temporary)) {
                verifyMeterDatabase(mysql.dataSource());
            }
        }
    }

    private void verifyMeterDatabase(DriverManagerDataSource dataSource) throws Exception {
        var jdbc = new JdbcTemplate(dataSource);
        String database = jdbc.queryForObject("SELECT DATABASE()", String.class);
        assertNotNull(database, "JDBC URL 须指定数据库名");
        assertEquals(4L, count(jdbc, """
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema=DATABASE() AND table_name='component_sample'
                AND column_name IN ('detail_rule_version','detail_height_m','motion_event','speed_basis')
                """), "请先应用 V20261123_02__meter_force_detail.sql");
        assertEquals(1L, count(jdbc, """
                SELECT COUNT(*) FROM information_schema.table_constraints
                WHERE table_schema=DATABASE() AND table_name='component_sample'
                AND constraint_name='ck_meter_force_detail' AND enforced='YES'
                """), "逐米留样的数据约束须启用");

        assertEquals(1L, count(jdbc, """
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema=DATABASE() AND table_name='run_force_representative'
                """), "请先应用 V20261124__force_detail_v2_and_representatives.sql");

        String site = "METER-IT-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT);
        String source = "PLC-" + site;
        Instant start = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(180);
        var manual = simulate(source, OperationMode.MANUAL, start);
        var automatic = simulate(source, OperationMode.AUTO, start.plusSeconds(75));
        var run = assertNotNullRun(automatic.get(0));
        boolean keep = Boolean.getBoolean("meter.it.keep");
        var transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        var dao = new JdbcRuntimeHistoryDao(new NamedParameterJdbcTemplate(jdbc), mapper, new PageAccessProperties(),
                "UTC", temporary.resolve("identity").toString());
        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("dao", dao);
        try (var inbox = new DurableHistoryInbox(temporary.resolve("inbox").toString(), mapper)) {
            beans.registerSingleton("inbox", inbox);
            try (var statistics = new CleaningStatisticsServiceImpl(beans.getBeanProvider(RuntimeHistoryDao.class),
                    beans.getBeanProvider(DurableHistoryInbox.class), new PlcMessageBuffer(),
                    new PageSystemRegistry(new PageAccessProperties()), temporary.resolve("exports").toString())) {
                transaction.executeWithoutResult(status -> {
                    long siteId = createTopology(jdbc, site, source);
                    writeThroughInbox(statistics, inbox, manual, automatic);
                    checkDatabase(jdbc, siteId, run.recordCode());
                    writeThroughInbox(statistics, inbox, manual, automatic);
                    checkDatabase(jdbc, siteId, run.recordCode());
                    assertEquals(List.of(n("1.5"), n("2.0")), dao.selectedFrames(source, run.recordCode(), 0, 10, 1).stream()
                            .map(frame -> frame.selections().get(1).plotHeight().setScale(1)).toList());
                    var violation=assertThrows(org.springframework.dao.DataAccessException.class, () -> jdbc.update("""
                            UPDATE component_sample SET speed_mpm=0 WHERE system_id=? AND motion_event='UP' LIMIT 1
                            """, siteId));
                    // MySQL 8 对 CHECK 返回 HY000，Spring 可能只能识别为通用 SQL 异常。
                    var sqlError=assertInstanceOf(java.sql.SQLException.class,violation.getMostSpecificCause());
                    assertEquals(3819,sqlError.getErrorCode());
                    assertTrue(sqlError.getMessage().contains("ck_meter_force_detail"));
                    report(jdbc, siteId);
                    if (!keep) status.setRollbackOnly();
                });
            }
        }
        assertEquals(keep ? 1L : 0L, count(jdbc, "SELECT COUNT(*) FROM site_system WHERE system_code=?", site));
        if (keep) {
            assertEquals(99L, count(jdbc, """
                    SELECT COUNT(*) FROM component_sample p JOIN site_system s ON s.id=p.system_id
                    WHERE s.system_code=? AND p.detail_rule_version=?
                    """, site, RunHistoryBo.DETAIL_RULE), "提交后应能从新的数据库事务读回");
        }
        System.out.printf("database=%s system=%s source=%s automaticRun=%s result=%s%n",
                database, site, source, run.recordCode(), keep ? "COMMITTED" : "ROLLED_BACK");
    }

    private static RunHistoryBo.Run assertNotNullRun(Write write) {
        assertNotNull(write.run(), "需生成已结束的自动轮");
        return write.run();
    }

    private static List<SavedFrame> frames(List<Write> writes) {
        return writes.stream().flatMap(write -> write.additionalFrames().stream()).toList();
    }

    private static void assertFrames(List<Write> writes, long downCount) {
        var saved = frames(writes);
        assertEquals(10, motions(saved, DetailMotion.UP));
        assertEquals(downCount, motions(saved, DetailMotion.DOWN));
        assertEquals(2, motions(saved, DetailMotion.BOTTOM_STOP));
        assertEquals(1, motions(saved, DetailMotion.TOP_STOP));
        assertTrue(saved.stream().allMatch(frame -> frame.detailPoints().keySet().equals(Set.of(1))));
        assertTrue(saved.stream().anyMatch(frame -> frame.detailPoints().get(1).speedBasis() == DetailSpeedBasis.HEIGHT_DELTA));
        assertTrue(saved.stream().allMatch(frame -> frame.detailPoints().get(1).sensors().equals(Set.of("S1", "S2"))
                && frame.detailPoints().get(1).servo()
                && n("403.8").compareTo(frame.sample().winches().get(0).torqueKg()) == 0));
    }

    private static long motions(List<SavedFrame> frames, DetailMotion motion) {
        return frames.stream().filter(frame -> frame.detailPoints().get(1).motion() == motion).count();
    }

    private List<Write> simulate(String source, OperationMode mode, Instant start) {
        return simulate(source, mode, start, null);
    }

    private List<Write> simulate(String source, OperationMode mode, Instant start, AppliedForceSpeed setting) {
        return simulate(source,mode,start,setting,false);
    }

    private List<Write> simulate(String source, OperationMode mode, Instant start, AppliedForceSpeed setting,boolean independent) {
        var tracker = new RunHistoryTracker();
        tracker.setDetailSpool(spool("evidence-" + mode));
        if (independent) tracker.enableIndependentAutoDetail();
        var input = new SimulatedInput(source, mode, start, tracker);
        input.setting = setting;
        input.sample("1.00", "STOP", false);
        input.sample("1.00", "STOP", false);
        ASCENT.forEach(height -> input.sample(height, "UP", true));
        input.sample("2.00", "STOP", true);
        input.sample("2.00", "STOP", true);
        DESCENT.forEach(height -> input.sample(height, "DOWN", true));
        input.sample("1.00", "STOP", false);
        input.sample("1.00", "STOP", false);
        if (mode == OperationMode.MANUAL) tracker.finishManualDetails(source, input.writes::add);
        return input.writes;
    }

    private SimulatedInput stopDuringAscent(String source, Instant start) {
        var tracker=new RunHistoryTracker();
        tracker.setDetailSpool(spool("stop-evidence"));
        tracker.enableIndependentAutoDetail();
        var input=new SimulatedInput(source,OperationMode.AUTO,start,tracker);
        input.config.setHeightMax(n("28"));
        input.sample("1.55","UP",true);
        input.sample("1.58","UP",true);
        input.sample("1.607458","STOP",false,true);
        input.sample("1.607458","STOP",false,true);
        return input;
    }

    @Test void confirmedZeroIsRetainedOnceAtItsMeasuredHeightWhenTheRetentionDeltaIsPositive() {
        Instant start=Instant.parse("2026-11-28T12:05:53Z");
        var input=stopDuringAscent("stop-unit",start);
        var stops=input.writes.stream().flatMap(write->write.additionalFrames().stream())
                .filter(frame->frame.detailPoints().get(1).speedBasis()==DetailSpeedBasis.CONFIRMED_STOP).toList();
        assertEquals(1,stops.size());
        assertEquals(start.plusSeconds(4),stops.get(0).sampledAt());
        var point=stops.get(0).detailPoints().get(1);
        assertEquals(DetailMotion.MOTION_STOP,point.motion());
        assertNull(point.gridHeight());
        assertEquals(0,n("1.607458").compareTo(point.height()));
        assertEquals(0,point.speed().signum());
    }

    @Test
    @EnabledIfEnvironmentVariable(named="METER_IT_MYSQLD",matches=".+")
    void confirmedStopIsZeroInMysqlAndInManagementRows() throws Exception {
        try (var mysql=new MeterTestDatabase(temporary)) {
            var migrations=Path.of("docs/database/migrations");
            var dates=java.nio.file.Files.readString(migrations.resolve("V20261125__force_collection_days.sql"));
            mysql.db.execute(dates.substring(0,dates.indexOf("-- Direct SQL maintenance")));
            mysql.db.execute(java.nio.file.Files.readString(migrations.resolve("V20261128__confirmed_motion_stop.sql")));
            String source="stop-test-plc";
            var site=createTopology(mysql.db,"stop-test",source);
            var jdbc=new NamedParameterJdbcTemplate(mysql.db);
            var dao=new JdbcRuntimeHistoryDao(jdbc,mapper,new PageAccessProperties(),"UTC",temporary.resolve("identity").toString());
            var tx=new TransactionTemplate(new DataSourceTransactionManager(mysql.reader));
            var start=Instant.parse("2026-11-28T12:05:53Z");
            var writes=stopDuringAscent(source,start).writes;
            for (int attempt=0;attempt<2;attempt++)
                writes.forEach(write->tx.executeWithoutResult(status->dao.commitDetailWrite(write)));
            assertEquals(3,count(mysql.db,"SELECT COUNT(*) FROM component_sample WHERE system_id=? AND motion_event='MOTION_STOP' AND speed_mpm=0 AND speed_basis='CONFIRMED_STOP'",site));
            var filter=new com.company.project.repository.cleaning.ForceManagementData.Filter(
                    start.plusSeconds(4),start.plusSeconds(5),null,null,null);
            var page=new com.company.project.repository.cleaning.ForceDataQueries(jdbc,mapper).management()
                    .rows(source,filter,false,null,0,12,true);
            assertEquals(3,page.total());
            assertEquals(3,page.entries().size());
            page.entries().forEach(row->assertEquals("0.0",row.speedMPerMinute().toPlainString()));
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named="METER_IT_MYSQLD",matches=".+")
    void confirmedFaultIsStoredAndOnlyHealthyRopeContributes() throws Exception {
        try (var mysql=new MeterTestDatabase(temporary)) {
            var paths=Path.of("docs/database/migrations");
            var dates=java.nio.file.Files.readString(paths.resolve("V20261125__force_collection_days.sql"));
            mysql.db.execute(dates.substring(0,dates.indexOf("-- Direct SQL maintenance")));
            try (var conn=mysql.reader.getConnection()) {
                org.springframework.jdbc.datasource.init.ScriptUtils.executeSqlScript(conn,
                        new org.springframework.core.io.support.EncodedResource(new org.springframework.core.io.FileSystemResource(
                                paths.resolve("V20261129__device_force_total_partial_and_invalid_readings.sql")), java.nio.charset.StandardCharsets.UTF_8));
            }
            String source="fault-fixture";
            long site=createTopology(mysql.db,"fault-site",source);
            var named=new NamedParameterJdbcTemplate(mysql.db);
            var dao=new JdbcRuntimeHistoryDao(named,mapper,new PageAccessProperties(),"UTC",temporary.resolve("fault-owner").toString());
            var tx=new TransactionTemplate(new DataSourceTransactionManager(mysql.reader));
            var input=new SimulatedInput(source,OperationMode.MANUAL,Instant.parse("2026-11-29T01:00:00Z"),new RunHistoryTracker());
            input.faultOnSecondRope=true;
            input.motorRegister=n("-3600");
            input.sample("1.0","STOP",false);
            input.sample("1.3","UP",false);
            input.sample("1.6","UP",false);
            input.sample("1.9","UP",false);
            input.sample("2.0","UP",false);
            input.sample("2.0","STOP",false);
            input.tracker.finishManualDetails(source,input.writes::add);
            assertFalse(input.writes.isEmpty());
            for (int pass=0;pass<2;pass++) input.writes.forEach(w->tx.executeWithoutResult(status->dao.commitDetailWrite(w)));
            long bad=count(mysql.db,"SELECT COUNT(*) FROM component_sample WHERE system_id=? AND point_key='S2' AND quality='INVALID' AND quality_reason='SENSOR_FAULT' AND actual_value IS NULL AND display_value=0",site);
            assertTrue(bad>0);
            long motors=count(mysql.db,"SELECT COUNT(*) FROM component_sample WHERE system_id=? AND metric_code='MOTOR_FORCE'",site);
            assertTrue(motors>0);
            assertEquals(motors,count(mysql.db,"SELECT COUNT(*) FROM component_sample WHERE system_id=? AND metric_code='MOTOR_FORCE' AND raw_value=-3600 AND signed_value=-36 AND actual_value=36",site));
            assertEquals(bad,count(mysql.db,"SELECT COUNT(*) FROM device_force_total WHERE system_id=? AND total_source='SENSOR_TOTAL' AND quality='PARTIAL' AND display_kg=520 AND actual_kg=520",site));
        }
    }

    private static final class SimulatedInput {
        private final String source;
        private final OperationMode mode;
        private final Instant start;
        private final RunHistoryTracker tracker;
        private final String session = UUID.randomUUID().toString();
        private final CleaningDeviceConverter converter = new CleaningDeviceConverter();
        private final ForceDisplayResolver display = new ForceDisplayResolver();
        private final PlcAccessProperties.Device config = new PlcAccessProperties.Device();
        private final ForceDisplaySettings forceSettings = new ForceDisplaySettings(POLICY_VERSION, n("40"), n("1300"),
                ForceDisplaySettings.UpperTrigger.ABOVE, ForceDisplaySettings.LowerPolicy.ACTUAL, null, null);
        private final List<Write> writes = new ArrayList<>();
        private boolean faultOnSecondRope;
        private BigDecimal motorRegister=n("40380");
        private long sequence;
        private BigDecimal lastHeight = n("1.00");
        private TelemetrySample previous;
        private AppliedForceSpeed setting;

        SimulatedInput(String source, OperationMode mode, Instant start, RunHistoryTracker tracker) {
            this.source = source;
            this.mode = mode;
            this.start = start;
            this.tracker = tracker;
            config.setConfigurationVersion(MAPPING_VERSION);
            config.setHeightMin(n("1.00"));
            config.setHeightMax(n("2.00"));
            config.setMotorForceDivisor(n("100"));
        }

        void sample(String height, String direction, boolean active) {
            sample(height,direction,active,false);
        }

        void sample(String height, String direction, boolean active, boolean confirmedStop) {
            Instant at = start.plusSeconds(2 * sequence++);
            var position = n(height);
            var points = new ArrayList<PlcDeviceSnapshotBo.Point>();
            points.add(point("operationMode", 1, null, null, "", BigDecimal.valueOf(mode.code()), at));
            points.add(point("systemState", 1, null, null, "", n(mode == OperationMode.MANUAL ? "3" : active ? "1" : "2"), at));
            points.add(point("automaticCycleActive", 1, null, null, "", active ? BigDecimal.ONE : BigDecimal.ZERO, at));
            points.add(point("winchUp", 1, WINCH, null, "", "UP".equals(direction) ? BigDecimal.ONE : BigDecimal.ZERO, at));
            points.add(point("winchDown", 1, WINCH, null, "", "DOWN".equals(direction) ? BigDecimal.ONE : BigDecimal.ZERO, at));
            points.add(point("winchHeight", 1, WINCH, null, "m", position, at));
            if (sequence != 4 || confirmedStop) points.add(point("winchSpeed", 1, WINCH, null, "m/min", confirmedStop || setting != null && sequence == 3
                    ? BigDecimal.ZERO : position.subtract(lastHeight).abs().multiply(n("30")), at));
            points.add(point("ropeTension", 1, WINCH, "S1", "kg", n("520"), at));
            if (faultOnSecondRope) {
                points.add(point("fault",1,null,null,"",BigDecimal.ONE,at));
                points.add(point("faultCode",1,null,null,"",n("29"),at));
            }
            points.add(point("ropeTension", 2, WINCH, "S2", "kg", n("480"), at));
            points.add(point("winchTorque", 1, WINCH, null, "kg", motorRegister, at));
            var acquisition = new PlcAcquisition(PlcAcquisition.Group.RUNTIME, session, POLICY_VERSION, null,
                    Set.of(PlcReadGroup.RUN_STATE, PlcReadGroup.SENSOR_FORCE, PlcReadGroup.MOTOR_FORCE, PlcReadGroup.HEIGHT_SPEED),
                    null, MAPPING_VERSION, Map.of(WINCH, Set.of("S1", "S2")));
            var raw = new PlcDeviceSnapshotBo(source, true, sequence, at, points, true, at, acquisition);
            var converted = converter.toRealtime(raw, previous, config, Map.of(), null);
            var sample = display.apply(raw, converted, previous, forceSettings);
            if (confirmedStop) {
                var zero = new TelemetrySample.DisplaySpeed(BigDecimal.ZERO,at,true,"CONFIRMED_STOP");
                sample=sample.withSpeedDisplay(new TelemetrySample.SpeedDisplay(zero,Map.of(WINCH,zero)));
            }
            tracker.accept(raw, sample, config, Map.of(), false, null, false, 0L, setting,
                    write -> { if (write.detailWork()) writes.add(write); });
            previous = sample;
            lastHeight = position;
        }

        private static PlcDeviceSnapshotBo.Point point(String field, int index, String winch, String sensor,
                String unit, BigDecimal value, Instant at) {
            return new PlcDeviceSnapshotBo.Point(field + index, field, index, sensor, sensor, winch, unit,
                    BigDecimal.ONE, value, true, value, at);
        }
    }

    private static long createTopology(JdbcTemplate jdbc, String site, String source) {
        Long actor = jdbc.queryForObject("SELECT MIN(id) FROM user_account", Long.class);
        if (actor == null) {
            jdbc.update("""
                    INSERT INTO user_account(username,display_name,role,password_hash,enabled)
                    VALUES(?, '拉力写库测试', 'NORMAL', 'disabled-test-fixture', 0)
                    """, site);
            actor = jdbc.queryForObject("SELECT id FROM user_account WHERE username=?", Long.class, site);
        }
        jdbc.update("INSERT INTO site_system(system_code,system_name,runtime_key,enabled) VALUES(?,?,?,0)",
                site, "拉力写库测试 " + site, site);
        long siteId = jdbc.queryForObject("SELECT id FROM site_system WHERE system_code=?", Long.class, site);
        jdbc.update("""
                INSERT INTO data_source(system_id,source_code,source_name,source_kind,protocol,enabled)
                VALUES(?,?,'模拟来源','PLC','MODBUS_TCP',0)
                """, siteId, source);
        for (long version : List.of(POLICY_VERSION, MAPPING_VERSION)) {
            jdbc.update("""
                    INSERT INTO system_config_version(system_id,version_no,status,config_json,created_by,published_by,published_at)
                    VALUES(?,?,'PUBLISHED',JSON_OBJECT(),?,?,UTC_TIMESTAMP(3))
                    """, siteId, version, actor, actor);
        }
        for (String winch : List.of(WINCH, "W2")) {
            jdbc.update("""
                    INSERT INTO power_device(system_id,device_code,runtime_key,device_name,slot_no,enabled)
                    VALUES(?,?,?,?,?,1)
                    """, siteId, winch, winch, "测试动力 " + winch, WINCH.equals(winch) ? 1 : 2);
            long device = jdbc.queryForObject("SELECT id FROM power_device WHERE system_id=? AND runtime_key=?",
                    Long.class, siteId, winch);
            jdbc.update("""
                    INSERT INTO device_component(device_id,component_type,slot_no,component_code,runtime_key,component_name,enabled)
                    VALUES(?,'TENSION_SENSOR',1,'S1','S1','钢绳1',1),
                          (?,'TENSION_SENSOR',2,'S2','S2','钢绳2',1),
                          (?,'DRIVE_MOTOR',1,'M1','M1','伺服',1)
                    """, device, device, device);
        }
        return siteId;
    }

    private static void writeThroughInbox(CleaningStatisticsServiceImpl statistics, DurableHistoryInbox inbox,
            List<Write> manual, List<Write> automatic) {
        manual.forEach(statistics::acceptRuntimeWrite);
        automatic.forEach(statistics::acceptRuntimeWrite);
        assertEquals(manual.size() + automatic.size(), inbox.pendingCount());
        statistics.runAuditCycle();
        assertEquals(0, inbox.pendingCount(), "所有测试批次应完成数据库事务并确认待写文件");
    }

    private static void checkDatabase(JdbcTemplate jdbc, long site, String recordKey) {
        assertEquals(1L, count(jdbc, """
                SELECT COUNT(*) FROM run_record WHERE system_id=? AND record_key=?
                AND state='ENDED' AND operation_mode=1 AND runtime_pending_owner IS NULL
                """, site, recordKey));
        assertEquals(60L, count(jdbc, """
                SELECT COUNT(*) FROM component_sample WHERE system_id=? AND operation_mode=0 AND run_id IS NULL
                """, site));
        assertEquals(39L, count(jdbc, """
                SELECT COUNT(*) FROM component_sample p JOIN run_record r ON r.id=p.run_id
                WHERE p.system_id=? AND p.operation_mode=1 AND r.record_key=?
                """, site, recordKey));
        assertEquals(2L, count(jdbc, """
                SELECT COUNT(DISTINCT selected_height_m) FROM component_sample
                WHERE system_id=? AND operation_mode=1 AND motion_event='UP'
                """, site));
        assertEquals(6L, count(jdbc, """
                SELECT COUNT(*) FROM run_force_representative rep
                JOIN component_sample p ON p.id=rep.source_sample_id JOIN run_record r ON r.id=rep.run_id
                WHERE r.record_key=? AND p.system_id=? AND p.run_id=r.id AND p.device_id=rep.device_id
                  AND p.component_id=rep.component_id AND p.motion_event='UP' AND p.sample_origin='MEASURED'
                  AND p.context_height_m=rep.actual_height_m AND p.selected_height_m=rep.representative_height_m
                  AND p.speed_mpm=rep.speed_mpm AND p.display_value=rep.display_kg AND p.sampled_at=rep.sampled_at
                """, recordKey, site));
        assertEquals(33L, count(jdbc, """
                SELECT COUNT(*) FROM component_sample WHERE system_id=? AND batch_anchor=1 AND batch_snapshot IS NOT NULL
                """, site));
        assertEquals(33L, count(jdbc, """
                SELECT COUNT(*) FROM component_sample WHERE system_id=? AND metric_code='MOTOR_FORCE'
                AND raw_value=40380 AND actual_value=403.8 AND display_value=403.8
                """, site));
        assertEquals(66L, count(jdbc, """
                SELECT COUNT(*) FROM device_force_total WHERE system_id=? AND quality='GOOD'
                AND ((total_source='SENSOR_TOTAL' AND display_kg=1000)
                     OR (total_source='SERVO_TOTAL' AND display_kg=403.8))
                """, site));
        assertEquals(2L, count(jdbc, """
                SELECT COUNT(DISTINCT p.source_session) FROM component_sample p
                JOIN system_config_version v ON v.id=p.config_version_id
                WHERE p.system_id=? AND v.version_no=? AND p.speed_basis='HEIGHT_DELTA' AND p.speed_mpm=2.4
                """, site, MAPPING_VERSION));
        assertEquals(0L, count(jdbc, """
                SELECT COUNT(*) FROM component_sample p JOIN power_device d ON d.id=p.device_id
                WHERE p.system_id=? AND (
                    d.runtime_key<>'W1' OR p.detail_rule_version IS NULL OR p.detail_rule_version<>?
                    OR p.context_height_m IS NULL OR p.speed_mpm IS NULL
                    OR (p.operation_mode=1 AND p.motion_event='DOWN')
                    OR (p.operation_mode=0 AND p.selected_height_m IS NOT NULL)
                    OR (p.motion_event IN ('TOP_STOP','BOTTOM_STOP') AND p.speed_mpm<>0)
                )
                """, site, RunHistoryBo.DETAIL_RULE));
        assertEquals(Map.of("0/UP", 10L, "0/DOWN", 7L, "0/BOTTOM_STOP", 2L, "0/TOP_STOP", 1L,
                        "1/UP", 10L, "1/BOTTOM_STOP", 2L, "1/TOP_STOP", 1L),
                countByPhase(jdbc, site));
    }

    private static Map<String, Long> countByPhase(JdbcTemplate jdbc, long site) {
        return jdbc.query("""
                SELECT CONCAT(operation_mode,'/',motion_event) phase,COUNT(DISTINCT source_session,sample_seq) points
                FROM component_sample WHERE system_id=?
                GROUP BY operation_mode,motion_event ORDER BY operation_mode,motion_event
                """, result -> {
            var counts = new LinkedHashMap<String, Long>();
            while (result.next()) counts.put(result.getString("phase"), result.getLong("points"));
            return counts;
        }, site);
    }

    private static void report(JdbcTemplate jdbc, long site) {
        System.out.println("mode/phase -> batches: " + countByPhase(jdbc, site));
        System.out.println("0=MANUAL, 1=AUTO; actual_height/grid/representative are in meters; speed is m/min; force is kg");
        jdbc.query("""
                SELECT operation_mode,motion_event,raw_value,actual_value,context_height_m,detail_height_m,
                       selected_height_m,speed_mpm,speed_basis
                FROM component_sample WHERE system_id=? AND metric_code='MOTOR_FORCE'
                ORDER BY operation_mode,sampled_at,sample_seq
                """, result -> {
            System.out.printf("%d %-11s raw=%s kg=%s actual_height=%s grid=%s representative=%s speed=%s %s%n",
                    result.getInt(1), result.getString(2), result.getBigDecimal(3), result.getBigDecimal(4),
                    result.getBigDecimal(5), result.getBigDecimal(6), result.getBigDecimal(7), result.getBigDecimal(8),
                    result.getString(9));
        }, site);
    }

    private static long count(JdbcTemplate jdbc, String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    private static BigDecimal n(String value) {
        return new BigDecimal(value);
    }
}
