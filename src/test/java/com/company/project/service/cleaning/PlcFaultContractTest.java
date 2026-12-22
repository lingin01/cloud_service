package com.company.project.service.cleaning;

import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.PlcFaultDefinition;
import com.company.project.domain.bo.telemetry.RunHistoryBo.*;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class PlcFaultContractTest {
    @Test void tensionAlarmUsesTheReportedRopeAndMeasuredKilogramBoundaries() {
        var definition=PlcFaultDefinition.of(23);
        assertEquals("钢绳 2-2 拉力偏高",definition.tensionAlarmText(new BigDecimal("1200")));
        assertEquals("钢绳 2-2 拉力异常",definition.tensionAlarmText(new BigDecimal("60")));
        assertEquals("钢绳 2-2 拉力偏低",definition.tensionAlarmText(new BigDecimal("50")));
        assertEquals("钢绳 2-2 拉力异常",definition.tensionAlarmText(null));
    }
    private static PlcDeviceSnapshotBo drivers(PlcDeviceSnapshotBo raw, int enableBase, int runningBase) {
        var points=new ArrayList<>(raw.points());
        for(int i=1;i<=4;i++)for(boolean enable:List.of(true,false)) {
            String field=enable?"motorEnableFaultCode":"motorRunningFaultCode";
            BigDecimal value=BigDecimal.valueOf((enable?enableBase:runningBase)+i);
            points.add(new PlcDeviceSnapshotBo.Point(field+i,field,i,"","","W"+i,"",BigDecimal.ONE,value,true,value));
        }
        return new PlcDeviceSnapshotBo(raw.deviceId(),raw.online(),raw.sequence(),raw.sampledAt(),points);
    }
    private static final class Flow {
        final RunHistoryTracker tracker=new RunHistoryTracker();
        final CleaningDeviceConverter converter=new CleaningDeviceConverter();
        final com.company.project.config.PlcAccessProperties.Device config=RunHistoryTrackerTest.travelConfig();
        final List<Write> writes=new ArrayList<>();
        com.company.project.domain.bo.TelemetrySample previous;
        void accept(PlcDeviceSnapshotBo raw) {
            var sample=converter.toRealtime(raw,previous);
            tracker.accept(raw,sample,config,Map.of(),writes::add);previous=sample;
        }
        Event event() { return writes.get(writes.size()-1).events().get(0); }
        Run run() { return writes.get(writes.size()-1).run(); }
    }
    @Test void allConfirmedCodesHaveTheCorrectDevicePartAndDriverRegister() {
        for(int i=1;i<=4;i++)for(boolean enable:List.of(true,false)) {
            var value=PlcFaultDefinition.of((enable?9:14)+i);
            assertEquals(i,value.winchSlot());assertEquals((enable?299:303)+i,value.driverRegister());
            assertEquals("电机"+i+(enable?"使能":"运行")+"故障",value.title());
            assertEquals("请检查现场电机情况。",value.message());
        }
        for(int i=1;i<=8;i++) {
            var tension=PlcFaultDefinition.of(19+i);var sensor=PlcFaultDefinition.of(27+i);
            assertEquals((i-1)/2+1,tension.winchSlot());assertEquals(tension.winchSlot(),sensor.winchSlot());
            assertEquals("钢绳"+((i-1)/2+1)+"-"+((i-1)%2+1)+"拉力异常",tension.title());assertEquals("钢绳/连接",tension.part());
            String rope=((i-1)/2+1)+"-"+((i-1)%2+1);
            assertEquals("钢绳"+rope+"拉力传感器故障",sensor.title());assertEquals("拉力传感器",sensor.part());
            assertEquals("现场控制系统反馈钢绳"+rope+"拉力传感器故障，请核查该传感器及其接线、供电和信号。",sensor.message());
            assertNull(tension.driverField());assertNull(sensor.driverField());
        }
        for(int i=1;i<=4;i++)assertEquals("编码器"+i+"读数异常",PlcFaultDefinition.of(39+i).title());
        assertEquals(0,PlcFaultDefinition.of(50).winchSlot());
        for(int unknown:List.of(14,19,36,44,9118)) {
            assertEquals(0,PlcFaultDefinition.of(unknown).winchSlot());
            assertTrue(PlcFaultDefinition.of(unknown).title().contains(Integer.toString(unknown)));
            assertFalse(PlcFaultDefinition.of(unknown).mapped());
        }
        assertEquals("无故障",PlcFaultDefinition.of(0).title());
    }
    @Test void eachMotorFaultKeepsOnlyItsOwnPhaseAndItsOwnMotorErrorId() {
        for(int slot=1;slot<=4;slot++)for(boolean enable:List.of(true,false)) {
            int code=(enable?9:14)+slot;
            Flow f=new Flow();f.accept(drivers(RunHistoryTrackerTest.raw(1,true,0,0,0,"0",2,code),1300,2400));
            var event=f.event();var definition=PlcFaultDefinition.of(code);String key=definition.driverKey();
            assertEquals(slot,event.winchSlot());assertEquals(code,event.faultCode());
            assertEquals(BigDecimal.valueOf((enable?1300:2400)+slot),event.faultDetails().get(key));
            assertEquals(BigDecimal.valueOf(definition.driverRegister()),event.faultDetails().get("driverRegister"));
            assertEquals(1,event.faultDetails().keySet().stream().filter(k->k.startsWith("motor")).count());
        }
        Flow f=new Flow();f.accept(drivers(RunHistoryTrackerTest.raw(1,true,0,0,0,"0",2,20),1300,2400));
        assertTrue(f.event().faultDetails().isEmpty(),"拉力异常不附带其他电机错误ID冒充原因");
        assertNull(f.run(),"非运行时的拉力报警不制造运行历史");
    }
    @Test void missingOrResetDriverIdDoesNotEraseRetainedNonzeroEvidenceOrChangeEventIdentity() {
        Flow f=new Flow();f.accept(drivers(RunHistoryTrackerTest.raw(1,true,0,0,0,"0",2,10),99,199));
        Event first=f.event();assertEquals(BigDecimal.valueOf(100),first.faultDetails().get("firstNonZeroDriverErrorId"));
        f.accept(RunHistoryTrackerTest.raw(2,true,0,0,0,"0",2,10));
        assertEquals(1,f.writes.size(),"驱动错误ID缺读没有产生新的告警详情");
        assertEquals(first,f.event());
        f.accept(drivers(RunHistoryTrackerTest.raw(3,true,0,0,0,"0",2,10),-1,299));
        assertEquals(BigDecimal.ZERO,f.event().faultDetails().get("motorEnableFaultCode/1"));
        assertEquals(BigDecimal.valueOf(100),f.event().faultDetails().get("lastNonZeroDriverErrorId"));
        assertEquals(first.eventCode(),f.event().eventCode());assertEquals(first.revision()+1,f.event().revision());
        assertEquals(f.writes.get(1).observedAt(),f.event().updatedAt(),"新ID读取事实的更新时间不能仍显示首次故障时间");
        f.accept(drivers(RunHistoryTrackerTest.raw(4,true,0,0,0,"0",2,10),101,399));
        assertEquals(BigDecimal.valueOf(100),f.event().faultDetails().get("firstNonZeroDriverErrorId"));
        assertEquals(BigDecimal.valueOf(102),f.event().faultDetails().get("lastNonZeroDriverErrorId"));
    }
    @Test void stoppedMotorFaultStaysOpenUntilM3ClearsEvenWithRoundEndFeedback() {
        Flow f=new Flow();
        // M3=1 时设备已停机。M61、M204 的反馈不能代替 M3 复位。
        f.accept(completed(RunHistoryTrackerTest.raw(1,true,0,1,0,"1",4,10),0));
        var first=f.event();
        assertEquals(10,first.faultCode());
        assertNull(first.recordCode());
        f.accept(completed(RunHistoryTrackerTest.raw(2,true,0,1,1,"1",4,10),0));
        f.accept(completed(RunHistoryTrackerTest.raw(3,true,0,1,0,"1",4,10),1));
        assertFalse(f.tracker.hasActiveRun("plc"));
        assertTrue(f.writes.stream().allMatch(w->w.run()==null));
        assertEquals(List.of(first),f.writes.stream().flatMap(w->w.events().stream()).toList());
        assertNull(first.endedAt());

        var cleared=RunHistoryTrackerTest.raw(4,true,0,0,0,"1",2,0);
        f.accept(cleared);
        assertEquals(first.eventCode(),f.event().eventCode());
        assertEquals(cleared.sampledAt(),f.event().endedAt());
        f.accept(RunHistoryTrackerTest.raw(5,true,0,1,0,"1",4,10));
        assertNotEquals(first.eventCode(),f.event().eventCode());
        assertNull(f.event().endedAt());
    }
    private static PlcDeviceSnapshotBo completed(PlcDeviceSnapshotBo raw,int value) {
        var points=new ArrayList<>(raw.points());
        points.add(new PlcDeviceSnapshotBo.Point("m204","cycleCompleted",1,"","","","",BigDecimal.ONE,BigDecimal.valueOf(value),true));
        return new PlcDeviceSnapshotBo(raw.deviceId(),raw.online(),raw.sequence(),raw.sampledAt(),points);
    }
    @Test void disabledCode50AndLocalFaultStatesDoNotCreateAlarms() {
        var raw=RunHistoryTrackerTest.raw(1,true,0,0,0,"0",2,50);
        var points = new ArrayList<>(raw.points());
        for (int slot = 1; slot <= 4; slot++) {
            points.add(new PlcDeviceSnapshotBo.Point("old-state-" + slot, "winchState", slot,
                    "", "", "W" + slot, "", BigDecimal.ONE, BigDecimal.valueOf(2), true));
        }
        var localFaults=new PlcDeviceSnapshotBo(raw.deviceId(),true,raw.sequence(),raw.sampledAt(),points);
        Flow f=new Flow();f.accept(localFaults);
        assertTrue(f.writes.stream().flatMap(w -> w.events().stream()).findAny().isEmpty());
        assertTrue(f.previous.winches().stream().noneMatch(w -> "FAULT".equals(w.status())));
    }
}
