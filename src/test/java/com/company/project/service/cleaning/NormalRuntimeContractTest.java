package com.company.project.service.cleaning;

import com.company.project.config.PlcAccessProperties;
import com.company.project.domain.bo.*;
import com.company.project.domain.bo.page.PageSystemBo;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.telemetry.RunHistoryBo.SavedFrame;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Write;
import com.company.project.presentation.web.PageSnapshotConverter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class NormalRuntimeContractTest extends HistorySpoolTestSupport {
    private static BigDecimal n(String value){return new BigDecimal(value);}
    private static PageSystemBo system() {
        var winches=new ArrayList<PageSystemBo.Winch>();
        for(int i=1;i<=4;i++)winches.add(new PageSystemBo.Winch("WJ-0"+i,"动力设备"+i,"W"+i,i,List.of(
                new PageSystemBo.Sensor("PS-"+(2*i-1),"钢绳"+i+"-1","S"+(2*i-1),"S"+(2*i-1),1),
                new PageSystemBo.Sensor("PS-"+(2*i),"钢绳"+i+"-2","S"+(2*i),"S"+(2*i),2))));
        return new PageSystemBo("QJXT-01","清洗系统1","plc",winches,Set.of());
    }
    private static PageSnapshotConverter pages() {
        var device=new PlcAccessProperties.Device();device.setId("plc");device.setHeightMin(n("1"));device.setHeightMax(n("27"));
        var config=new PlcAccessProperties();config.setEnabled(true);device.setEnabled(true);config.setDevices(List.of(device));return new PageSnapshotConverter(config);
    }
    private static PlcDeviceSnapshotBo replace(PlcDeviceSnapshotBo raw,String field,int index,String value) {
        var points=new ArrayList<>(raw.points());points.removeIf(p->field.equals(p.field())&&p.index()==index);
        if(value!=null)points.add(new PlcDeviceSnapshotBo.Point(field+index,field,index,"","","","",BigDecimal.ONE,n(value),true));
        return new PlcDeviceSnapshotBo(raw.deviceId(),raw.online(),raw.sequence(),raw.sampledAt(),points);
    }
    private static PlcDeviceSnapshotBo at(PlcDeviceSnapshotBo raw,Instant at) {
        return new PlcDeviceSnapshotBo(raw.deviceId(),raw.online(),raw.sequence(),at,raw.points());
    }
    private static PlcDeviceSnapshotBo standby() {
        return RunHistoryTrackerTest.raw(1,true,0,0,0,"1",2,0);
    }
    private static PlcAccessProperties.Device parameters() {
        var device=new PlcAccessProperties.Device();var list=new ArrayList<PlcAccessProperties.Point>();
        for(var pair:List.of(new String[]{"startTime","HHMM"},new String[]{"intervalSeconds","SECONDS"},new String[]{"groupSpeedMetersPerMinute","IDENTITY"})) {
            var p=new PlcAccessProperties.Point();p.setField(pair[0]);p.setEncoding(pair[1]);list.add(p);
        }
        device.setParameters(list);return device;
    }
    private static PlcDeviceSnapshotBo withSettings(PlcDeviceSnapshotBo raw,String speed) {
        return replace(replace(replace(raw,"settingsStartTimeRaw",1,"830"),"settingsIntervalRaw",1,"1800"),"settingsSpeed",1,speed);
    }
    @Test void confirmedIdleReturnsZeroSpeedNormalSensorsAndInitialManualMode() throws Exception {
        var sample=new CleaningDeviceConverter().toRealtime(standby(),null);
        var page=pages().home(system(),Optional.of(sample));
        for(var winch:sample.winches()){assertEquals(0,winch.speed().signum());assertTrue(winch.speedValid());}
        assertEquals(0,page.averageSpeed().signum());assertEquals("MANUAL",PageSnapshotConverter.operationMode(sample));
        assertTrue(page.sensors().stream().allMatch(s->"NORMAL".equals(s.status())&&"正常".equals(s.statusText())&&s.statusValid()));
        assertEquals("WINCH_TENSION",page.sensors().get(0).metric());assertEquals("TRACTION_ROPE_TENSION",page.sensors().get(1).metric());
        assertTrue(page.notices().stream().noneMatch(v->"SENSOR_STATE_UNCONFIRMED".equals(v.code())));
        var mapper=new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
        java.nio.file.Files.writeString(java.nio.file.Path.of("target/normal-runtime-home-fixture.json"),mapper.writeValueAsString(page));
        var manual=new CleaningDeviceConverter().toRealtime(RunHistoryTrackerTest.raw(2,true,0,0,0,"1",3,0),sample);
        assertEquals("MANUAL",PageSnapshotConverter.operationMode(manual));
    }
    @Test void normalDetailHasCompleteCurrentValuesAndZeroHistoryWithoutPeriodCache() throws Exception {
        var initial=HistoryTestBatch.travel(standby(),0);
        var display=new ForceDisplayResolver();
        var sample=display.apply(initial,new CleaningDeviceConverter().toRealtime(initial,null),null,HistoryTestBatch.FORCES);
        var lobby=org.mockito.Mockito.mock(com.company.project.service.CleaningLobbyService.class);
        var access=org.mockito.Mockito.mock(com.company.project.presentation.web.PageAccess.class);
        var reader=org.mockito.Mockito.mock(com.company.project.domain.bo.telemetry.HistoryReader.class);
        var topology=system();var context=new com.company.project.domain.param.cleaning.CleaningOperationContext(null,"plc","test",Set.of("device:read"));
        var resolved=new com.company.project.presentation.web.PageAccess.Resolved(topology,context);
        org.mockito.Mockito.when(access.resolve("QJXT-01",null,"device:read",null)).thenReturn(resolved);
        when(access.resolve("QJXT-01",null,"parameter:run:write",null)).thenReturn(resolved);
        org.mockito.Mockito.when(access.winch(topology,"WJ-01")).thenReturn(topology.winches().get(0));
        org.mockito.Mockito.when(lobby.queryRealtime(context)).thenReturn(Optional.of(sample));
        org.mockito.Mockito.when(lobby.history(context)).thenReturn(reader);
        var maintenance=Instant.parse("2026-10-30T16:00:00Z");
        org.mockito.Mockito.when(reader.lastMaintenanceAt("W1")).thenReturn(Optional.of(maintenance));
        org.mockito.Mockito.when(reader.runtimeSummary(org.mockito.ArgumentMatchers.eq("W1"),org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.any()))
                .thenReturn(new DeviceRuntimeSummaryBo(0,0));
        var settings=new CleaningSettingsBo(LocalTime.of(8,30),1800L,n("5"));
        org.mockito.Mockito.when(lobby.storedSettings(context)).thenReturn(new StoredSettingsBo(1,settings,1L,settings,"APPLIED",""));
        var pages=new com.company.project.presentation.web.CommandCenterPresentation(lobby,access,pages());
        var query=new com.company.project.dto.page.PageRequests.WinchQuery();query.setSystemCode("QJXT-01");query.setWinchCode("WJ-01");
        var detail=pages.winchDetail(query,null);
        assertEquals(maintenance,detail.maintenanceAt());
        assertEquals("AUTO",detail.currentMode());assertEquals(0L,detail.todayCompletedCount());assertEquals(0,detail.runningHours().signum());
        assertEquals(0,detail.winch().speed().signum());assertEquals(0,n("5").compareTo(detail.setSpeedMPerMinute()));
        var mapper=new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
        java.nio.file.Files.writeString(java.nio.file.Path.of("target/normal-runtime-detail-fixture.json"),mapper.writeValueAsString(detail));
        java.nio.file.Files.writeString(java.nio.file.Path.of("target/normal-runtime-parameters-fixture.json"),mapper.writeValueAsString(pages.parameterSettings("QJXT-01",null)));
        var converter=new CleaningDeviceConverter();
        var first=converter.toRealtime(HistoryTestBatch.travel(RunHistoryTrackerTest.raw(2,true,1,0,0,"12",1,0),1),null);
        var batch=HistoryTestBatch.travel(RunHistoryTrackerTest.raw(3,true,1,0,0,"12.1",1,0),1);
        var moving=display.apply(batch,converter.toRealtime(batch,first),first,HistoryTestBatch.FORCES);
        var lost=RunHistoryTrackerTest.raw(4,false,0,0,0,"0",2,0);
        var offline=display.apply(lost,converter.toRealtime(lost,moving),moving,HistoryTestBatch.FORCES);
        org.mockito.Mockito.when(lobby.queryRealtime(context)).thenReturn(Optional.of(offline));
        var retained=pages.winchDetail(query,null);
        assertEquals("OFFLINE",retained.winch().operatingStatus());assertEquals("AUTO",retained.currentMode());
        assertEquals(0,n("12.1").compareTo(retained.currentHeight()));assertNotNull(retained.torqueForce().value());
        assertTrue(retained.sensors().stream().allMatch(sensor->sensor.pressure()!=null));
        java.nio.file.Files.writeString(java.nio.file.Path.of("target/offline-runtime-detail-fixture.json"),mapper.writeValueAsString(retained));
        java.nio.file.Files.writeString(java.nio.file.Path.of("target/offline-runtime-home-fixture.json"),mapper.writeValueAsString(pages().home(topology,Optional.of(offline))));
        org.mockito.Mockito.when(lobby.storedSettings(context)).thenReturn(new StoredSettingsBo(0,null,null,null,"NOT_READY",""));
        assertEquals(0,n("5").compareTo(pages.winchDetail(query,null).setSpeedMPerMinute()));
    }
    @Test void sensorStatusUsesOnlyTheCorrespondingActivePlcFault() {
        for(int code:List.of(20,28,10)) {
            var sample=new CleaningDeviceConverter().toRealtime(RunHistoryTrackerTest.raw(code,true,0,0,0,"1",4,code),null);
            var page=new PageSnapshotConverter().home(system(),Optional.of(sample));
            assertEquals(code==20?"ALARM":code==28?"FAULT":"NORMAL",page.sensors().get(0).status());
            assertEquals("NORMAL",page.sensors().get(1).status());assertEquals("NORMAL",page.sensors().get(2).status());
        }
    }
    @Test void deviceAndSensorFaultsStayOnTheirOwnCardsUntilM3Clears() {
        var converter=new CleaningDeviceConverter();
        var fault=RunHistoryTrackerTest.raw(1,true,0,0,0,"10",4,11);
        var sample=converter.toRealtime(fault,null,null,Map.of(1,"28"),null,Set.of(28));
        var page=new PageSnapshotConverter().home(system(),Optional.of(sample));
        assertEquals("FAULT",page.winches().get(1).operatingStatus());
        assertEquals("IDLE",page.winches().get(0).operatingStatus());
        assertEquals("FAULT",page.sensors().get(0).status());
        assertEquals("NORMAL",page.sensors().get(1).status());
        var clear=converter.toRealtime(RunHistoryTrackerTest.raw(2,true,0,0,0,"10",2,0),
                sample,null,Map.of(1,"28",2,"11"),null,Set.of(28,11));
        var recovered=new PageSnapshotConverter().home(system(),Optional.of(clear));
        assertEquals("IDLE",recovered.winches().get(1).operatingStatus());
        assertEquals("NORMAL",recovered.sensors().get(0).status());
    }
    @Test void missingFaultFeedbackOrInvalidDirectionRemainsExceptional() {
        var raw=replace(RunHistoryTrackerTest.raw(1,true,1,0,0,"10",1,0),"fault",1,null);
        raw=replace(raw,"winchDown",1,"1");
        var sample=new CleaningDeviceConverter().toRealtime(raw,null);
        assertNull(sample.winches().get(0).speed());
        var page=new PageSnapshotConverter().home(system(),Optional.of(sample));
        assertNull(page.sensors().get(0).status());assertFalse(page.sensors().get(0).statusValid());
    }
    @Test void runningSpeedDoesNotBlinkBetweenSecondUpdatesButStalledClockIsInvalid() {
        var converter=new CleaningDeviceConverter();
        var first=RunHistoryTrackerTest.raw(1,true,1,0,0,"10",1,0);
        assertNull(converter.toRealtime(first,null).winches().get(0).speed());
        var second=RunHistoryTrackerTest.raw(2,true,1,0,0,"10.1",1,0);
        var sample=converter.toRealtime(second,null);assertEquals(0,n("6").compareTo(sample.winches().get(0).speed()));
        var half=replace(at(RunHistoryTrackerTest.raw(3,true,1,0,0,"10.15",1,0),second.sampledAt().plusMillis(500)),"axisRunSeconds",1,"2");
        assertEquals(0,n("6").compareTo(converter.toRealtime(half,sample).winches().get(0).speed()));
        assertNull(converter.toRealtime(at(half,second.sampledAt().plusSeconds(3)),sample).winches().get(0).speed());
        var resumed = at(RunHistoryTrackerTest.raw(3,true,1,0,0,"10.45",1,0),second.sampledAt().plusSeconds(4));
        var rebased = converter.toRealtime(resumed,sample);
        assertFalse(rebased.winches().get(0).speedValid());
        var next = at(RunHistoryTrackerTest.raw(4,true,1,0,0,"10.55",1,0),resumed.sampledAt().plusSeconds(1));
        assertEquals(0,n("6").compareTo(converter.toRealtime(next,rebased).winches().get(0).speed()));
    }
    @Test void readbackSpeedLimitsMeasuredSpeedWithoutReplacingAnOutlierWithTheLimit() {
        var converter=new CleaningDeviceConverter();
        var first=withSettings(RunHistoryTrackerTest.raw(1,true,1,0,0,"10",1,0),"5");
        var boundary=withSettings(RunHistoryTrackerTest.raw(2,true,1,0,0,"10.09",1,0),"5");
        var excessive=withSettings(RunHistoryTrackerTest.raw(3,true,1,0,0,"10.185",1,0),"5");
        var recovery=withSettings(RunHistoryTrackerTest.raw(4,true,1,0,0,"10.265",1,0),"5");
        converter.toRealtime(first,null);
        assertEquals(0,n("5.4").compareTo(converter.toRealtime(boundary,null).winches().get(0).speed()));
        assertNull(converter.toRealtime(excessive,null).winches().get(0).speed());
        var measured=converter.toRealtime(recovery,null);
        assertEquals(0,n("4.8").compareTo(measured.winches().get(0).speed()));
        assertEquals(0,n("5").compareTo(pages().home(system(),Optional.of(measured)).winches().get(0).speed()));
        var invalidSetting=replace(recovery,"settingsSpeed",1,"99");
        assertNull(converter.toRealtime(invalidSetting,null).winches().get(0).speed());
        assertEquals(0,n("4.8").compareTo(converter.toRealtime(invalidSetting,null,null,Map.of(),n("5")).winches().get(0).speed()));
    }
    @Test void encoderSpeedUsesActualSubsecondCaptureIntervalWhenPlcCounterAdvances() {
        var converter=new CleaningDeviceConverter();
        var first=withSettings(RunHistoryTrackerTest.raw(1,true,1,0,0,"14",1,0),"5");
        var next=withSettings(RunHistoryTrackerTest.raw(2,true,1,0,0,"14.04",1,0),"5");
        next=at(next,first.sampledAt().plusMillis(500));
        assertNull(converter.toRealtime(first,null).winches().get(0).speed());
        assertEquals(0,n("4.8").compareTo(converter.toRealtime(next,null).winches().get(0).speed()));
    }
    @Test void servoForceMagnitudePreservesRawSignAndZero() {
        var converter=new CleaningDeviceConverter();
        var raw=replace(standby(),"winchTorque",1,"-100");
        raw=replace(raw,"winchTorque",2,"0");
        var sample=converter.toRealtime(raw,null);
        assertTrue(sample.winches().get(0).torqueKg().signum()>0);
        assertEquals(0,sample.winches().get(1).torqueKg().signum());
        assertEquals(n("-100"),raw.points().stream().filter(p->p.field().equals("winchTorque")&&p.index()==1)
                .findFirst().orElseThrow().value());
        var signed=new com.company.project.domain.bo.telemetry.RunHistoryBo.Measure(n("-12"),2,n("-8"),n("-4"),null,null,null,null);
        var period=new com.company.project.domain.bo.telemetry.RunHistoryBo.Height("S","W1","SERVO","DAY",
                Instant.EPOCH,n("1.5"),signed,null,1);
        assertEquals(0,n("6").compareTo(period.value().average()));
        assertEquals(n("4"),period.value().minimum());
        assertEquals(n("8"),period.value().maximum());
    }
    @Test void historyInsertStoresServoMagnitudeAndOriginalRegisterSeparately() throws Exception {
        var raw=standby();
        var points=new ArrayList<>(raw.points());
        points.removeIf(p->"winchTorque".equals(p.field())&&p.index()==1);
        points.add(new PlcDeviceSnapshotBo.Point("D70","winchTorque",1,"","","W1","kg",BigDecimal.ONE,n("-36"),true,n("-100")));
        raw=new PlcDeviceSnapshotBo(raw.deviceId(),true,raw.sequence(),raw.sampledAt(),points);
        var sample=new CleaningDeviceConverter().toRealtime(raw,null);
        var frame=new SavedFrame("frame","run",sample.sequence(),sample.sampledAt(),Map.of(),raw,sample);
        // 按实际入库前的帧格式往返。component_sample 的落库值另由 MeterForceStorageTest 验证。
        var mapper=new ObjectMapper().findAndRegisterModules();
        var restored=mapper.readValue(mapper.writeValueAsBytes(frame),SavedFrame.class);
        var motor=restored.sample().winches().get(0);
        var register=restored.raw().points().stream().filter(p->"D70".equals(p.pointId())).findFirst().orElseThrow();
        assertEquals(0,n("-100").compareTo(register.rawValue()));
        assertEquals(0,n("-36").compareTo(motor.signedTorqueKg()));
        assertEquals(0,n("36").compareTo(motor.torqueKg()));
    }
    @Test void encoderJumpInvalidatesOnlyTheAffectedSpeedAndRebases() {
        var converter = new CleaningDeviceConverter();
        var first = RunHistoryTrackerTest.raw(1,true,1,0,0,"10",1,0);
        var before = converter.toRealtime(first,null);
        var jump = replace(RunHistoryTrackerTest.raw(2,true,1,0,0,"10.1",1,0),"winchHeight",1,"10.6");
        var sample = converter.toRealtime(jump,before);
        assertNull(sample.winches().get(0).speed());
        assertFalse(sample.winches().get(0).speedValid());
        assertEquals(0,n("10.6").compareTo(sample.winches().get(0).heightMeters()));
        assertEquals(0,n("6").compareTo(sample.groupAverageSpeed()));
        var next = replace(RunHistoryTrackerTest.raw(3,true,1,0,0,"10.2",1,0),"winchHeight",1,"10.7");
        assertEquals(0,n("6").compareTo(converter.toRealtime(next,sample).winches().get(0).speed()));
    }
    @Test void newRunCapturesItsOwnReadbackParametersEvenWhenConfigurationCacheIsEmpty() {
        var tracker=new RunHistoryTracker();var converter=new CleaningDeviceConverter();var writes=new ArrayList<Write>();var config=parameters();
        config.setHeightMin(BigDecimal.ONE);config.setHeightMax(new BigDecimal("27"));
        config.setConfigurationVersion(1L);
        var mapper=new ObjectMapper().findAndRegisterModules();
        var spool=new ForceDetailSpool(mapper,directory.toString());
        tracker.setDetailSpool(spool);
        tracker.enableIndependentAutoDetail();
        var display=new ForceDisplayResolver();
        TelemetrySample previous=null;
        CleaningSettingsBo initial=null;
        for(int seq=1;seq<=4;seq++){
            int direction=seq<3?0:1;
            var raw=RunHistoryTrackerTest.raw(seq,true,direction,0,0,seq<3?"1":seq==3?"1.1":"1.2",seq<3?2:1,0);
            var batch=HistoryTestBatch.travel(withSettings(raw,seq==4?"8":"6"),direction);
            var sample=display.apply(batch,converter.toRealtime(batch,previous,config),previous,HistoryTestBatch.FORCES);
            tracker.accept(batch,sample,config,Map.of(),false,null,false,0L,null,writes::add);
            previous=sample;
            if(seq<3)continue;
            var snapshot=spool.loadTracking("plc").active().snapshot();
            var settings=mapper.convertValue(snapshot.configuration().get("settingsApplied"),CleaningSettingsBo.class);
            assertNotNull(settings);
            assertEquals(LocalTime.of(8,30),settings.startTime());
            assertEquals(1800L,settings.intervalSeconds());
            assertEquals(0,n("6").compareTo(settings.groupSpeedMetersPerMinute()));
            if(seq==3)initial=settings;
            else assertEquals(initial,settings);
        }
    }
}
