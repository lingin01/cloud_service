package com.company.project.controller;

import com.company.project.domain.bo.ForceDisplaySettings;
import com.company.project.domain.exception.PageApiException;
import com.company.project.domain.param.cleaning.CleaningOperationContext;
import com.company.project.presentation.web.PageAccess;
import com.company.project.repository.cleaning.ForceSettingsStore;
import com.company.project.security.ParameterPageAccess;
import com.company.project.service.CleaningService;
import com.company.project.service.CleaningStatisticsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ForceSettingsControllerTest {
    private static final String REQUEST = """
            {"systemCode":"ZQJ-01","requestId":"sample-1","expectedVersion":"0","sensorLowerKg":40,
             "sensorUpperKg":1400,"confirmationPassword":"test-confirmation"}
            """;
    private final PageAccess access = mock(PageAccess.class);
    private final ParameterPageAccess passwords = mock(ParameterPageAccess.class);
    private final ForceSettingsStore store = mock(ForceSettingsStore.class);
    private final CleaningService cleaning = mock(CleaningService.class);
    private final CleaningStatisticsService runtime = mock(CleaningStatisticsService.class);
    private MockMvc mvc;

    @BeforeEach void setup() {
        when(access.resolve(eq("ZQJ-01"),eq("sample-1"),anyString(),any())).thenReturn(new PageAccess.Resolved(null,
                new CleaningOperationContext("sample-1","plc-test","operator",Set.of())));
        mvc = MockMvcBuilders.standaloneSetup(new ForceSettingsController(access,passwords,store,runtime,cleaning))
                .setControllerAdvice(new PageWebExceptionHandler()).build();
    }

    @ParameterizedTest @ValueSource(strings={"normal", "advanced", "super", "command-center"})
    void allAliasesEnforceTheIndependentConfirmation(String alias) throws Exception {
        String path = "/api/" + alias + "/parameter-settings/force-limits";
        mvc.perform(put(path).principal(new TestingAuthenticationToken("operator",null,"ROLE_ADVANCED"))
                .header(ParameterPageAccess.HEADER,"test-token").contentType("application/json").content(REQUEST))
                .andExpect(status().isForbidden());
        doThrow(new PageApiException(403,"FORCE_CONFIRMATION_INVALID","拉力确认密码错误"))
                .when(passwords).requireForceConfirmation("plc-test","test-confirmation");
        mvc.perform(put(path).principal(new TestingAuthenticationToken("operator",null,"ROLE_SUPER"))
                .header(ParameterPageAccess.HEADER,"test-token").contentType("application/json").content(REQUEST))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.data.errorCode").value("FORCE_CONFIRMATION_INVALID"));
        verify(passwords).require(eq("plc-test"),any(),eq("test-token"));
        verifyNoInteractions(store,runtime,cleaning);
    }

    @Test void aRefreshFailureRetainsTheCommittedReceipt() throws Exception {
        when(cleaning.withAutomaticRunState(any())).thenAnswer(call -> call.<Supplier<?>>getArgument(0).get());
        when(store.save(eq("plc-test"),eq("operator"),eq("sample-1"),eq(0L),any(),any(),any()))
                .thenReturn(new ForceDisplaySettings(1,BigDecimal.valueOf(40),BigDecimal.valueOf(1400),null,null,null,null));
        when(runtime.runtimeEnabled()).thenReturn(true);
        doThrow(new IllegalStateException("fixture failure")).when(runtime).refreshRuntimeConfiguration("plc-test");
        mvc.perform(put("/api/command-center/parameter-settings/force-limits")
                .principal(new TestingAuthenticationToken("operator",null,"ROLE_SUPER"))
                .header(ParameterPageAccess.HEADER,"test-token").contentType("application/json").content(REQUEST))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.version").value("1"))
                .andExpect(jsonPath("$.data.motorUpperKg").value(2800))
                .andExpect(jsonPath("$.data.receipt.saveStatus").value("SAVED"))
                .andExpect(jsonPath("$.data.receipt.refreshStatus").value("PENDING"))
                .andExpect(jsonPath("$.data.confirmationPassword").doesNotExist());
    }

    @Test void readsTheOriginalReceiptAndRefreshStatusWithoutSavingAgain() throws Exception {
        var saved = new ForceDisplaySettings(1,BigDecimal.valueOf(40),BigDecimal.valueOf(1400),null,null,null,null);
        when(store.receipt("plc-test","operator","sample-1")).thenReturn(Optional.of(saved));
        when(runtime.runtimeEnabled()).thenReturn(true);
        when(runtime.runtimeConfiguration("plc-test")).thenReturn(Map.of("forceDisplaySettings",saved));
        mvc.perform(get("/api/command-center/parameter-settings/force-limits")
                .principal(new TestingAuthenticationToken("operator",null,"ROLE_SUPER"))
                .param("systemCode","ZQJ-01").param("requestId","sample-1")
                .header(ParameterPageAccess.HEADER,"test-token"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.confirmationPasswordRequired").value(true))
                .andExpect(jsonPath("$.data.receipt.requestId").value("sample-1"))
                .andExpect(jsonPath("$.data.receipt.refreshStatus").value("REFRESHED"));
        verify(store, never()).save(anyString(),anyString(),anyString(),anyLong(),any(),any(),any());
        verify(runtime, never()).refreshRuntimeConfiguration(anyString());
    }
}
