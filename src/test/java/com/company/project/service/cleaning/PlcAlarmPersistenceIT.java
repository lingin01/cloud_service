package com.company.project.service.cleaning;

import com.company.project.config.PageAccessProperties;
import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.telemetry.RunHistoryBo.*;
import com.company.project.info.buffer.cleaning.DurableHistoryInbox;
import com.company.project.repository.cleaning.JdbcRuntimeHistoryDao;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** 只在验证脚本创建的自有临时MySQL中写入，不使用本机业务数据库或PLC。 */
@EnabledIfSystemProperty(named="runtime.it.url",matches="jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/fresh_db\\?.*")
class PlcAlarmPersistenceIT {
    @TempDir Path temporary;
    @Test void journalDatabaseAndFilteredReadbackPreserveAlarmIdentityAndEscalation() throws Exception {
        Path owned=Path.of(System.getProperty("runtime.it.datadir")).toRealPath();
        assertTrue(owned.startsWith(Path.of("archive/database-validation").toAbsolutePath().normalize()));
        assertEquals(System.getProperty("runtime.it.owner"),Files.readString(owned.getParent().resolve(".owner-token")));
        var ds=new DriverManagerDataSource(System.getProperty("runtime.it.url"),"root","");
        var jdbc=new JdbcTemplate(ds);
        assertEquals(owned,Path.of(jdbc.queryForObject("SELECT @@datadir",String.class)).toRealPath());
        var mappings=new PageAccessProperties();var system=new PageAccessProperties.SystemMapping();
        system.setSystemCode("ALARM-IT");system.setDeviceId("plc");system.setSystemName("告警测试");
        for(int i=1;i<=4;i++) {
            var w=new PageAccessProperties.WinchMapping();w.setWinchId("W"+i);w.setWinchCode("WJ"+i);w.setGroupNo(i);
            system.getWinches().add(w);
        }
        mappings.getSystems().add(system);
        var mapper=new ObjectMapper().findAndRegisterModules();
        var dao=new JdbcRuntimeHistoryDao(new NamedParameterJdbcTemplate(ds),mapper,mappings,"Asia/Shanghai");
        dao.prepare();var tracker=new RunHistoryTracker();var converter=new CleaningDeviceConverter();
        TelemetrySample previous=null;
        try(var inbox=new DurableHistoryInbox(temporary.toString(),mapper)) {
            // 先普通，再换码，再升级严重；D3反复覆盖仍然只有三条告警。
            Integer[] codes={20,20,21,20,15,20,0,0,0,20,20};
            Integer[] m3={0,0,0,1,1,1,0,null,0,0,0};
            for(int i=0;i<codes.length;i++) {
                int seq=i+1;boolean online=seq!=7;
                var raw=PlcAlarmLifecycleTest.raw(seq,online,m3[i],codes[i],seq>=9?2:1,1,seq==11?1:0,0);
                // 第10批开始新的普通告警；第11批由PLC完成信号解除。
                if(seq==10)raw=PlcAlarmLifecycleTest.raw(seq,true,0,20,1,1,0,0);
                var sample=converter.toRealtime(raw,previous);previous=sample;
                tracker.accept(raw,sample,null,Map.of(),inbox::append);
                var pending=inbox.peek().orElseThrow();dao.save(pending.value());inbox.acknowledge(pending);
                if(seq==3) {
                    assertEquals(2,dao.activeEvents("plc").size());
                    assertEquals(2,dao.events("plc",Instant.EPOCH,Instant.now(),true,null,null,null,Set.of("NORMAL"),0,10).total());
                }
                if(seq==6) {
                    var active=dao.activeEvents("plc");assertEquals(3,active.size());
                    assertEquals(2,active.stream().filter(e->"SERIOUS".equals(e.severity())).count());
                    assertEquals(2,dao.events("plc",Instant.EPOCH,Instant.now(),true,null,null,null,Set.of("SERIOUS"),0,1).total());
                    assertEquals(1,dao.events("plc",Instant.EPOCH,Instant.now(),true,null,null,null,Set.of("SERIOUS"),0,1).entries().size());
                    assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM cleaning_exception_event WHERE fault_code=20 AND severity='SERIOUS'",Integer.class));
                    assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM cleaning_exception_event WHERE is_alarm=1 AND ended_at IS NOT NULL",Integer.class));
                }
                if(seq==8)assertEquals(3,dao.activeEvents("plc").size(),"M3缺读不会清除故障");
                if(seq==9)assertTrue(dao.activeEvents("plc").isEmpty());
            }
            assertEquals(0,inbox.pendingCount());assertTrue(dao.activeEvents("plc").isEmpty());
            assertEquals(4,jdbc.queryForObject("SELECT COUNT(*) FROM cleaning_exception_event WHERE is_alarm=1",Integer.class));
            assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM cleaning_exception_event WHERE fault_code=20",Integer.class),"解除后下一轮才创建新的普通告警");
            assertEquals(2,dao.events("plc",Instant.EPOCH,Instant.now(),true,null,null,null,Set.of("NORMAL"),0,10).total());
            assertEquals(0,dao.events("plc",Instant.EPOCH,Instant.now(),true,null,null,null,Set.of(),0,10).total());
            assertEquals(4,dao.recentEndedAlarms("plc",Instant.EPOCH,Instant.now(),null,1001).total());
            var initialSettings=new com.company.project.domain.bo.CleaningSettingsBo(java.time.LocalTime.of(8,30),1800L,java.math.BigDecimal.TEN);
            assertTrue(dao.observeSettings("plc",initialSettings,Instant.now()));
            long settingsVersion=dao.settings("plc").savedVersion();
            assertEquals(initialSettings,dao.settings("plc").applied());
            assertFalse(dao.observeSettings("plc",initialSettings,Instant.now()));assertEquals(settingsVersion,dao.settings("plc").savedVersion());
            var onsite=new com.company.project.domain.bo.CleaningSettingsBo(java.time.LocalTime.of(8,0),3600L,new java.math.BigDecimal("9"));
            assertTrue(dao.observeSettings("plc",onsite,Instant.now()));assertEquals(onsite,dao.settings("plc").saved());
            jdbc.update("INSERT INTO t_user(username,password,role_code) VALUES('field-settings-it','test-only','ADMIN')");
            Instant now=Instant.now();long expectedVersion=dao.settings("plc").savedVersion();
            var requested=new com.company.project.domain.bo.CleaningSettingsBo(java.time.LocalTime.of(8,15),2400L,new java.math.BigDecimal("8"));
            var settingsCommand=new com.company.project.domain.bo.CleaningCommand("site-settings-cmd","plc","update_cleaning_parameters",Map.of("settings",requested,"expectedVersion",expectedVersion),now,"site-settings-request","field-settings-it",now.plusSeconds(30));
            dao.saveSettings(settingsCommand,expectedVersion,requested);
            assertTrue(dao.observeSettings("plc",initialSettings,Instant.now()));
            assertEquals(requested,dao.settings("plc").saved(),"现场读回不覆盖仍待下发确认的平台期望值");
            assertEquals(initialSettings,dao.settings("plc").applied());assertNull(dao.settings("plc").appliedVersion());
            // 实际审计、持久化收件箱和缓冲释放均参与参数命令的完整确认流程。
            var plc=new com.company.project.config.PlcAccessProperties();plc.setEnabled(true);
            var device=new com.company.project.config.PlcAccessProperties.Device();device.setId("plc");device.setEnabled(true);device.setWritesEnabled(true);device.setHost("127.0.0.1");
            String[] fields={"startTime","intervalSeconds","groupSpeedMetersPerMinute"};String[] encodings={"MINUTES_OF_DAY","MINUTES","IDENTITY"};
            for(int i=0;i<3;i++) {
                var point=new com.company.project.config.PlcAccessProperties.Point();point.setField(fields[i]);point.setEnabled(true);point.setAddress(100+i);point.setFunctionCode(6);point.setDataType(com.company.project.config.PlcAccessProperties.DataType.INT16);point.setEncoding(encodings[i]);device.getParameters().add(point);
            }
            var startRead=new com.company.project.config.PlcAccessProperties.Point();startRead.setField("settingsStartTimeRaw");startRead.setEnabled(true);startRead.setEncoding("SECONDS_OF_DAY");device.getPoints().add(startRead);
            plc.setDevices(List.of(device));
            var factory=new org.springframework.beans.factory.support.DefaultListableBeanFactory();factory.registerSingleton("audit",dao);factory.registerSingleton("inbox",inbox);
            var messages=new com.company.project.info.buffer.plc.PlcMessageBuffer();
            var service=new com.company.project.service.command.CleaningCommandServiceImpl(new com.company.project.repository.device.DeviceManager(plc,org.mockito.Mockito.mock(com.company.project.repository.cleaning.CleaningDeviceDao.class)),messages,
                    factory.getBeanProvider(com.company.project.repository.cleaning.RuntimeHistoryDao.class),factory.getBeanProvider(DurableHistoryInbox.class));
            assertEquals(com.company.project.domain.bo.CleaningCommandStatusBo.State.QUEUED,service.submit(settingsCommand).state());
            var operation=messages.pollOperation().payload();
            assertEquals(List.of(495),operation.writes().get(0).registers(),"08:15写入当天第495分钟，D105仍按29700秒读回");
            var result=new com.company.project.domain.bo.plc.PlcOperationResultBo(operation,true,false,3,"OK");messages.offerResult(result);
            var resultMessage=messages.peekResult();service.acceptDeviceResult(result);
            assertFalse(messages.completeResult(resultMessage.messageId()),"审计持久化前不释放结果缓冲");
            var auditWrite=inbox.peek().orElseThrow();dao.save(auditWrite.value());inbox.acknowledge(auditWrite);messages.auditCommitted(settingsCommand.requestId());
            service.acceptDeviceResult(result);assertTrue(messages.completeResult(resultMessage.messageId()));
            var readback=new ArrayList<com.company.project.domain.bo.plc.PlcDeviceSnapshotBo.Point>();
            String[] readFields={"settingsStartTimeRaw","settingsIntervalRaw","settingsSpeed"};int[] rawValues={29700,40,8};
            for(int i=0;i<3;i++)readback.add(new com.company.project.domain.bo.plc.PlcDeviceSnapshotBo.Point(readFields[i],readFields[i],1,"","","","",java.math.BigDecimal.ONE,java.math.BigDecimal.valueOf(rawValues[i]),true));
            assertTrue(service.observe(new com.company.project.domain.bo.plc.PlcDeviceSnapshotBo("plc",true,1,Instant.now().plusSeconds(1),readback)));
            assertEquals(com.company.project.domain.bo.CleaningCommandStatusBo.State.SUCCEEDED,service.find("plc",settingsCommand.requestId()).orElseThrow().state());
            assertEquals(requested,dao.settings("plc").applied());assertEquals("APPLIED",dao.settings("plc").state());assertTrue(dao.unconfirmedCommands().isEmpty());assertNull(messages.peekResult());
            // 新的未映射报码只进入最后数据快照，不新增故障事件。
            var unknown=PlcAlarmLifecycleTest.raw(12,true,1,9118,2,1,0,0);
            tracker.accept(unknown,converter.toRealtime(unknown,previous),null,Map.of(),inbox::append);
            var pending=inbox.peek().orElseThrow();dao.save(pending.value());inbox.acknowledge(pending);
            assertTrue(dao.activeEvents("plc").isEmpty());
            assertEquals("",dao.lastState("plc").orElseThrow().status().faultCode());
            assertEquals(9118,dao.lastState("plc").orElseThrow().status().plcValues().get("faultCode").intValue());
            // 模拟旧版本已错误保存的未映射严重告警，验证SQL分页及JSON读回都不再报故障。
            com.fasterxml.jackson.databind.node.ObjectNode legacy=mapper.valueToTree(new Event("LEGACY-UNKNOWN","plc",null,"FAULT/9118","PLC",9118,0,"系统","PLC故障",true,"SERIOUS",Instant.EPOCH,null,1,null,null));
            legacy.put("alarm",true);legacy.put("severity","SERIOUS");legacy.put("content","PLC故障，原码9118");
            jdbc.update("INSERT INTO cleaning_exception_event(event_code,system_id,device_id,source_kind,source_key,event_type,is_alarm,severity,fault_code,content,event_state,first_observed_at,revision,runtime_snapshot,created_at,updated_at) "
                    +"SELECT 'LEGACY-UNKNOWN',system_id,device_id,'PLC','LEGACY-UNKNOWN','系统',1,'SERIOUS',9118,'PLC故障','ACTIVE',first_observed_at,1,?,created_at,updated_at FROM cleaning_exception_event ORDER BY id LIMIT 1",mapper.writeValueAsString(legacy));
            assertTrue(dao.activeEvents("plc").isEmpty());
            assertEquals(4,dao.events("plc",Instant.EPOCH,Instant.now(),true,null,null,0,10).total());
            assertEquals(0,dao.events("plc",Instant.EPOCH,Instant.now(),false,null,null,0,10).total());
            assertFalse(dao.event("plc","LEGACY-UNKNOWN").orElseThrow().alarm());
            jdbc.update("UPDATE cleaning_exception_event SET ended_at=first_observed_at,event_state='ENDED' WHERE event_code='LEGACY-UNKNOWN'");
            assertEquals(4,dao.recentEndedAlarms("plc",Instant.EPOCH,Instant.now(),null,1001).total());
        }
    }

    @Test void nonAlarmEventsAreNotPersistedAlongsideAlarms() throws Exception {
        Path owned = Path.of(System.getProperty("runtime.it.datadir")).toRealPath();
        assertTrue(owned.startsWith(Path.of("archive/database-validation").toAbsolutePath().normalize()));
        assertEquals(System.getProperty("runtime.it.owner"), Files.readString(owned.getParent().resolve(".owner-token")));
        var ds = new DriverManagerDataSource(System.getProperty("runtime.it.url"), "root", "");
        var jdbc = new JdbcTemplate(ds);
        assertEquals(owned, Path.of(jdbc.queryForObject("SELECT @@datadir", String.class)).toRealPath());
        var mappings = new PageAccessProperties();
        var system = new PageAccessProperties.SystemMapping();
        system.setSystemCode("BEHAVIOR-IT");
        system.setDeviceId("behavior-plc");
        system.setSystemName("现场行为验证");
        mappings.getSystems().add(system);
        var mapper = new ObjectMapper().findAndRegisterModules();
        var dao = new JdbcRuntimeHistoryDao(new NamedParameterJdbcTemplate(ds), mapper, mappings, "Asia/Shanghai");
        dao.prepare();
        Instant now = Instant.now().minusSeconds(2);
        Instant past = now.minus(java.time.Duration.ofDays(31));
        var alarm = new Event("BEHAVIOR-TEST-FAULT", "behavior-plc", null, "FAULT/10", "PLC", 10, 1,
                "电机", "电机使能故障", true, "SERIOUS", past, past, 1, null, null);
        var connection = new Event("BEHAVIOR-TEST-CONNECTION", "behavior-plc", null, "TCP", "CONNECTION", null, 0,
                "通信", "与现场控制系统连接断开", false, null, past, past, 1, null, null);
        dao.save(new Write(UUID.randomUUID().toString(), "behavior-plc", 1, past, null, null, null, List.of(alarm, connection)));
        var template = RunHistoryTrackerTest.raw(2, true, 1, 0, 0, "2.2", 1, 0);
        var snapshot = new com.company.project.domain.bo.plc.PlcDeviceSnapshotBo(
                "behavior-plc", true, template.sequence(), now, template.points());
        var sample = new CleaningDeviceConverter().toRealtime(snapshot, null);
        var tracker = new RunHistoryTracker();
        try (var inbox = new DurableHistoryInbox(temporary.toString(), mapper)) {
            tracker.accept(snapshot, sample, null, Map.of(), true, inbox::append);
            var pending = inbox.peek().orElseThrow();
            var event = pending.value().events().stream().filter(Event::plcBehavior).findFirst().orElseThrow();
            dao.save(pending.value());
            dao.save(pending.value());
            inbox.acknowledge(pending);
            var listed = dao.events("behavior-plc", now.minusSeconds(2), now.plusSeconds(2), false, null, null, 0, 10);
            assertEquals(0, listed.total());
            assertTrue(dao.event("behavior-plc", event.eventCode()).isEmpty());
            assertTrue(dao.event("behavior-plc", alarm.eventCode()).isPresent());
            assertTrue(dao.event("behavior-plc", connection.eventCode()).isEmpty());
        }
    }
}
