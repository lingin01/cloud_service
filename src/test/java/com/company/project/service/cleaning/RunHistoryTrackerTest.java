package com.company.project.service.cleaning;

import com.company.project.config.PlcAccessProperties;
import com.company.project.domain.bo.*;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.PlcAcquisition;
import com.company.project.domain.bo.plc.PlcReadGroup;
import com.company.project.domain.bo.telemetry.RunHistoryBo.*;
import org.junit.jupiter.api.Test;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class RunHistoryTrackerTest extends HistorySpoolTestSupport {
    private static final Instant TIME=Instant.parse("2026-10-26T15:59:58Z");
    private static BigDecimal n(String value){return new BigDecimal(value);}
    private static PlcDeviceSnapshotBo.Point point(String field,int index,String value) {
        int slot=field.equals("ropeTension")?(index-1)/2+1:index;
        return new PlcDeviceSnapshotBo.Point(field+index,field,index,field.equals("ropeTension")?"S"+index:"",
                field.equals("ropeTension")?"S"+index:"","W"+slot,field.equals("ropeTension")||field.equals("winchTorque")?"kg":"",
                BigDecimal.ONE,n(value),true);
    }
    static PlcDeviceSnapshotBo raw(long seq,boolean online,int active,int abnormal,int end,String height,int state,int fault) {
        List<PlcDeviceSnapshotBo.Point> points=new ArrayList<>();
        points.add(point("systemState",1,Integer.toString(state)));
        points.add(point("automaticCycleActive",1,Integer.toString(active)));
        points.add(point("cycleAbnormal",1,Integer.toString(abnormal)));
        points.add(point("cycleAbnormalEnd",1,Integer.toString(end)));
        points.add(point("faultCode",1,Integer.toString(fault)));
        points.add(point("fault",1,fault==0?"0":"1"));
        for(int i=1;i<=4;i++) {
            points.add(point("winchUp",i,active==1?"1":"0"));
            points.add(point("winchDown",i,"0"));points.add(point("winchHeight",i,height));
            points.add(point("axisRunSeconds",i,Long.toString(seq)));
            points.add(point("winchTorque",i,"80"));
        }
        for(int i=1;i<=8;i++)points.add(point("ropeTension",i,Integer.toString(100+i)));
        return new PlcDeviceSnapshotBo("plc",online,seq,TIME.plusSeconds(seq),points);
    }
    static PlcAccessProperties.Device travelConfig() {
        var config=new PlcAccessProperties.Device();
        config.setHeightMin(BigDecimal.ONE);config.setHeightMax(n("27"));
        return config;
    }
    private static final class Flow {
        final RunHistoryTracker tracker=new RunHistoryTracker();
        final CleaningDeviceConverter converter=new CleaningDeviceConverter();
        final PlcAccessProperties.Device config=travelConfig();
        final List<Write> writes=new ArrayList<>();
        TelemetrySample previous;
        void accept(long seq,boolean online,int active,int abnormal,int end,String height,int state,int fault) {
            var raw=raw(seq,online,active,abnormal,end,height,state,fault);
            var sample=converter.toRealtime(raw,previous);
            tracker.accept(raw,sample,config,Map.of(),writes::add);previous=sample;
        }
        void accept(long seq,int active,int abnormal,int end,String height) {accept(seq,true,active,abnormal,end,height,1,0);}
    }

    // 走与现场相同的独立明细和断点路径。活动轮查断点，结轮查提交给历史队列的记录。
    private final class Round {
        final RunHistoryTracker tracker=new RunHistoryTracker();
        final CleaningDeviceConverter converter=new CleaningDeviceConverter();
        final ForceDisplayResolver forces=new ForceDisplayResolver();
        final PlcAccessProperties.Device config=travelConfig();
        final List<Write> writes=new ArrayList<>();
        final ForceDetailSpool spool;
        TelemetrySample previous;
        int seq;
        Round() {
            config.setConfigurationVersion(1L);
            config.setHeightMax(n("2"));
            spool=new ForceDetailSpool(new ObjectMapper().findAndRegisterModules(),directory.resolve(UUID.randomUUID().toString()).toString());
            tracker.setDetailSpool(spool);
            tracker.enableIndependentAutoDetail();
        }
        void send(String height,int direction) { send(height,direction,true,1,0,0); }
        void send(String height,int direction,boolean online,int state,int fault,int end) {
            var input=raw(++seq,online,direction==0?0:1,fault==0?0:1,end,height==null?"0":height,state,fault);
            if(height==null) input=new PlcDeviceSnapshotBo("plc",online,seq,input.sampledAt(),
                    input.points().stream().filter(p->!"winchHeight".equals(p.field())).toList());
            var batch=HistoryTestBatch.travel(input,direction);
            var sample=forces.apply(batch,converter.toRealtime(batch,previous,config),previous,HistoryTestBatch.FORCES);
            // 现场故障位和报码走独立告警组。用上一批运行上下文关联轮次。
            var alarmPoints=batch.points().stream().filter(p->Set.of("fault","faultCode").contains(p.field())).toList();
            var alarm=new PlcDeviceSnapshotBo("plc",online,seq,batch.sampledAt(),alarmPoints,online,batch.sampledAt(),
                    new PlcAcquisition(PlcAcquisition.Group.ALARM,"history-test",1L,null,Set.of(PlcReadGroup.FAULT_STATUS),null,1L));
            tracker.acceptAlarm(alarm,previous,config,null,true,writes::add);
            tracker.accept(batch,sample,config,Map.of(),false,null,false,0L,null,writes::add);
            previous=sample;
        }
        void start(){send("1",0);send("1",0);send("1.1",1);}
        Run active(){return Objects.requireNonNull(spool.loadTracking("plc").active(),"应有活动轮断点").snapshot();}
        List<Run> records(){return writes.stream().map(Write::run).filter(Objects::nonNull).toList();}
        Run last(){var saved=records();return saved.get(saved.size()-1);}
        int finish(){
            for(int i=12;i<=20;i++) send(BigDecimal.valueOf(i,1).toPlainString(),1);
            int top=seq;
            for(int i=19;i>=10;i--) send(BigDecimal.valueOf(i,1).toPlainString(),-1);
            for(int i=0;i<122;i++) send("1",0);
            assertEquals("NORMAL_COMPLETED",last().result());
            assertNull(spool.loadTracking("plc").active());
            return top;
        }
    }

    @Test void oneMeasuredRoundHasOneIdentityAndStoresUpwardFrames() {
        Round f=new Round();f.start();
        String code=f.active().recordCode();
        f.finish();
        // 到顶先归档上行，返程完成后更新同一轮。两次投递分别核对原因和身份。
        assertEquals(List.of("ASCENT_ARCHIVED","TRAVEL_COMPLETED"),f.records().stream().map(Run::endReason).toList());
        assertEquals(Set.of(code),new HashSet<>(f.records().stream().map(Run::recordCode).toList()));
        var frames=f.writes.stream().flatMap(w->w.additionalFrames().stream())
                .filter(frame->frame.selections().containsKey(1)).toList();
        assertTrue(frames.stream().anyMatch(frame->n("1.5").compareTo(frame.selections().get(1).plotHeight())==0
                && n("1.5").compareTo(frame.sample().winches().get(0).heightMeters())==0));
    }
    @Test void terminationBitWhileStoppedMidTravelKeepsTheRoundPaused() {
        Round f=new Round();f.start();String code=f.active().recordCode();
        f.send("1.1",0,true,1,0,1);
        assertEquals(code,f.active().recordCode());
        assertNull(f.active().result());assertTrue(f.records().isEmpty());
        f.send("1.2",1);assertEquals(code,f.active().recordCode());
    }
    @Test void firstContactCannotInventARoundAndOnlyShortConfirmedReconnectContinuesIt() {
        Round f=new Round();f.send("1.5",1);
        assertFalse(f.tracker.hasActiveRun("plc"));assertTrue(f.records().isEmpty());
        f.start();String first=f.active().recordCode();
        f.send(null,0,false,1,0,0);
        assertNull(f.active().result());
        f.send("1.2",1);f.send("1.3",1);
        assertEquals(first,f.active().recordCode());
        f.send(null,0,false,1,0,0);
        f.tracker.expire(TIME.plusSeconds(7200),f.writes::add);
        assertEquals(first,f.last().recordCode());assertEquals("INTERRUPTED",f.last().state());
        assertEquals("PLC_DISCONNECTED",f.last().endReason());assertNull(f.last().result());
        f.seq=15000;f.send("1.5",1);assertFalse(f.tracker.hasActiveRun("plc"));
        f.start();assertNotEquals(first,f.active().recordCode());
    }
    @Test void maintenanceHasRealtimeOnlyAndPersistsWhenDisconnected() {
        Flow f=new Flow();f.accept(1,true,0,0,0,"0",3,0);f.accept(2,true,1,0,0,"1",3,0);
        assertTrue(f.writes.stream().allMatch(w->w.run()==null&&w.frame()==null));
        f.accept(3,false,0,0,0,"1",3,0);
        assertEquals(SystemRealtimeStatusBo.Status.MAINTENANCE,f.previous.status().systemStatus());
        assertFalse(f.previous.status().online());
    }
    @Test void persistentPlcFaultIsSeriousAndNotAnAutomaticRoundEnd() {
        Round f=new Round();f.start();
        f.send("1.2",1);
        Run before=f.active();
        assertTrue(before.motionMillis().getOrDefault("SYSTEM",0L)>0);
        f.send("1.2",0,true,4,15,0);
        f.send("1.2",0,true,4,15,1);
        f.send("1.2",0,true,4,15,0);
        var alarms=f.writes.stream().flatMap(w->w.events().stream()).filter(Event::alarm).toList();
        assertEquals(1,alarms.stream().map(Event::eventCode).distinct().count());
        assertEquals("SERIOUS",alarms.get(0).severity());
        assertTrue(alarms.stream().allMatch(e->e.endedAt()==null));
        Run stopped=f.active();
        assertEquals(before.recordCode(),stopped.recordCode());
        assertEquals(before.motionMillis(),stopped.motionMillis(),"故障停机期间不累计运动时间");
        assertNull(stopped.result());
        assertTrue(f.records().isEmpty());
    }
    @Test void motorFaultAfterRecoveryBelongsOnlyToTheRoundWhereItRecurs() {
        Round f=new Round();
        f.start();
        String first=f.active().recordCode();
        f.send("1.2",1);
        f.send("1.3",1);
        f.send("1.3",0,true,4,10,0);
        f.send("1.3",0,true,4,10,1);
        f.send("1.3",0);
        // 第一次故障解除后提前返回底部。
        f.send("1.2",-1);
        f.send("1.1",-1);
        f.send("1",-1);
        f.send("1",0,true,2,0,0);
        var returned=f.last();
        assertEquals(first,returned.recordCode());
        assertEquals("ABNORMAL_ENDED",returned.result());
        assertEquals("EARLY_RETURN",returned.endReason());

        // 第二轮同一报码再次出现，复位后完成往返。
        f.start();
        String second=f.active().recordCode();
        assertNotEquals(first,second);
        f.send("1.1",0,true,4,10,0);
        f.send("1.1",0);
        f.finish();
        assertEquals(second,f.last().recordCode());
        var closed=f.writes.stream().flatMap(w->w.events().stream())
                .filter(e->Integer.valueOf(10).equals(e.faultCode()) && e.endedAt()!=null).toList();
        assertEquals(List.of(first,second),closed.stream().map(Event::recordCode).toList());
        assertNotEquals(closed.get(0).eventCode(),closed.get(1).eventCode());
        assertEquals(Set.of(closed.get(0).eventCode()),returned.eventCodes());
        assertEquals(Set.of(closed.get(1).eventCode()),f.last().eventCodes());
    }
    @Test void maintenanceReportedAtStoppedCycleBoundaryDoesNotCreateAnAbnormalResult() {
        Round f=new Round();f.start();f.send("1.1",0,true,3,0,0);
        assertNull(f.last().result());
        assertEquals("MAINTENANCE_SWITCH",f.last().endReason());
        assertEquals("INTERRUPTED",f.last().state());
    }
    @Test void plcFaultCodeIsAssociatedWithTheRoundWhileActualTravelDecidesTheResult() {
        for(int end:List.of(0,1)) {
            Round f=new Round();f.start();
            f.send("1.1",0,true,4,15,end);
            Run running=f.active();
            Event fault=f.writes.stream().flatMap(w->w.events().stream()).filter(Event::alarm).findFirst().orElseThrow();
            assertNull(running.result());assertTrue(f.records().isEmpty());
            assertEquals(15,fault.faultCode());assertEquals(running.recordCode(),fault.recordCode());
            assertTrue(running.eventCodes().contains(fault.eventCode()));
            f.finish();
            assertTrue(f.last().eventCodes().contains(fault.eventCode()));
            assertFalse(f.last().hadAbnormal());assertFalse(f.last().hadAbnormalEnd());
        }
    }
    @Test void totalFaultBitControlsDetailsAndClearsRetainedCodeWithoutLosingRawFacts() {
        var tracker=new RunHistoryTracker();var converter=new CleaningDeviceConverter();
        List<Write> writes=new ArrayList<>();
        var idle=withTotalFault(raw(1,true,0,0,0,"0",2,15),"0");
        var sample=converter.toRealtime(idle,null);
        tracker.accept(idle,sample,null,Map.of(),writes::add);
        assertEquals("",sample.status().faultCode());assertTrue(sample.winches().stream().allMatch(w->w.faultCode().isEmpty()));
        assertEquals(0,n("15").compareTo(sample.status().plcValues().get("faultCode")));
        assertTrue(writes.isEmpty(),"M3=0 must not turn a retained D3 into an active alarm");
        var failed=withTotalFault(raw(2,true,0,0,0,"0",4,15),"1");
        var active=converter.toRealtime(failed,sample);tracker.accept(failed,active,null,Map.of(),writes::add);
        assertEquals("15",active.status().faultCode());assertEquals(1,writes.get(0).events().size());
        assertEquals(1,writes.get(0).events().get(0).winchSlot());assertNull(writes.get(0).events().get(0).endedAt());
        var cleared=withTotalFault(raw(3,true,0,0,0,"0",2,15),"0");
        tracker.accept(cleared,converter.toRealtime(cleared,active),null,Map.of(),writes::add);
        assertNotNull(writes.get(1).events().get(0).endedAt(),"M3 reset ends the active fault even when D3 is retained");
    }
    @Test void missingTotalFaultBitDoesNotClearAnExistingFault() {
        var tracker=new RunHistoryTracker();var converter=new CleaningDeviceConverter();List<Write> writes=new ArrayList<>();
        var first=raw(1,true,0,0,0,"0",4,43);var sample=converter.toRealtime(first,null);
        tracker.accept(first,sample,null,Map.of(),writes::add);
        var second=withTotalFault(raw(2,true,0,0,0,"0",4,43),null);
        tracker.accept(second,converter.toRealtime(second,sample),null,Map.of(),writes::add);
        assertEquals(1,writes.size());
        assertNull(writes.get(0).events().get(0).endedAt());
    }
    @Test void totalFaultWithoutDetailedCodeDoesNotInventADeviceCause() {
        var tracker=new RunHistoryTracker();var converter=new CleaningDeviceConverter();List<Write> writes=new ArrayList<>();
        var raw=withTotalFault(raw(1,true,0,0,0,"0",4,0),"1");
        tracker.accept(raw,converter.toRealtime(raw,null),null,Map.of(),writes::add);
        assertTrue(writes.stream().flatMap(w->w.events().stream()).noneMatch(e->e.winchSlot()!=0||e.faultCode()!=null));
    }
    private static PlcDeviceSnapshotBo withTotalFault(PlcDeviceSnapshotBo raw,String value) {
        var points=new ArrayList<>(raw.points().stream().filter(p->!"fault".equals(p.field())).toList());
        if(value!=null)points.add(point("fault",1,value));
        return new PlcDeviceSnapshotBo(raw.deviceId(),raw.online(),raw.sequence(),raw.sampledAt(),points);
    }
    @Test void encoderFormulaIsContinuousAndLocalSpeedUsesTimerDeltas() {
        assertEquals(0,n("12.516").compareTo(CleaningDeviceConverter.height(n("98314"),n("10"))));
        assertEquals(0,n("25.7988").compareTo(CleaningDeviceConverter.height(n("196618"),n("10"))));
        Flow f=new Flow();f.accept(1,0,0,0,"0");f.accept(2,1,0,0,"10");
        f.accept(3,1,0,0,"10.1");
        assertEquals(0,n("6").compareTo(f.previous.winches().get(0).speed()));
        assertEquals(0,n("203").compareTo(f.previous.winches().get(0).totalTension()));
        assertEquals(0,n("836").compareTo(f.previous.systemTotalTension()));
    }
    @Test void speedUsesAxisSecondsAndRebasesAfterStopping() {
        var converter=new CleaningDeviceConverter();
        var first=withAxisSeconds(raw(1,true,1,0,0,"10",1,0),"1");
        var a=converter.toRealtime(first,null);assertNull(a.winches().get(0).speed());
        var b=converter.toRealtime(withAxisSeconds(raw(2,true,1,0,0,"10.2",1,0),"3"),a);
        assertEquals(0,n("6").compareTo(b.winches().get(0).speed()),"use two PLC seconds rather than one backend timestamp second");
        var stop=converter.toRealtime(withAxisSeconds(raw(3,true,0,0,0,"10.2",2,0),"0"),b);
        var restart=converter.toRealtime(withAxisSeconds(raw(4,true,1,0,0,"11",1,0),"1"),stop);
        assertNull(restart.winches().get(0).speed());
        var next=converter.toRealtime(withAxisSeconds(raw(5,true,1,0,0,"11.1",1,0),"2"),restart);
        assertEquals(0,n("6").compareTo(next.winches().get(0).speed()));
    }
    private static PlcDeviceSnapshotBo withAxisSeconds(PlcDeviceSnapshotBo raw,String value) {
        var points=raw.points().stream().map(p->"axisRunSeconds".equals(p.field())?point(p.field(),p.index(),value):p).toList();
        return new PlcDeviceSnapshotBo(raw.deviceId(),raw.online(),raw.sequence(),raw.sampledAt(),points);
    }
    @Test void failedInboxAppendRetriesIdenticalMutationAndOldTimestampsAreAccepted() {
        var tracker=new RunHistoryTracker();var converter=new CleaningDeviceConverter();
        var config=travelConfig();
        var zero=raw(1,true,0,0,0,"1",1,0);tracker.accept(zero,converter.toRealtime(zero,null),config,Map.of(),w->{});
        // 用真实需要投递的故障变化触发写入。
        var begin=raw(2,true,0,0,0,"1",4,15);var sample=converter.toRealtime(begin,null);
        List<Write> attempts=new ArrayList<>();
        assertThrows(IllegalStateException.class,()->tracker.accept(begin,sample,config,Map.of(),w->{attempts.add(w);throw new IllegalStateException("disk");}));
        tracker.accept(begin,sample,config,Map.of(),attempts::add);
        assertEquals(2,attempts.size());
        assertEquals(15,attempts.get(1).events().get(0).faultCode());
        assertSame(attempts.get(0),attempts.get(1));
        assertSame(sample,attempts.get(1).latest());
    }
    @Test void faultChangesBetweenHeightNodesKeepDiagnosticEvidence() {
        Round f=new Round();f.start();f.send("1.1",0,true,1,15,0);
        var fault=f.writes.stream().flatMap(w->w.events().stream()).filter(e->Integer.valueOf(15).equals(e.faultCode())).findFirst().orElseThrow();
        assertNull(f.active().result());
        f.send("1.1",0);
        assertTrue(f.writes.stream().flatMap(w->w.events().stream()).anyMatch(e->fault.eventCode().equals(e.eventCode())&&e.endedAt()!=null));
    }
    @Test void downwardAndStoppedBatchesDoNotBecomeUpwardRepresentatives() {
        Round f=new Round();f.start();int top=f.finish();
        var selected=f.writes.stream().flatMap(w->w.additionalFrames().stream()).filter(frame->!frame.selections().isEmpty()).toList();
        assertFalse(selected.isEmpty());
        assertTrue(selected.stream().allMatch(frame->frame.sequence()<=top));
    }
    @Test void missingHeightDoesNotCreateAnUnobservedUpwardSample() {
        Round f=new Round();f.start();
        long before=f.active().measures().get("W1/HEIGHT").count();
        f.send(null,1);
        assertTrue(before>0);
        assertEquals(before,f.active().measures().get("W1/HEIGHT").count());
        f.send("1.2",1);
        assertTrue(Boolean.TRUE.equals(f.active().configuration().get("hasDataGap")));
        assertNull(f.active().result());
    }
    @Test void restoringStateRetainsMaintenanceButNeverClaimsConnectionAndAcceptsNewSequenceOrigin() {
        var store=new CleaningSystemState();var converter=new CleaningDeviceConverter();
        store.restore(converter.toRealtime(raw(999,true,0,0,0,"0",3,0),null));
        assertEquals(SystemRealtimeStatusBo.Status.MAINTENANCE,store.latest("plc").orElseThrow().status().systemStatus());
        assertFalse(store.latest("plc").orElseThrow().status().online());
        var current=converter.toRealtime(raw(1,true,0,0,0,"0",2,0),store.latest("plc").orElseThrow());
        assertTrue(store.update(current));assertTrue(store.latest("plc").orElseThrow().status().online());
    }
}
