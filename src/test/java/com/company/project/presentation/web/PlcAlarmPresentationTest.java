package com.company.project.presentation.web;

import com.company.project.domain.bo.page.PageSystemBo;
import com.company.project.domain.bo.plc.PlcFaultDefinition;
import com.company.project.domain.bo.telemetry.HistoryReader;
import com.company.project.domain.bo.telemetry.RunHistoryBo.*;
import com.company.project.domain.param.cleaning.CleaningOperationContext;
import com.company.project.dto.page.PageRequests.LatestAlarmQuery;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PlcAlarmPresentationTest {
    @Test void actualAlarmResponseUsesConfirmedCodeMessagesAndOnlyTheCorrespondingDriverId() throws Exception {
        var access=mock(PageAccess.class);var reader=mock(HistoryReader.class);
        List<PageSystemBo.Winch> winches=new ArrayList<>();
        for(int i=1;i<=4;i++)winches.add(new PageSystemBo.Winch("WINCH-"+i,"动力设备"+i,"W"+i,i,List.of()));
        var system=new PageSystemBo("SYS","测试系统","plc",winches,Set.of("alice"));
        var resolved=new PageAccess.Resolved(system,new CleaningOperationContext(null,"plc","alice",Set.of("alarm:read")));
        when(access.resolve(eq("SYS"),isNull(),eq("alarm:read"),isNull())).thenReturn(resolved);
        when(access.history(resolved)).thenReturn(reader);
        Map<String,BigDecimal> legacy=new LinkedHashMap<>();
        for(int i=1;i<=4;i++) {
            legacy.put("motorEnableFaultCode/"+i,BigDecimal.valueOf(1300+i));
            legacy.put("motorRunningFaultCode/"+i,BigDecimal.valueOf(2400+i));
        }
        List<Event> events=new ArrayList<>();
        for(int code=1;code<=50;code++) {
            var definition=PlcFaultDefinition.of(code);
            if(definition.driverField()==null&&definition.winchSlot()==0&&code!=50)continue;
            events.add(new Event("EVT-"+code,"plc","RUN-TEST","FAULT/"+code,"PLC",code,definition.winchSlot(),
                    definition.part(),definition.title(),true,"SERIOUS",Instant.parse("2026-10-29T01:00:00Z"),null,1,null,null,legacy));
        }
        when(reader.alarmSnapshot()).thenReturn(new AlarmSnapshot(events, 0));
        var query=new LatestAlarmQuery();query.setSystemCode("SYS");
        var response=new AlarmEventPresentation(access).latest(query,null);
        assertEquals(28,response.recent().size());assertTrue(response.hasAttention());
        for(var alarm:response.recent()) {
            int slot=PlcFaultDefinition.of(alarm.faultCode()).winchSlot();
            assertEquals(PlcFaultDefinition.of(alarm.faultCode()).eventType(),alarm.type());
            assertEquals(slot==0?"SYS":"WINCH-"+slot,alarm.deviceCode());
        }
        var motor=response.recent().stream().filter(a->Integer.valueOf(13).equals(a.faultCode())).findFirst().orElseThrow();
        assertEquals("WINCH-4",motor.deviceCode());assertEquals("请检查现场电机情况。",motor.message());
        assertEquals(BigDecimal.valueOf(1304),motor.faultDetails().get("motorEnableFaultCode/4"));
        assertFalse(motor.faultDetails().containsKey("motorRunningFaultCode/4"));
        assertFalse(motor.faultDetails().containsKey("firstNonZeroDriverErrorId"),"旧记录没有首次ID时不冒充已知首次ID");
        assertEquals(BigDecimal.valueOf(1304), motor.driverDetails().current().code());
        assertNull(motor.driverDetails().current().label());
        assertNull(motor.runCode());
        assertTrue(response.recent().stream().noneMatch(a->Integer.valueOf(50).equals(a.faultCode())));
        assertNull(
                response.recent().stream().filter(a->Integer.valueOf(20).equals(a.faultCode())).findFirst().orElseThrow().message());
        for(int code:List.of(20,28,40)) {
            final int value=code;
            var alarm=response.recent().stream().filter(a->Integer.valueOf(value).equals(a.faultCode())).findFirst().orElseThrow();
            assertTrue(alarm.faultDetails().isEmpty());
            assertEquals(code==20?"钢绳 1-1 拉力异常":PlcFaultDefinition.of(code).title(),alarm.content());
        }
        assertEquals("现场控制系统反馈钢绳1-1拉力传感器故障，请核查该传感器及其接线、供电和信号。",
                response.recent().stream().filter(a->Integer.valueOf(28).equals(a.faultCode())).findFirst().orElseThrow().message());
        assertEquals("现场控制系统反馈编码器1读数异常，请核查对应编码器情况。",
                response.recent().stream().filter(a->Integer.valueOf(40).equals(a.faultCode())).findFirst().orElseThrow().message());
        Path output=Path.of("target/plc-alarm-response-fixture.json");Files.createDirectories(output.getParent());
        var mapper=new ObjectMapper().findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        Files.writeString(output,mapper.writerWithDefaultPrettyPrinter().writeValueAsString(response));
    }
}
