package com.company.project.controller;

import com.company.project.domain.Result;
import com.company.project.presentation.web.ForceDisplayQueryService.ManagementPage;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.junit.jupiter.api.Assertions.*;

class BusinessRequestLogTest {
    @RestController
    static class Sample {
        @GetMapping("/api/command-center/history/list")
        public Result<?> query(){return Result.success(new ManagementPage(List.of(),18,3,12));}
        @GetMapping("/api/command-center/home")
        public Result<?> home(){return Result.success("ok");}
    }
    @Test void mvcCapturesBusinessSummaryWithoutChangingHomeResponse() throws Exception {
        var log=new BusinessRequestLog();
        var mvc=MockMvcBuilders.standaloneSetup(new Sample()).addInterceptors(log).setControllerAdvice(log).build();
        var query=mvc.perform(get("/api/command-center/history/list").header("X-Request-Id","web-query")).andReturn();
        assertEquals(200,query.getResponse().getStatus());
        assertEquals("web-query",query.getResponse().getHeader("X-Request-Id"));
        String key=BusinessRequestLog.class.getName()+".result";
        assertTrue(String.valueOf(query.getRequest().getAttribute(key)).contains("共 18 条"));
        var home=mvc.perform(get("/api/command-center/home")).andReturn();
        assertEquals(200,home.getResponse().getStatus());
        assertNull(home.getRequest().getAttribute(key));
        assertNull(home.getResponse().getHeader("X-Request-Id"));
    }
    @Test void correlatesOnlySelectedRoutes(){
        var log=new BusinessRequestLog();
        var req=new MockHttpServletRequest("GET","/api/command-center/history/list");
        req.addHeader("X-Request-Id","web-123");req.addParameter("page","2");
        req.addParameter("password","never-log");
        var response=new MockHttpServletResponse();
        assertTrue(log.preHandle(req,response,this));
        assertEquals("web-123",response.getHeader("X-Request-Id"));
        assertFalse(req.getAttribute(BusinessRequestLog.class.getName()).toString().contains("never-log"));
        assertNull(BusinessRequestLog.action("/api/command-center/realtime","GET"));
        log.afterCompletion(req,response,this,null);
    }
    @Test void returnedRowsAndTotalAreSeparate(){
        var result=Result.success(new ManagementPage(List.of(),18,3,12));
        var text=BusinessRequestLog.describe(result);
        assertTrue(text.contains("本页 0 条")&&text.contains("共 18 条"));
        assertEquals("业务返回码 409",BusinessRequestLog.describe(new Result<>(409,"private",null)));
    }
}
