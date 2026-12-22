package com.company.project.service.cleaning;

import com.company.project.domain.bo.plc.FieldPointLog;
import com.company.project.domain.bo.plc.FieldPointLog.PointObservation;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class FieldReadingTest {
    final FieldReading view=new FieldReading();
    final Instant at=Instant.parse("2026-12-06T12:34:39.862Z");
    String point(String symbol,String before,String after,long ms){
        Instant t=at.plusMillis(ms);
        var e=new FieldPointLog("plc-001","session",1,1L,t,"POINT_CHANGE",
                before==null?Map.of():Map.of(symbol,new PointObservation(before,t.minusSeconds(1))),
                Map.of(symbol,new PointObservation(after,t)),Map.of());
        return String.join("\n",view.lines(e,null));
    }
    @Test void phaseAndLimitRestoreAreSeparate(){
        assertTrue(point("D201","1","7",0).contains("1（运行）→7（顶部停留）"));
        assertTrue(point("M330","1","0",1).contains("顶部停留期间"));
        assertTrue(point("M330","0","1",2065).contains("2.064秒"));
    }
    @Test void firstReadAndNotificationDoNotInventActions(){
        String first=point("X7",null,"1",0);
        assertTrue(first.contains("首次读取")&&first.contains("（X7）=1")&&!first.contains("→"));
        assertTrue(point("X7","0","1",1).contains("信号解除"));
        String clear=point("M302","1","0",2);
        assertTrue(clear.contains("拉力过大停止")&&clear.contains("信号解除"));
        assertEquals("",point("M302","0","0",3));
        assertTrue(point("M204","0","1",4).contains("PLC 本轮完成反馈"));
    }
    @Test void recordsBothLimitsAndLowActiveStop(){
        assertTrue(point("X7","1","0",1).contains("信号触发"));
        assertTrue(point("M302","0","1",2).contains("拉力过大停止"));
        assertTrue(point("M303","0","1",3).contains("拉力过小停止"));
        assertTrue(point("M303","1","0",4).contains("M303=1，持续 1秒"));
        assertFalse(point("M3","0","1",5).contains("动力1号电机故障"));
    }
    @Test void longSignalsNameThePreviousValueAndUseItsFirstReadingRatherThanTheBatchTime(){
        var start=Instant.parse("2026-12-13T00:58:51.436Z");
        var end=start.plusMillis(5_691_637);
        var old=new PointObservation("1",end.minusMillis(100)).continuedFrom(new PointObservation("1",start),false);
        var event=new FieldPointLog("plc-001","session",10,1L,end.plusMillis(490),"POINT_CHANGE",
                Map.of("M100",old),Map.of("M100",new PointObservation("0",end)),Map.of());
        String line=view.lines(event,null).get(0);
        assertTrue(line.startsWith("2026-12-13 10:33:43.073"));
        assertTrue(line.contains("同步受控（M100）：1→0"));
        assertTrue(line.contains("2026-12-13 08:58:51.436 起连续读到 M100=1，持续 1小时34分51.637秒"));
        assertFalse(line.contains("此前已观测"));
        assertEquals("1天19小时24分46.432秒",FieldPointLog.durationText(156_286_432));
        assertEquals("1小时",FieldPointLog.durationText(3_600_000));
        assertEquals("0.05秒",FieldPointLog.durationText(50));
    }

    @Test void interruptedSignalNeverReportsAnUnverifiedDuration(){
        var prior=new PointObservation("1",at);
        var event=new FieldPointLog("plc","s",1,1L,at.plusSeconds(40),"POINT_CHANGE",
                Map.of("X2",prior.continuedFrom(prior,true)),
                Map.of("X2",new PointObservation("0",at.plusSeconds(40))),Map.of());
        for (String text:List.of(view.lines(event,null).get(0),FieldEventJournal.describe(event,null))) {
            assertTrue(text.contains("无法确认持续时长"));
            assertFalse(text.contains("40秒"));
        }
    }
    @Test void linkDurationAndRecoveryBaseline(){
        for(String status:List.of("断开","恢复")){
            Instant t=status.equals("断开")?at:at.plusMillis(1017);
            var e=new FieldPointLog("plc","s",1,1L,t,"LINK",Map.of(),Map.of("通信",new PointObservation(status,t)),Map.of());
            String line=view.lines(e,null).get(0);
            assertTrue(line.contains("通信"+status));
            if(status.equals("恢复"))assertTrue(line.contains("1.017秒"));
        }
    }
}
