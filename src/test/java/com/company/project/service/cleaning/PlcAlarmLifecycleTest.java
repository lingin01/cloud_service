package com.company.project.service.cleaning;

import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.telemetry.RunHistoryBo.*;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** 用覆盖式D3报码验证故障期间的保留、普通告警轮次及去重。 */
class PlcAlarmLifecycleTest {
    static PlcDeviceSnapshotBo raw(long seq,boolean online,Integer m3,Integer d3,int state,int m106,int m204,int m61) {
        var base=RunHistoryTrackerTest.raw(seq,online,m106,0,m61,"1",state,0);
        var points=new ArrayList<>(base.points().stream().filter(p->!Set.of("fault","faultCode").contains(p.field())).toList());
        if(m3!=null)points.add(point("fault",m3));
        if(d3!=null)points.add(point("faultCode",d3));
        points.add(point("cycleCompleted",m204));
        return new PlcDeviceSnapshotBo(base.deviceId(),online,seq,base.sampledAt(),points);
    }
    private static PlcDeviceSnapshotBo.Point point(String field,int value) {
        return new PlcDeviceSnapshotBo.Point(field,field,1,"","","","",BigDecimal.ONE,BigDecimal.valueOf(value),true);
    }
    private static final class Flow {
        final RunHistoryTracker tracker=new RunHistoryTracker();
        final CleaningDeviceConverter converter=new CleaningDeviceConverter();
        final List<Write> writes=new ArrayList<>();
        TelemetrySample previous;
        Write accept(long seq,boolean online,Integer m3,Integer d3,int state,int m106,int m204,int m61) {
            int before=writes.size();
            var raw=raw(seq,online,m3,d3,state,m106,m204,m61);
            var sample=converter.toRealtime(raw,previous,null,tracker.activeFaultCodes(raw.deviceId()),null,
                    tracker.activePlcFaultCodes(raw.deviceId()));
            tracker.accept(raw,sample,null,Map.of(),writes::add);previous=sample;
            return writes.size()==before?null:writes.get(writes.size()-1);
        }
        Write fault(long seq,Integer m3,Integer d3) {return accept(seq,true,m3,d3,2,0,0,0);}
        Event code(Write write,int code) {return write.events().stream().filter(e->Objects.equals(e.faultCode(),code)).findFirst().orElseThrow();}
    }
    @Test void overwrittenCodesRemainActiveAndIdenticalFeedbackDoesNotReviseThem() {
        var f=new Flow();var first=f.code(f.fault(1,1,10),10);
        var second=f.fault(2,1,15);
        assertEquals(2,second.events().size());assertNull(f.code(second,10).endedAt());
        assertEquals(first.updatedAt(),f.code(second,10).updatedAt(),"被覆盖不冒充刚观测到旧故障");
        assertNull(f.fault(3,1,10));
        assertNull(f.fault(4,1,0));
        var clear=f.fault(5,0,15);
        assertEquals(2,clear.events().size());assertTrue(clear.events().stream().allMatch(e->clear.observedAt().equals(e.endedAt())));
        assertEquals(first.eventCode(),f.code(clear,10).eventCode());
        assertEquals(first.revision()+1,f.code(clear,10).revision());
        assertNotEquals(first.eventCode(),f.code(f.fault(7,1,10),10).eventCode());
    }
    @Test void offlineAndMissingM3NeverRecoverFaultsAndReconnectUsesTheRetainedPeriod() {
        var f=new Flow();var original=f.code(f.fault(1,1,43),43);
        var offline=f.accept(2,false,0,0,2,0,0,0);
        assertNull(f.code(offline,43).endedAt());
        var connection=offline.events().stream().filter(e->"CONNECTION".equals(e.sourceKind())).findFirst().orElseThrow();
        assertEquals("与现场控制系统连接断开",connection.content());assertFalse(connection.alarm());
        assertNull(connection.severity());assertEquals(0,connection.winchSlot());
        var missing=f.fault(3,null,0);assertNull(f.code(missing,43).endedAt());
        assertEquals(original.eventCode(),f.code(missing,43).eventCode());
        var recovered=f.fault(4,0,null);assertNotNull(f.code(recovered,43).endedAt());
    }
    @Test void winchesFollowSystemAndKeepOnlyMappedEquipmentFaultsUntilM3Clears() {
        var f = new Flow();
        assertNull(f.accept(1, true, 0, 0, 1, 0, 0, 0));
        assertTrue(f.previous.winches().stream().allMatch(w -> "RUNNING".equals(w.status())));
        assertNull(f.fault(2, null, 10));
        assertEquals("STANDBY", f.previous.status().systemStatus().name());
        f.fault(3, 1, 10);
        var covered = f.accept(4,true,1,43,4,1,0,0);
        // 本批四台上行反馈均为 1。故障状态与运动反馈分别核对，避免用故障推断停稳。
        assertEquals("UP",covered.latest().status().direction());
        assertTrue(covered.latest().winches().stream().allMatch(w -> "UP".equals(w.direction())&&w.running()));
        assertEquals(List.of("FAULT", "STANDBY", "STANDBY", "FAULT"),
                covered.latest().winches().stream().map(TelemetrySample.WinchSample::status).toList());
        assertNull(f.fault(5, 1, 0));
        assertEquals("STOP",f.previous.status().direction());
        assertTrue(f.previous.winches().stream().allMatch(w -> "STOP".equals(w.direction())&&!w.running()));
        assertEquals(List.of("10", "", "", "43"),
                f.previous.winches().stream().map(TelemetrySample.WinchSample::faultCode).toList());
        assertEquals(2, f.tracker.activePlcFaultCodes("plc").size());
        assertNull(f.fault(6, null, 0));
        assertEquals("10", f.previous.winches().get(0).faultCode());
        var recovered = f.fault(7, 0, 43);
        assertTrue(recovered.latest().winches().stream().allMatch(w -> "STANDBY".equals(w.status()) && w.faultCode().isEmpty()));
        assertTrue(recovered.events().stream().allMatch(e -> e.endedAt() != null));
    }
    @Test void ordinaryTensionAlarmsAreKeptUntilRoundEndIncludingRepeatedCoveredCodes() {
        var f=new Flow();var first=f.code(f.accept(1,true,0,20,1,1,0,0),20);
        assertEquals("NORMAL",first.severity());assertEquals(1,first.winchSlot());
        for(int seq=2;seq<=4;seq++) assertNull(f.accept(seq,true,0,20,1,1,0,0));
        var covered=f.accept(5,true,0,21,1,1,0,0);assertEquals(2,covered.events().size());
        assertEquals(first.eventCode(),f.code(covered,20).eventCode());
        assertNull(f.accept(6,true,0,20,1,1,0,0));
        assertNull(f.accept(7,true,0,0,2,0,0,0));
        var ended=f.accept(8,true,0,20,2,0,1,0);
        assertEquals(2,ended.events().size());assertTrue(ended.events().stream().allMatch(e->e.endedAt()!=null));
        var nextRound=f.accept(9,true,0,20,1,1,0,0);
        assertNotEquals(first.eventCode(),f.code(nextRound,20).eventCode());
    }
    @Test void ordinaryAlarmKeepsItsSeverityAndOriginalClearConditionWhenM3Changes() {
        var f=new Flow();var ordinary=f.code(f.accept(1,true,0,20,1,1,0,0),20);
        assertNull(f.accept(2,true,1,20,4,1,0,0));
        var another=f.accept(3,true,1,28,4,1,0,0);
        var continuing=f.code(another,20);
        assertEquals(ordinary.eventCode(),continuing.eventCode());
        assertEquals("NORMAL",continuing.severity());assertNull(continuing.endedAt());
        assertEquals("SERIOUS",f.code(another,28).severity());
        var clear=f.accept(4,true,0,0,1,1,0,0);
        assertNotNull(f.code(clear,28).endedAt());assertNull(f.code(clear,20).endedAt());
        assertEquals(ordinary.eventCode(),f.code(f.accept(5,true,0,0,2,0,1,0),20).eventCode());
    }
    @Test void standbyTensionCodeNeedsM3AndAbnormalRoundEndClearsOnlyOrdinaryAlarms() {
        var f=new Flow();assertNull(f.fault(1,0,20));
        f.accept(2,true,0,20,1,1,0,0);
        var ended=f.accept(3,true,0,0,2,0,0,1);assertNotNull(f.code(ended,20).endedAt());
        var serious=f.accept(4,true,1,20,2,0,0,1);assertEquals("SERIOUS",f.code(serious,20).severity());
        assertNull(f.code(serious,20).endedAt());
    }
    @Test void restoredSeriousEventsRemainOnePeriodUntilM3ReturnsToZero() {
        var original=new Flow();var events=original.fault(1,1,10).events();
        var restored=new Flow();restored.tracker.restoreEvents("plc",events);
        var next=restored.fault(1,1,15);assertEquals(2,next.events().size());assertNull(restored.code(next,10).endedAt());
        var clear=restored.fault(2,0,0);assertTrue(clear.events().stream().allMatch(e->e.endedAt()!=null));
        var normal=new Flow();var ordinary=normal.accept(1,true,0,20,1,1,0,0).events();
        var normalRestored=new Flow();normalRestored.tracker.restoreEvents("plc",ordinary);
        assertNull(normalRestored.accept(1,true,0,20,1,1,0,0));
        assertEquals(ordinary.get(0).eventCode(),normalRestored.code(normalRestored.accept(2,true,0,0,2,0,1,0),20).eventCode());
    }
    @Test void missingM3AtRoundCompletionRetainsOrdinaryAlarmUntilTheFlagsAreReadable() {
        var f=new Flow();f.accept(1,true,0,20,1,1,0,0);
        assertNull(f.accept(2,true,null,0,2,0,1,0));
        assertNotNull(f.code(f.accept(3,true,0,0,2,0,1,0),20).endedAt());
    }
    @Test void unmappedNonzeroCodesDoNotCreateFaultAlarmsOrClearKnownFaults() {
        var f=new Flow();
        int seq=0;
        for(int code:List.of(14,19,36,44,9118)) {
            assertNull(f.fault(++seq,1,code));
            assertEquals("",f.previous.status().faultCode());
            assertEquals(BigDecimal.valueOf(code),f.previous.status().plcValues().get("faultCode"));
        }
        var first=f.code(f.fault(6,1,10),10);
        assertNull(f.fault(7,1,9118));
        assertEquals("10",f.tracker.activeFaultCodes("plc").get(1));
        assertNull(f.fault(8,1,10),"重复报码没有新增证据，不重复投递");
        var cleared=f.code(f.fault(9,0,10),10);
        assertEquals(first.eventCode(),cleared.eventCode());
        assertEquals(first.revision()+1,cleared.revision());
        assertNotNull(cleared.endedAt());
        var old=new Event("old-unknown","plc",null,"FAULT/9118","PLC",9118,0,"系统","PLC故障",true,"SERIOUS",first.firstObservedAt(),null,1,null,null);
        assertFalse(old.alarm());assertNull(old.severity());assertFalse(old.content().contains("故障"));
        var restored=new Flow();restored.tracker.restoreEvents("plc",List.of(old));assertNull(restored.fault(1,1,9118));
    }
    @Test void maintenanceDisconnectDoesNotCreateNetworkAttentionAndPreservesFaults() {
        var f=new Flow();var entering=f.accept(1,true,1,28,3,0,0,0);
        assertNull(f.code(entering,28).endedAt());
        for(int seq=2;seq<=5;seq++) {
            assertNull(f.accept(seq,false,0,0,2,0,0,0));
            assertEquals(com.company.project.domain.bo.SystemRealtimeStatusBo.Status.MAINTENANCE,f.previous.status().systemStatus());
        }
        assertEquals("28",f.tracker.activeFaultCodes("plc").get(1));
        assertEquals(1,f.writes.size());
    }
    @Test void steadyStandbyAndOfflineKeepOnlyConnectionTransitions() {
        var f=new Flow();
        for(int seq=1;seq<=120;seq++)assertNull(f.fault(seq,0,0));
        assertEquals(120,f.previous.sequence());
        var opened=f.accept(121,false,null,null,2,0,0,0).events().get(0);
        assertEquals("CONNECTION",opened.sourceKind());
        for(int seq=122;seq<=240;seq++)assertNull(f.accept(seq,false,null,null,2,0,0,0));
        assertFalse(f.previous.status().online());
        var closed=f.fault(241,0,0).events().get(0);
        assertEquals(opened.eventCode(),closed.eventCode());
        assertNotNull(closed.endedAt());
        assertNull(f.fault(242,0,0));
        assertEquals(2,f.writes.size());
    }
    @Test void repeatedFaultObservationsDoNotWriteAgain() {
        var f=new Flow();
        f.fault(1,0,0);
        assertNull(f.accept(2,true,0,0,1,1,0,0));
        assertNull(f.fault(3,0,0));
        assertNull(f.fault(4,0,0));
        assertNull(f.accept(5,true,0,0,2,0,1,0));
        var fault=f.fault(6,1,10);
        assertNull(f.fault(7,1,10));
        var recovered=f.fault(8,0,0);
        assertEquals(f.code(fault,10).eventCode(),f.code(recovered,10).eventCode());
        assertNotNull(f.code(recovered,10).endedAt());
    }
}
