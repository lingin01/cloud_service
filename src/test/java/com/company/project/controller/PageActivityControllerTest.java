package com.company.project.controller;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.core.read.ListAppender;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import static org.junit.jupiter.api.Assertions.*;

class PageActivityControllerTest {
    final PageActivityController controller=new PageActivityController(new ObjectMapper());
    final UsernamePasswordAuthenticationToken user=new UsernamePasswordAuthenticationToken("111113",null,List.of());
    final String event="""
            [{"at":1796347200000,"tab":42,"seq":3,"page":"history","type":"click","action":"查询",
              "status":0,"ms":42,"line":0,"column":0,"count":0,"username":"forged","input":"never-record"}]
            """;
    MockHttpServletRequest request(String json) {
        var r=new MockHttpServletRequest();
        r.setContent(json.getBytes(StandardCharsets.UTF_8));
        return r;
    }
    @Test void authenticatedIdentityAndAllowedFieldsOnly() throws Exception {
        var logger=(Logger)LoggerFactory.getLogger("smartwash.page.activity");
        var sink=new ListAppender<ILoggingEvent>();sink.start();logger.addAppender(sink);
        try {
            assertEquals(401,controller.collect(null,request(event)).getStatusCode().value());
            assertEquals(204,controller.collect(user,request(event)).getStatusCode().value());
            String line=sink.list.get(0).getFormattedMessage();
            assertTrue(line.contains("111113") && line.contains("action=查询") && line.contains("page=history"));
            assertFalse(line.contains("forged") || line.contains("never-record"));
        } finally {logger.detachAppender(sink);sink.stop();}
    }
    @Test void refusesFreeTextMalformedAndLargePayloads() throws Exception {
        assertEquals(400,controller.collect(user,request(event.replace("查询","private input"))).getStatusCode().value());
        assertEquals(400,controller.collect(user,request("[")).getStatusCode().value());
        assertEquals(413,controller.collect(user,request(" ".repeat(12289))).getStatusCode().value());
    }
    @Test void dailyQueryShowsOneOutcomeWithBusinessStatusAndNoTrace() {
        var n=new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
        n.put("type","request").put("page","history").put("action","历史列表").put("phase","begin")
                .put("status",200).put("business",409).put("rows",0).put("trace","web-12");
        assertNull(PageActivityController.daily(n,PageActivityController.readable("admin",n)));
        n.put("phase","end");
        var line=PageActivityController.daily(n,PageActivityController.readable("admin",n));
        assertTrue(line.contains("业务失败")&&line.contains("本页 0 条"),line);
        assertFalse(line.contains("web-12")||line.contains("[0/0]"));
    }

    @Test void separateHttpAndBusinessWithActualZeroRows() throws Exception {
        var n=new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
        n.put("type","request").put("page","history").put("action","历史列表").put("phase","end")
            .put("status",200).put("business",409).put("rows",0).put("trace","web-12");
        String s=PageActivityController.readable("admin",n);
        assertTrue(s.contains("HTTP 200")&&s.contains("业务码 409")&&s.contains("本页 0 条")&&s.contains("web-12"));
        assertFalse(s.contains("共 0 条"));
    }
    @Test void repeatedReportIsIgnoredWhileDistinctClicksAndResponsesSurvive() {
        var item=new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
        item.put("tab",7).put("seq",1).put("at",100).put("trace","web-1").put("phase","start");
        assertTrue(controller.firstReport("admin",item));
        assertFalse(controller.firstReport("admin",item.deepCopy()));
        assertTrue(controller.firstReport("admin",item.put("seq",2)));
        assertTrue(controller.firstReport("admin",item.put("phase","end")));
        assertTrue(controller.firstReport("admin",item.put("tab",8)));
        assertTrue(controller.firstReport("admin",item.put("trace","web-2")));
        assertTrue(controller.firstReport("reader",item));
    }

    @Test void boundsBursts() throws Exception {
        boolean limited=false;
        for(int i=0;i<15;i++) if(controller.collect(user,request(event)).getStatusCode().value()==429) limited=true;
        assertTrue(limited);
    }

    @Test void appliedResultReplacesPageFragmentsAndKeepsFailures(){
        var n=new ObjectMapper().createObjectNode();
        n.put("type","request").put("page","detail").put("action","历史详情").put("phase","end")
                .put("status",200).put("business",200).put("viewResult",true);
        for(int i=0;i<4;i++)assertNull(dailyLine(n.put("seq",i)));
        assertTrue(dailyLine(n.put("business",409)).contains("业务失败"));
        assertTrue(dailyLine(n.put("phase","timeout")).contains("超时"));
        n.put("type","render").put("action","详情已应用").put("rows",144).put("startedAt",1797559280753L);
        String line=dailyLine(n);
        assertTrue(line.contains("用户 111111 查看 2026-12-18 10:01:20.753 启动的运行详情")&&line.contains("144 个数据点"));
        assertFalse(line.contains("HTTP"));
        assertTrue(dailyLine(n.put("type","cache").put("refresh",false)).contains("使用缓存"));
    }
    private String dailyLine(com.fasterxml.jackson.databind.node.ObjectNode row){
        return PageActivityController.daily(row,PageActivityController.readable("111111",row),"111111");
    }
    @Test void queryReturnsAndCacheOnlyViewsAreOneOutcomeEach(){
        var n=new ObjectMapper().createObjectNode().put("type","click").put("page","history");
        for(String action:List.of("选择日期","查询","查看详情","返回"))assertNull(dailyLine(n.put("action",action)));
        n.put("type","cache").put("action","使用缓存").put("refresh",true).put("total",8);
        n.putObject("filters").put("startTime","2026-12-17").put("endTime","2026-12-18");
        assertNull(dailyLine(n));
        assertTrue(dailyLine(n.put("refresh",false)).contains("8 条（使用缓存）"));
        n.put("type","render").put("action","列表已应用").put("viewResult",true);
        assertTrue(dailyLine(n).contains("用户 111111 查询 2026-12-17 的历史记录，共 8 条"));
        n.put("type","open").put("action","进入").put("page","home").put("fromPage","history");
        assertTrue(dailyLine(n).contains("用户 111111 返回首页"));
    }
}
