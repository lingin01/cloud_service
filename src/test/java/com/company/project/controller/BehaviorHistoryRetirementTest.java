package com.company.project.controller;

import com.company.project.domain.exception.PageApiException;
import com.company.project.domain.param.cleaning.CleaningOperationContext;
import com.company.project.presentation.web.AlarmEventPresentation;
import com.company.project.presentation.web.ForceDisplayQueryService;
import com.company.project.presentation.web.PageAccess;
import com.company.project.presentation.web.PlcDiagnosticQueryService;
import com.company.project.presentation.web.SuperBehaviorLogQueryService;
import com.company.project.presentation.web.SuperForceDiagnosticService;
import com.company.project.repository.cleaning.ForceDataQueries;
import com.company.project.service.CleaningStatisticsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Set;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class BehaviorHistoryRetirementTest {
    private final PageAccess access = mock(PageAccess.class);
    private final ForceDataQueries data = mock(ForceDataQueries.class);
    private final CleaningStatisticsService statistics = mock(CleaningStatisticsService.class);
    private final AlarmEventPresentation alarms = mock(AlarmEventPresentation.class);
    private final PlcDiagnosticQueryService live = mock(PlcDiagnosticQueryService.class);
    private final Authentication admin = account("SUPER");
    private MockMvc mvc;

    private static Authentication account(String role) {
        return new UsernamePasswordAuthenticationToken("operator", null,
                List.of(new SimpleGrantedAuthority("ROLE_" + role)));
    }

    @BeforeEach void setup() {
        var service = new SuperBehaviorLogQueryService(access, data, statistics);
        var context = new CleaningOperationContext(null, "plc-001", "operator", Set.of("field-log:read"));
        when(access.resolve("ZQJ-01", null, "field-log:read", admin))
                .thenReturn(new PageAccess.Resolved(null, context));
        mvc = MockMvcBuilders.standaloneSetup(
                        new ForceDataController(mock(ForceDisplayQueryService.class), service, mock(SuperForceDiagnosticService.class)),
                        new PlcDiagnosticController(live, service), new AlarmEventController(alarms, service))
                .setControllerAdvice(new PageWebExceptionHandler()).build();
    }

    private static MockHttpServletRequestBuilder history(String path) {
        return get("/api/" + path).param("systemCode", "ZQJ-01")
                .param("startTime", "2026-12-17T02:00:00Z").param("endTime", "2026-12-17T03:00:00Z")
                .param("recordKind", "NON_ALARM");
    }

    @Test void authorizedHistoryRoutesReturnGoneWithoutLookingUpEventsOrMeasurements() throws Exception {
        var paths = List.of("super/behavior-logs", "command-center/data-management/behavior-logs",
                "super/behavior-logs/7", "super/behavior-events", "super/behavior-events/ENC-7",
                "command-center/events/history");
        for (var path : paths) {
            mvc.perform(history(path).principal(admin))
                    .andExpect(status().isGone()).andExpect(jsonPath("$.code").value(410))
                    .andExpect(jsonPath("$.data.errorCode").value("BEHAVIOR_HISTORY_RETIRED"));
        }
        verify(access, times(paths.size())).resolve("ZQJ-01", null, "field-log:read", admin);
        verifyNoMoreInteractions(access);
        verifyNoInteractions(data, statistics, alarms, live);
    }

    @Test void authenticationAndScopeErrorsPrecedeRetirementResponse() throws Exception {
        mvc.perform(history("super/behavior-events")).andExpect(status().isUnauthorized());
        mvc.perform(history("super/behavior-logs/7").principal(account("ADVANCED")))
                .andExpect(status().isForbidden());
        verifyNoInteractions(access);
        mvc.perform(history("super/behavior-logs").principal(admin).param("sourceCode", "other"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.data.errorCode").value("SOURCE_NOT_FOUND"));
        doThrow(new PageApiException(403, "FORBIDDEN", "没有系统权限"))
                .when(access).resolve("ZQJ-01", null, "field-log:read", admin);
        mvc.perform(history("super/behavior-events/ENC-7").principal(admin)).andExpect(status().isForbidden());
        verifyNoInteractions(data, statistics, alarms, live);
    }

    @Test void realtimeAndAlarmRoutesStillUseTheirOwnServices() throws Exception {
        mvc.perform(get("/api/super/field-points/realtime").param("systemCode", "ZQJ-01").principal(admin))
                .andExpect(status().isOk());
        verify(live).realtime("ZQJ-01", null, null, null, null, admin);
        mvc.perform(get("/api/command-center/events/ALARM-7").param("systemCode", "ZQJ-01").principal(admin))
                .andExpect(status().isOk());
        verify(alarms).event("ZQJ-01", "ALARM-7", admin);
        verifyNoInteractions(access, data, statistics);
    }

    @Test void legacyDetailOnlyFallsBackToRetiredHistoryWhenNoAlarmMatches() throws Exception {
        when(alarms.event("ZQJ-01", "ENC-7", admin))
                .thenThrow(new PageApiException(404, "EVENT_NOT_FOUND", "告警不存在"));
        mvc.perform(history("command-center/events/ENC-7").principal(admin))
                .andExpect(status().isGone()).andExpect(jsonPath("$.data.errorCode").value("BEHAVIOR_HISTORY_RETIRED"));
        verify(access).resolve("ZQJ-01", null, "field-log:read", admin);
        verifyNoInteractions(data, statistics);
    }
}
