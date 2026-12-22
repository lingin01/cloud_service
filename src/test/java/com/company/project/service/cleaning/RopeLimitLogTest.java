package com.company.project.service.cleaning;

import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.plc.*;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class RopeLimitLogTest {
    private final RopeLimitLog log=new RopeLimitLog();

    private List<String> sample(int second,boolean online,int kg) {
        var at=Instant.EPOCH.plusSeconds(second);
        var acq=new PlcAcquisition(PlcAcquisition.Group.RUNTIME,"a",1L,null,Set.of(PlcReadGroup.SENSOR_FORCE),null,3L);
        var raw=new PlcDeviceSnapshotBo("source",online,second,at,List.of(),true,at,acq);
        var rope=new TelemetrySample.RopeSample("r","s","w",BigDecimal.valueOf(kg),true,null,null,at);
        var sample=new TelemetrySample("source",second,at,List.of(rope),List.of(),null,null,null,null,null,null,false,1,0,null);
        return log.observe(raw,sample);
    }

    private PlcDeviceSnapshotBo reading(int second,int register) {
        var at=Instant.EPOCH.plusSeconds(second);
        var point=new PlcDeviceSnapshotBo.Point("D30","ropeTension",1,"R1","S1","W1","kg",
                BigDecimal.ONE,BigDecimal.valueOf(5),true,BigDecimal.valueOf(register),at);
        var state=new PlcDeviceSnapshotBo.Point("D201","systemState",1,null,null,null,null,
                BigDecimal.ONE,BigDecimal.valueOf(2),true);
        return new PlcDeviceSnapshotBo("source",true,second,at,List.of(point,state));
    }

    @Test void rawLimitsAreInclusiveAndTheKgValueIsNeverUsedAsARegister() {
        var converter=new CleaningDeviceConverter();
        for (int register:List.of(-1000,-1,0,1,9,10,20000,20001)) {
            var raw=reading(1,register);
            var rope=converter.toRealtime(raw,null).ropes().get(0);
            boolean valid=register>=10 && register<=20000;
            assertEquals(valid,rope.valid());
            assertEquals(valid?BigDecimal.valueOf(5):null,rope.tension());
            if (!valid) assertEquals("INVALID_READING",rope.invalidReason());
        }
    }

    @Test void rawFaultTransitionIsImmediateAndDoesNotRepeatOrFabricateRecovery() {
        var converter=new CleaningDeviceConverter();
        int second=0;
        for (int value:List.of(-1000,-1000,0,7,8,20002,10,20000)) {
            var raw=reading(++second,value);
            var lines=log.observe(raw,converter.toRealtime(raw,null));
            if (second==2 || second==5 || second==8) assertTrue(lines.isEmpty());
            else {
                assertEquals(1,lines.size());
                assertTrue(lines.get(0).contains("D30") && lines.get(0).contains("原值 "+value));
                assertEquals(second==7,lines.get(0).contains("恢复"));
            }
        }
    }

    @Test void diagnosticOnlyModeAlsoLogsRawFaultAndRecoveryWithNoHistoryWrites() {
        var tracker=new RunHistoryTracker();
        var converter=new CleaningDeviceConverter();
        var logger=(ch.qos.logback.classic.Logger)com.company.project.infrastructure.logging.MaintenanceLog.FIELD;
        var capture=new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        capture.start();
        logger.addAppender(capture);
        try {
            int second=0;
            for(int rawValue:List.of(-1000,-1000,10)) {
                var raw=reading(++second,rawValue);
                tracker.recordDiagnostics(raw,converter.toRealtime(raw,null),null);
            }
            assertEquals(2,capture.list.size());
            assertTrue(capture.list.get(0).getFormattedMessage().contains("原值 -1000"));
            assertTrue(capture.list.get(1).getFormattedMessage().contains("原值恢复"));
        } finally {
            logger.detachAppender(capture);
            capture.stop();
        }
    }

    @Test void noDurationAcrossDisconnectAndExactlyAtThresholdIsNotHigh() {
        assertTrue(sample(0,true,1501).isEmpty());
        assertTrue(sample(2,false,1501).isEmpty());
        assertTrue(sample(3,true,1501).isEmpty());
        assertTrue(sample(5,true,1501).isEmpty());
        assertEquals(1,sample(6,true,1501).size());
        assertTrue(sample(7,true,1501).isEmpty());
        assertTrue(sample(8,true,1500).get(0).contains("恢复"));
        assertTrue(sample(9,true,1501).isEmpty());
        assertTrue(sample(15,true,1501).isEmpty());
    }

    @Test void roundSummaryUsesTheSameThresholdAndReportsGapsWithoutChangingSamples(){
        var logger=(ch.qos.logback.classic.Logger)com.company.project.infrastructure.logging.MaintenanceLog.FIELD;
        var capture=new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        capture.start();
        logger.addAppender(capture);
        var signals=new RunSignals();
        Instant start=Instant.parse("2026-12-18T01:00:00Z");
        String id=UUID.randomUUID().toString();
        try{
            com.company.project.infrastructure.logging.MaintenanceLog.started("test-device",id,start,false);
            var acq=new PlcAcquisition(PlcAcquisition.Group.RUNTIME,"a",1L,null,Set.of(PlcReadGroup.SENSOR_FORCE),null,3L);
            for(int i=0;i<=14;i++){
                var at=start.plusSeconds(i);
                boolean online=i!=10&&i!=11;
                var raw=new PlcDeviceSnapshotBo("test-device",online,i,at,List.of(),true,at,acq);
                BigDecimal value=i>=6&&i<=8?null:i<4?BigDecimal.valueOf(1600):BigDecimal.ZERO;
                var first=new TelemetrySample.RopeSample("r1","s1","w",value,value!=null,null,null,at);
                var second=new TelemetrySample.RopeSample("r2","s2","w",BigDecimal.ONE,true,null,null,at);
                var motor=new TelemetrySample.WinchSample("w",null,null,null,true,true,null,null,false,false,false,null,null,2);
                var sample=new TelemetrySample("test-device",i,at,List.of(first,second),List.of(motor),null,null,null,
                        null,null,null,false,0,0,null);
                signals.link(raw,id);
                log.observe(raw,sample);
                signals.force(raw,id,sample,log,null);
                signals.force(raw,id,sample,log,null);
                assertSame(first,sample.ropes().get(0));
                assertEquals(value==null?null:value.add(BigDecimal.ONE),sample.systemTotalTension());
            }
            var end=start.plusSeconds(15);
            com.company.project.infrastructure.logging.MaintenanceLog.completed(
                new com.company.project.domain.bo.telemetry.RunHistoryBo.Run(id,"test-device",start,end,end,
                        "ENDED","NORMAL_COMPLETED","END",false,false,99,Map.of(),Map.of(),Set.of(),Map.of()));
            var summaries=capture.list.stream().map(x->x.getFormattedMessage()).filter(x->x.contains("【小结】")).toList();
            assertEquals(1,summaries.size());
            String line=summaries.get(0);
            for(String expected:List.of("动力1号绳1拉力确认越限 1 段","历时 1秒","拉力缺测或无效 1 段",
                    "历时 3秒","双绳合力不可用、总拉力不可用","PLC 通信中断 1 段","历时 2秒"))
                assertTrue(line.contains(expected),line);
            assertFalse(line.contains("动力1号绳2")||line.contains("未确认恢复"),line);
        }finally{
            logger.detachAppender(capture);
            capture.stop();
        }
    }
}
