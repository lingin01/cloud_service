package com.company.project.service.cleaning;
import com.company.project.infrastructure.logging.MaintenanceLog;

import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class EncoderHealthTest {
    private boolean stable;
    private final EncoderHealth health=new EncoderHealth();
    private TelemetrySample observe(int second,int first,int third,boolean moving) {
        var at=Instant.EPOCH.plusSeconds(second);
        var axes=new ArrayList<TelemetrySample.WinchSample>();
        var points=new ArrayList<PlcDeviceSnapshotBo.Point>();
        for(int i=1;i<=3;i++) {
            BigDecimal v=BigDecimal.valueOf(i==3?third:first);
            axes.add(new TelemetrySample.WinchSample("W"+i,v.movePointLeft(2),null,null,true,moving,"",
                    BigDecimal.TEN,true,true,false,"",moving?"UP":"STOP",2));
            points.add(new PlcDeviceSnapshotBo.Point("E"+i,"encoderCount",i,null,null,"W"+i,"count",null,v,true,v,at));
        }
        var sample=new TelemetrySample("A",second,at,List.of(),axes,null,null,null,null,null,null,false,0,0,null);
        health.observe(new PlcDeviceSnapshotBo("A",true,second,at,points),sample,stable);
        return sample;
    }
    @Test void intermittentNonzeroCountsDoNotEndTheEpisodeUntilStable() {
        stable=true;
        var first=health.transitions("r",observe(0,100,0,false)).get(0);
        var seen=observe(3,100,109,false);
        assertFalse(health.forHistory(seen).winches().get(2).heightValid());
        assertTrue(health.transitions("r",seen).get(0).sourceKey().endsWith("REAPPEARED"));
        assertTrue(health.transitions("r",observe(4,100,0,false)).stream()
                .noneMatch(e->e.sourceKey().endsWith("ZERO_OFFLINE")));
        var next=observe(5,100,111,false);
        assertFalse(health.forHistory(next).winches().get(2).heightValid());
        var end=observe(6,100,111,false);
        var events=health.transitions("r",end);
        assertEquals(List.of("ENCODER/3/STABLE","ENCODER/3/RECOVERED"),events.stream().map(e->e.sourceKey()).toList());
        assertTrue(events.get(1).eventCode().startsWith(first.eventCode().split("/")[0]));
        assertTrue(health.forHistory(end).winches().get(2).heightValid());
    }

    @Test void staticCountsAreNormalUntilMovementConfirmsFreezeAndRecoveryIsLoggedOnce() {
        observe(0,100,101,false);
        assertTrue(health.transitions("r",observe(3,100,101,false)).isEmpty());
        assertTrue(health.transitions("r",observe(4,110,101,true)).isEmpty());
        assertTrue(health.transitions("r",observe(6,111,101,true)).isEmpty());
        var s=observe(7,112,101,true);
        assertEquals("ENCODER/3/FROZEN",health.transitions("r",s).get(0).sourceKey());
        assertTrue(health.transitions("r",s).isEmpty());
        assertNotNull(s.winches().get(2).heightMeters());
        var historical=health.forHistory(s).winches().get(2);
        assertFalse(historical.heightValid());
        assertEquals(new BigDecimal("1.01"),historical.heightMeters());
        assertTrue(s.winches().get(2).heightValid());
        var projected=health.forDisplayOrDetail(s).winches().get(2);
        assertFalse(projected.heightValid());assertNull(projected.heightMeters());assertEquals(BigDecimal.TEN,projected.torqueKg());
        assertTrue(health.transitions("r2",s).isEmpty());
        var recovered=observe(8,113,102,true);
        assertEquals("ENCODER/3/RECOVERED",health.transitions("r2",recovered).get(0).sourceKey());
        assertTrue(health.forDisplayOrDetail(recovered).winches().get(2).heightValid());
    }
    @Test void zeroDebounceAndRestartKeepOneEpisodeAndExcludeUnknownTime() throws Exception {
        var first=health.transitions("r",observe(0,100,0,false)).get(0);
        assertFalse(first.faultDetails().containsKey("knownOfflineMs"));
        assertTrue(health.transitions("r",observe(2,100,0,false)).isEmpty());
        var offline=health.transitions("r",observe(3,100,0,false)).get(0);
        assertEquals("ENCODER/3/ZERO_OFFLINE",offline.sourceKey());
        assertEquals(3000,offline.faultDetails().get("knownOfflineMs").intValueExact());
        var json=new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
        health.restore(json.readValue(json.writeValueAsBytes(health.checkpoint()),EncoderHealth.State.class));
        assertEquals("ENCODER/3/RESUMED",health.transitions("r2",observe(40,100,0,false)).get(0).sourceKey());
        var end=health.transitions("r2",observe(42,100,103,false)).get(0);
        var text=MaintenanceLog.encoder(end,"20261206005");
        assertTrue(text.contains("已观测掉线 5秒") && text.contains("切回本机高度") && text.contains("缺口不计入"));
        assertFalse(text.contains(end.eventCode()));
        assertEquals(5000,end.faultDetails().get("knownOfflineMs").intValueExact());
        assertEquals(BigDecimal.ONE,end.faultDetails().get("hasUnknownGap"));
        assertEquals(first.content().split("事件=")[1].split(" ")[0],end.content().split("事件=")[1].split(" ")[0]);
    }

    @Test void stationaryTimeNeverCountsAndAllMovingAxesCanFreezeTogether() {
        observe(0,100,100,false);
        observe(3,100,100,true);
        observe(5,100,100,false);
        observe(6,100,100,true);
        assertTrue(health.transitions("r",observe(8,100,100,true)).isEmpty());
        var stopped=observe(9,100,100,true);
        assertEquals(3,health.transitions("r",stopped).size());
        assertTrue(health.forHistory(stopped).winches().stream().noneMatch(TelemetrySample.WinchSample::heightValid));
        assertTrue(health.transitions("r",observe(10,100,100,false)).isEmpty());
        var events=health.transitions("r",observe(11,100,101,true));
        assertEquals(2,events.stream().filter(e->e.sourceKey().endsWith("/REFERENCE")).count());
        assertEquals(1,events.stream().filter(e->e.sourceKey().endsWith("/RECOVERED")).count());
    }

    @Test void aRepeatedPointCannotConfirmAnOutageAndTheBoundaryIsInclusive() {
        var base=observe(0,100,0,false);
        health.transitions("r",base);
        for(int ms:new int[]{2999,3000,3001}) {
            var now=Instant.EPOCH.plusMillis(ms);
            var pointAt=ms==3000?Instant.EPOCH.plusMillis(2999):ms==3001?Instant.EPOCH.plusMillis(3000):now;
            var sample=new TelemetrySample("A",ms,now,List.of(),base.winches(),null,null,null,null,null,null,false,0,0,null);
            var raw=new PlcDeviceSnapshotBo("A",true,ms,now,List.of(new PlcDeviceSnapshotBo.Point(
                    "E3","encoderCount",3,null,null,"W3","count",null,BigDecimal.ZERO,true,BigDecimal.ZERO,pointAt)));
            health.observe(raw,sample);
            var offline=health.transitions("r",sample).stream().filter(e->e.sourceKey().endsWith("/ZERO_OFFLINE")).toList();
            assertEquals(ms==3001?1:0,offline.size());
            if(!offline.isEmpty()) assertEquals(3000,offline.get(0).faultDetails().get("knownOfflineMs").intValueExact());
        }
    }

    @Test void shortZerosDoNotAccumulate() {
        for(int i=0;i<6;i+=2) {
            health.transitions("r",observe(i,100,0,false));
            var e=health.transitions("r",observe(i+1,100,101,false)).get(0);
            assertFalse(e.faultDetails().containsKey("knownOfflineMs"));
        }
    }

    @Test void expiredAndZeroCountsCannotSupplyAHeightEvenIfConversionStillLooksValid() {
        var sample=observe(8,110,125,true);
        var at=sample.sampledAt();
        var points=new ArrayList<PlcDeviceSnapshotBo.Point>();
        for (int i=1;i<=3;i++) {
            var count=i==2?BigDecimal.ZERO:BigDecimal.valueOf(i==1?110:125);
            points.add(new PlcDeviceSnapshotBo.Point("E"+i,"encoderCount",i,null,null,"W"+i,"count",null,
                    count,true,count,i==1?at.minusSeconds(6):at));
        }
        var raw=new PlcDeviceSnapshotBo("A",true,8,at,points);
        var filter=new EncoderHealth();
        filter.observe(raw,sample);
        var history=filter.forHistory(sample);
        assertFalse(history.winches().get(0).heightValid());
        assertFalse(history.winches().get(1).heightValid());
        assertTrue(history.winches().get(2).heightValid());
        var frame=new com.company.project.domain.bo.telemetry.RunHistoryBo.SavedFrame(
                "a:8",null,8,at,Map.of(),raw,history);
        assertEquals(new BigDecimal("1.25"),ForceDetailRetention.referenceHeight(frame));
        assertEquals(new BigDecimal("1.10"),history.winches().get(0).heightMeters());
        assertEquals(BigDecimal.ZERO,frame.raw().points().get(1).rawValue());
    }

    @Test void zeroIsDistinctAndACommunicationGapCannotProveFreeze() {
        var zero=observe(0,100,0,true);
        assertEquals("ENCODER/3/ZERO",health.transitions("r",zero).get(0).sourceKey());
        assertNull(health.forDisplayOrDetail(zero).winches().get(2).heightMeters());
        observe(1,100,102,true);
        assertTrue(health.transitions("r",observe(40,500,102,true)).isEmpty());
    }
}
