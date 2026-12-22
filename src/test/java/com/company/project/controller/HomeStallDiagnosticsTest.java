package com.company.project.controller;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.company.project.presentation.web.CommandCenterPresentation;
import com.company.project.vo.page.PageResponses.HomeSnapshot;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import java.util.concurrent.atomic.AtomicReference;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class HomeStallDiagnosticsTest {
    @Test void onlyTaggedAuthorizedGetsLogTheReturnedMeasurement() throws Exception {
        var current = new AtomicReference<HomeSnapshot>();
        var auth = UsernamePasswordAuthenticationToken.authenticated("reader", null, List.of());
        var frame = HomeSnapshot.builder().systemCode("SYS").sourceCode("plc-001").captureId("jvm-a")
                .acquisitionSessionId("session-a").sequence("9007199254740994").build();
        current.set(frame);
        var pages = new CommandCenterPresentation(null, null, null) {
            @Override public HomeSnapshot homeSnapshot(String system, org.springframework.security.core.Authentication principal) {
                assertEquals("SYS", system);
                assertSame(auth, principal);
                if (current.get() == null) throw new IllegalStateException("denied by presentation");
                return current.get();
            }
        };
        var mvc = MockMvcBuilders.standaloneSetup(new CommandCenterController(pages, null, null, null)).build();
        var logger = (Logger) LoggerFactory.getLogger(HomeStallDiagnostics.class);
        var sink = new ListAppender<ILoggingEvent>();
        sink.start(); logger.addAppender(sink);
        try {
            var plain = mvc.perform(get("/api/command-center/home").param("systemCode", "SYS").principal(auth))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            for (String bad : List.of("garbage", "raw~plc-001~session-a\\nFAKE~1", "raw~"+"x".repeat(200)+"~s~1"))
                mvc.perform(get("/api/command-center/home").param("systemCode","SYS").param("stallProbe",bad).principal(auth))
                        .andExpect(status().isOk());
            assertTrue(sink.list.isEmpty());
            for (String[] row : List.of(
                    new String[]{"raw~plc-001~session-a~9007199254740993","NEWER_SEQUENCE"},
                    new String[]{"raw~plc-001~session-a~9007199254740994","SAME_SEQUENCE"},
                    new String[]{"capture~~jvm-a~9007199254740995","OLDER_SEQUENCE"},
                    new String[]{"raw~plc-001~prior~999","DIFFERENT_SOURCE_OR_SESSION"})) {
                mvc.perform(get("/api/command-center/home").param("systemCode","SYS").param("stallProbe",row[0]).principal(auth))
                        .andExpect(status().isOk()).andExpect(content().string(plain));
                assertTrue(sink.list.get(sink.list.size()-1).getFormattedMessage().contains("serverOutcome="+row[1]));
            }
            current.set(frame.toBuilder().acquisitionSessionId(null).build());
            mvc.perform(get("/api/command-center/home").param("systemCode","SYS")
                    .param("stallProbe","raw~plc-001~session-a~2").principal(auth)).andExpect(status().isOk());
            assertTrue(sink.list.get(4).getFormattedMessage().contains("serverOutcome=NO_MEASUREMENT_ID"));
            current.set(null);
            assertThrows(Exception.class, () -> mvc.perform(get("/api/command-center/home").param("systemCode","SYS")
                    .param("stallProbe","raw~plc-001~session-a~2").principal(auth)));
            assertEquals(5, sink.list.size());
        } finally { logger.detachAppender(sink); sink.stop(); }
    }
}
