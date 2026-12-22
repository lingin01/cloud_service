package com.company.project.infrastructure.logging;

import com.company.project.domain.bo.telemetry.RunHistoryBo.Event;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Run;
import com.company.project.domain.bo.plc.FieldPointLog.ScheduleSummary;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import java.math.BigDecimal;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RunReadingTest {
    private final List<String> lines=new ArrayList<>();
    private final Instant start=Instant.parse("2026-12-16T18:00:00Z");
    private final RunReading reading=new RunReading(lines::add);
    private Event ev(int slot,int num,String reason,long at,long ms){
        var facts=new HashMap<String,BigDecimal>();
        facts.put("sequence",BigDecimal.valueOf(at));
        facts.put("startEpochMs",BigDecimal.valueOf(start.toEpochMilli()+at-ms));
        facts.put("referenceSlot",BigDecimal.ONE);
        facts.put("hasUnknownGap",BigDecimal.ZERO);
        if(ms>=3000){
            facts.put("confirmedEpochMs",BigDecimal.valueOf(at-ms+3000));
            facts.put("knownOfflineMs",BigDecimal.valueOf(ms));
        }
        return new Event("ENC-"+slot+"-"+num+"/"+reason+"-"+at,"D","R","ENCODER/"+slot+"/"+reason,
                "ENCODER",null,slot,"编码器","",false,null,start.plusMillis(at),null,1,null,null,facts,start.plusMillis(at),
                null,null,null,null,null);
    }
    private Run close(){
        Run run=mock(Run.class);
        when(run.recordCode()).thenReturn("R");when(run.deviceId()).thenReturn("D");
        when(run.startedAt()).thenReturn(start);when(run.endedAt()).thenReturn(start.plusSeconds(500));
        when(run.state()).thenReturn("ENDED");when(run.result()).thenReturn("NORMAL_COMPLETED");
        return run;
    }
    @Test void committedGroupsAndDifferentRecoveryFramesAreKept(){
        reading.start("D","R",start,false);
        for(int i=1;i<=3;i++){
            long t=i*30000L;
            var a=ev(3,i,"ZERO_OFFLINE",t,3000);var b=ev(4,i,"ZERO_OFFLINE",t,3000);
            for(int j=0;j<100;j++)reading.events(List.of(a,b));
            var x=ev(3,i,"RECOVERED",t+3000,6000);
            var y=ev(4,i,"RECOVERED",t+3000+(i==2?504:0),6000+(i==2?504:0));
            reading.events(List.of(x,y));
        }
        for(int i=0;i<62;i++){
            int slot=i<28?3:4;
            reading.events(List.of(ev(slot,10+i,"ZERO",120000+i,0),ev(slot,10+i,"RECOVERED",121512+i,1512)));
        }
        for(int i=0;i<10;i++)
            reading.schedule("D",start,new ScheduleSummary(start,start,2,"10:30","10:30","10:31","10:30","10:30",""));
        reading.complete(close());reading.complete(close());
        assertEquals(9,lines.size(),lines.toString());
        assertEquals(4,lines.stream().filter(s->s.contains("【恢复】")).count());
        var last=lines.get(lines.size()-1);
        for(String s:List.of("离线共 3 组","动力3号 3 次","动力4号 3 次","28 次","34 次","1.512秒","波动 10 段","6.504秒"))
            assertTrue(last.contains(s),last);
        assertFalse(String.join("",lines).contains("ENC-"));
    }
    @Test void restartDoesNotDuplicateConfirmationAndShowsIncompleteObservation()throws Exception{
        reading.start("D","R",start,false);
        var e=ev(2,1,"FROZEN",3600,3600);
        reading.events(List.of(e));
        var m=new ObjectMapper();
        var replay=new RunReading(lines::add);
        replay.state=m.readValue(m.writeValueAsBytes(reading.state),RunReading.State.class);
        replay.start("D","R",start,true);
        replay.events(List.of(e));replay.complete(close());
        assertEquals(1,lines.stream().filter(x->x.contains("【异常】")).count());
        assertTrue(lines.stream().anyMatch(x->x.contains("【续记】")));
        assertTrue(lines.stream().anyMatch(x->x.contains("【小结】")&&x.contains("记录不完整")&&x.contains("未确认恢复")));
    }
    @Test void hourTotalsAndOriginalBatchIdentitySurviveOtherSuccess(){
        var p=new DetailProgress();
        for(int i=0;i<24;i++)p.slow("D",start,i==4?12467:3100,5);
        assertNull(p.flushSlow(start.plusSeconds(60)));
        var line=p.flushSlow(start.plusSeconds(3600));
        assertTrue(line.contains("24 次")&&line.contains("12.467秒"));
        p.finish("D","a",1,1,false,1,1);
        p.finish("D","b",1,1,false,0,1);
        assertTrue(p.pending("a"));
        p.finish("D","a",1,1,true,0,1);
        assertFalse(p.pending("a"));
    }
    @Test void secretsAndNewlinesCannotReachReadingFiles(){
        for(var key:List.of("Authorization: Bearer ","password=","Cookie: id=","token: ","请求体=")){
            var line=MaintenanceLine.safe("错误\n"+key+"SENSITIVE");
            assertFalse(line.contains("\n")||line.contains("SENSITIVE"),line);
        }
    }

    @Test void delayedRecoveryDoesNotCarryAClosedIncidentIntoNextRun(){
        reading.start("D","R",start,false);
        reading.events(List.of(ev(3,1,"FROZEN",3000,3000)));
        reading.complete(close());
        var back=ev(3,1,"RECOVERED",6000,6000);
        reading.events(List.of(back,back));
        reading.start("D","R2",start.plusSeconds(510),false);
        assertEquals(1,lines.stream().filter(s->s.contains("【补记】")&&s.contains("已确认恢复")).count());
        assertFalse(lines.get(lines.size()-1).contains("延续"));
        assertEquals(1,lines.stream().filter(s->s.contains("【小结】")).count());
    }

    @Test void delayedRecoveryCannotClearNewIncidentOnSameAxis(){
        reading.start("D","R",start,false);
        reading.events(List.of(ev(3,1,"FROZEN",3000,3000)));
        reading.events(List.of(ev(3,2,"FROZEN",25000,3000)));
        reading.complete(close());
        reading.events(List.of(ev(3,1,"RECOVERED",6000,6000)));
        assertEquals("ENC-3-2",reading.state.offline.get("D").get(3));
    }

    @Test void interruptionIsNotCountedAsContinuousForceFault(){
        reading.start("D","R",start,false);
        for(int i=0;i<20;i++)reading.issue("D","R",start.plusSeconds(i),"rope-2","动力2号绳1缺测",true,"总拉力不可用");
        reading.issue("D","R",start.plusSeconds(20),"link","PLC 通信中断",true,null);
        reading.issue("D","R",start.plusSeconds(40),"link","PLC 通信中断",false,null);
        reading.issue("D","R",start.plusSeconds(60),"rope-2","动力2号绳1缺测",false,null);
        reading.issue("D","R",start.plusSeconds(61),"limit-4","动力3号绳1拉力确认越限",true,null);
        reading.complete(close());
        String line=lines.get(lines.size()-1);
        assertTrue(line.contains("缺测 1 段")&&line.contains("缺口不计入")&&line.contains("总拉力不可用"));
        assertTrue(line.contains("通信中断 1 段")&&line.contains("历时 20秒")&&!line.contains("历时 60秒"));
        assertTrue(line.contains("确认越限 1 段")&&line.contains("结束时未确认恢复"));
    }

    @Test void checkpointSurvivesBrokenPrimaryAndNeverCreatesAnUnverifiedRound(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)throws Exception{
        var cp=new ReadingCheckpoint(null,dir,reading);
        reading.start("D","R",start,false);
        reading.events(List.of(ev(3,1,"FROZEN",3000,3000)));
        reading.issue("D","R",start.plusSeconds(4),"rope-0","动力1号绳1缺测",true,"总拉力不可用");
        cp.tick();
        reading.events(List.of(ev(3,1,"RECOVERED",6000,6000)));
        cp.tick();
        var good=new RunReading(lines::add);
        new ReadingCheckpoint(null,dir,good).load();
        assertTrue(good.state.offline.get("D").isEmpty());
        java.nio.file.Files.writeString(dir.resolve("运行进度/现场小结.json"),"{");
        var restored=new RunReading(lines::add);
        new ReadingCheckpoint(null,dir,restored).load();
        assertTrue(restored.state.current.isEmpty());
        assertEquals("ENC-3-1",restored.state.offline.get("D").get(3));
        restored.start("D","R",start,true);
        restored.start("D","R",start,true);
        restored.complete(close());
        assertEquals(1,lines.stream().filter(s->s.contains("【续记】")).count());
        assertTrue(lines.get(lines.size()-1).contains("记录不完整"));
        assertTrue(lines.get(lines.size()-1).contains("动力1号绳1缺测"));
    }

    @Test void midnightAddsOnlyOneHeadingAndKeepsOriginalTime(){
        var at=Instant.parse("2026-12-17T15:59:59.125Z");
        reading.start("D","R",at,false);
        reading.point("D",at.plusSeconds(1),"【状态】上限位");
        reading.point("D",at.plusSeconds(2),"【状态】下限位");
        assertEquals(1,lines.stream().filter(x->x.contains("【续记】2026-12-17 23:59:59.125 启动")).count());
    }
}
