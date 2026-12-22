package com.company.project.service.cleaning;

import com.company.project.domain.bo.*;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Write;
import com.company.project.domain.bo.telemetry.RunHistoryBo.DetailMotion;
import com.company.project.domain.bo.telemetry.RunHistoryBo.SavedFrame;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** Total direction and local directions are independent PLC facts. No field connections. */
class LatestDirectionFeedbackTest {
    private static PlcDeviceSnapshotBo replace(PlcDeviceSnapshotBo raw,String field,int index,Integer value,boolean valid) {
        var points=new ArrayList<>(raw.points());points.removeIf(p->field.equals(p.field())&&p.index()==index);
        points.add(new PlcDeviceSnapshotBo.Point(field+index,field,index,"","","","",BigDecimal.ONE,
                value==null?null:BigDecimal.valueOf(value),valid));
        return new PlcDeviceSnapshotBo(raw.deviceId(),raw.online(),raw.sequence(),raw.sampledAt(),points);
    }
    private static PlcDeviceSnapshotBo direction(long seq,int active,int up,int down) {
        var raw=RunHistoryTrackerTest.raw(seq,true,active,0,0,"1.4",1,0);
        raw=replace(raw,"cycleCompleted",1,0,true);
        raw=replace(raw,"systemUp",1,up,true);
        return replace(raw,"systemDown",1,down,true);
    }
    @Test void totalDirectionUsesItsOwnFeedbackAndD202CannotOverrideIt() {
        var raw=direction(1,1,0,1);
        raw=replace(raw,"systemDirectionRaw",1,999,true);
        raw=replace(raw,"winchUp",2,0,true);raw=replace(raw,"winchDown",2,1,true);
        raw=replace(raw,"winchUp",3,0,true);
        var sample=new CleaningDeviceConverter().toRealtime(raw,null);
        assertEquals("DOWN",sample.status().direction());
        assertEquals(List.of("UP","DOWN","STOP","UP"),sample.winches().stream().map(TelemetrySample.WinchSample::direction).toList());
        assertEquals(BigDecimal.ZERO,sample.status().plcValues().get("systemUp"));
        assertEquals(BigDecimal.ONE,sample.status().plcValues().get("systemDown"));
        assertEquals(new BigDecimal("999"),sample.status().plcValues().get("systemDirectionRaw"));
    }
    @Test void bothInactiveIsStopBothActiveOrMissingIsUnknownWithoutLocalFallback() {
        for(int[] pair:List.of(new int[]{1,0},new int[]{0,1},new int[]{0,0},new int[]{1,1})) {
            String expected=pair[0]==pair[1]?(pair[0]==0?"STOP":"UNKNOWN"):(pair[0]==1?"UP":"DOWN");
            assertEquals(expected,new CleaningDeviceConverter().toRealtime(direction(1,1,pair[0],pair[1]),null).status().direction());
        }
        var invalid=replace(direction(1,1,1,0),"systemUp",1,null,false);
        assertEquals("UNKNOWN",new CleaningDeviceConverter().toRealtime(invalid,null).status().direction());
        var missing=new PlcDeviceSnapshotBo(invalid.deviceId(),true,1,invalid.sampledAt(),invalid.points().stream().filter(p->!p.field().equals("systemDown")).toList());
        assertEquals("UNKNOWN",new CleaningDeviceConverter().toRealtime(missing,null).status().direction());
    }
    @Test void individualDirectionDrivesSpeedIndependentlyOfTotalDirection() {
        var converter=new CleaningDeviceConverter();var first=direction(1,1,0,0);var previous=converter.toRealtime(first,null);
        var second=direction(2,1,0,0);
        var points=second.points().stream().map(p->p.field().equals("winchHeight")
                ?new PlcDeviceSnapshotBo.Point(p.pointId(),p.field(),p.index(),p.ropeId(),p.sensorId(),p.winchId(),p.unit(),p.activeValue(),new BigDecimal("1.5"),true):p).toList();
        var sample=converter.toRealtime(new PlcDeviceSnapshotBo(second.deviceId(),true,second.sequence(),second.sampledAt(),points),previous);
        assertEquals("STOP",sample.status().direction());
        assertTrue(sample.winches().stream().allMatch(w->"UP".equals(w.direction())&&w.speedValid()&&w.speed().compareTo(new BigDecimal("6"))==0));
    }
    @Test void actualTravelDrivesHistorySamplingRegardlessOfTotalUp() {
        var tracker=new RunHistoryTracker();var converter=new CleaningDeviceConverter();List<Write> writes=new ArrayList<>();TelemetrySample previous=null;
        var config=RunHistoryTrackerTest.travelConfig();
        config.setConfigurationVersion(1L);
        config.setHeightMax(new BigDecimal("1.6"));
        var forces=new ForceDisplayResolver();
        String[] heights={"1","1.2","1.4","1.6","1.4","1.2","1"};
        // 第七秒回到底部，保持超过两分钟才能读取结轮明细。
        for(int seq=1;seq<=128;seq++) {
            var raw=direction(seq,seq==1?0:1,seq==3?1:0,seq==2?1:0);
            String height=seq<=heights.length?heights[seq-1]:"1";
            var points=new ArrayList<>(raw.points().stream().map(p->p.field().equals("winchHeight")
                    ?new PlcDeviceSnapshotBo.Point(p.pointId(),p.field(),p.index(),p.ropeId(),p.sensorId(),
                        p.winchId(),p.unit(),p.activeValue(),new BigDecimal(height),true):p).toList());
            // 首个上行点尚无同向相邻帧，用同批速度反馈确认每秒 0.2 m 的行程。
            var speed=seq>1 && seq<=7?BigDecimal.valueOf(12):BigDecimal.ZERO;
            for(int slot=1;slot<=4;slot++) points.add(new PlcDeviceSnapshotBo.Point("speed"+slot,
                    "winchSpeed",slot,null,null,"W"+slot,"m/min",BigDecimal.ONE,speed,true));
            raw=new PlcDeviceSnapshotBo(raw.deviceId(),raw.online(),raw.sequence(),raw.sampledAt(),points);
            if(seq==5)raw=replace(raw,"systemUp",1,null,false);
            if(seq==6)raw=replace(raw,"cycleCompleted",1,1,true);
            raw=HistoryTestBatch.travel(raw,seq==1 || seq>7?0:seq<=4?1:-1);
            var sample=forces.apply(raw,converter.toRealtime(raw,previous),previous,HistoryTestBatch.FORCES);
            tracker.accept(raw,sample,config,Map.of(),writes::add);previous=sample;
        }
        var frames=writes.stream().flatMap(w->w.additionalFrames().stream())
                .filter(f->f.detailPoints().values().stream().anyMatch(p->p.motion()==DetailMotion.UP)).toList();
        assertEquals(List.of(2L,3L,4L),frames.stream().map(SavedFrame::sequence).toList());
        var run=writes.get(writes.size()-1).run();
        assertEquals("NORMAL_COMPLETED",run.result());
        assertEquals(3,run.measures().get("SYSTEM/BATCH").count());
    }
}
