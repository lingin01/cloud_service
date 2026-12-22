package com.company.project.cleaning;

import com.company.project.controller.CleaningController;
import com.company.project.controller.CommandCenterController;
import com.company.project.controller.PageWebExceptionHandler;
import com.company.project.info.thread.core.BackgroundWorkerRegistrar;
import com.company.project.presentation.web.CleaningWebConverter;
import com.company.project.presentation.web.CommandCenterPresentation;
import com.company.project.presentation.web.HomeStreamPresentation;
import com.company.project.presentation.web.RealtimePushPresentation;
import com.company.project.service.CleaningLobbyService;
import com.company.project.vo.page.PageResponses.HomeSnapshot;
import jakarta.servlet.AsyncEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.web.MockAsyncContext;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.request.async.AsyncRequestTimeoutException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class PushTimeoutTest {
    private static final String HOME = "/api/command-center/home/stream?systemCode=SYS";

    @ParameterizedTest
    @CsvSource({HOME + ",home", "/api/cleaning/devices/plc/realtime/stream,realtime"})
    void timeoutEndsOnlyTheOldSubscriptionAndTheClientCanReconnect(String path, String event) throws Exception {
        var workers = mock(BackgroundWorkerRegistrar.class);
        var pages = mock(CommandCenterPresentation.class);
        var auth = UsernamePasswordAuthenticationToken.authenticated("alice", null, List.of());
        when(pages.homeSnapshot("SYS", auth)).thenReturn(HomeSnapshot.builder().systemCode("SYS").build());
        var home = new HomeStreamPresentation(pages, workers);
        var device = new RealtimePushPresentation(mock(CleaningLobbyService.class), mock(CleaningWebConverter.class), workers, 1000);
        var mvc = MockMvcBuilders.standaloneSetup(new CommandCenterController(pages, home, null, null),
                new CleaningController(null, device, null)).setControllerAdvice(new PageWebExceptionHandler()).build();
        try {
            var first = mvc.perform(get(path).principal(auth)).andExpect(request().asyncStarted()).andReturn();
            var initial = first.getResponse().getContentAsString();
            assertTrue(initial.contains("event:" + event));
            assertEquals(60_000L, first.getRequest().getAsyncContext().getTimeout());
            timeout(first);
            assertNull(first.getAsyncResult(1000));
            mvc.perform(asyncDispatch(first)).andExpect(status().isOk()).andExpect(content().string(initial));

            var second = mvc.perform(get(path).principal(auth)).andExpect(request().asyncStarted()).andReturn();
            var secondInitial = second.getResponse().getContentAsString();
            assertTrue(secondInitial.contains("event:" + event));
            home.publishCycle();
            device.publishCycle();
            assertTrue(second.getResponse().getContentAsString().length() > secondInitial.length());
            assertEquals(initial, first.getResponse().getContentAsString());
        } finally {
            home.stop();
            device.stop();
        }
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void containerTimeoutAfterACommittedHomeEventDoesNotWriteAnotherBody(CapturedOutput output) throws Exception {
        var home = mock(HomeStreamPresentation.class);
        var emitter = new SseEmitter();
        emitter.send(SseEmitter.event().name("home").data("first"));
        when(home.subscribe(eq("SYS"), any())).thenReturn(emitter);
        var mvc = MockMvcBuilders.standaloneSetup(new CommandCenterController(null, home, null, null))
                .setControllerAdvice(new PageWebExceptionHandler()).build();
        var first = mvc.perform(get(HOME)).andExpect(request().asyncStarted()).andReturn();
        assertTrue(first.getResponse().isCommitted());
        var initial = first.getResponse().getContentAsString();
        timeout(first);
        assertInstanceOf(AsyncRequestTimeoutException.class, first.getAsyncResult(1000));
        mvc.perform(asyncDispatch(first)).andExpect(status().isOk()).andExpect(content().string(initial));
        assertThat(output.getAll()).doesNotContain("Failure in @ExceptionHandler", "No converter for", "response committed already");
    }

    private static void timeout(MvcResult request) throws Exception {
        var context = (MockAsyncContext) request.getRequest().getAsyncContext();
        for (var listener : context.getListeners()) listener.onTimeout(new AsyncEvent(context));
    }
}
