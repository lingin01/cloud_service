package com.company.project.controller;

import com.company.project.domain.exception.PageApiException;
import com.company.project.presentation.web.ForceDisplayQueryService;
import com.company.project.presentation.web.SuperBehaviorLogQueryService;
import com.company.project.presentation.web.SuperForceDiagnosticService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDate;
import java.util.List;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ForceCollectionDatesControllerTest {
    private final ForceDisplayQueryService display=mock(ForceDisplayQueryService.class);
    private MockMvc mvc;
    private static final String PREFIX="/api/command-center/data-management/";

    @BeforeEach void setup() {
        var mapper=new ObjectMapper().findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        mvc=MockMvcBuilders.standaloneSetup(new ForceDataController(display,mock(SuperBehaviorLogQueryService.class),
                        mock(SuperForceDiagnosticService.class)))
                .setControllerAdvice(new PageWebExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper)).build();
    }

    @Test void routesSelectTheCorrectDatasetAndReturnOnlyIsoDates() throws Exception {
        when(display.managementDates(any(),any(),eq(false))).thenReturn(new ForceDisplayQueryService.CollectionDates(
                List.of(LocalDate.of(2026,11,10),LocalDate.of(2026,11,23))));
        when(display.managementDates(any(),any(),eq(true))).thenReturn(new ForceDisplayQueryService.CollectionDates(List.of()));
        mvc.perform(get(PREFIX+"force-readings/dates").param("systemCode","ZQJ-01"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.dates[0]").value("2026-11-10"))
                .andExpect(jsonPath("$.data.dates[1]").value("2026-11-23"))
                .andExpect(jsonPath("$.data.entries").doesNotExist());
        mvc.perform(get(PREFIX+"device-force-totals/dates").param("systemCode","ZQJ-01"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.dates").isEmpty());
        verify(display).managementDates(argThat(q -> "ZQJ-01".equals(q.getSystemCode())),isNull(),eq(false));
        verify(display).managementDates(argThat(q -> "ZQJ-01".equals(q.getSystemCode())),isNull(),eq(true));
    }

    @Test void requiresSystemCodeAndDoesNotHideAuthorizationOrDatabaseFailures() throws Exception {
        mvc.perform(get(PREFIX+"force-readings/dates")).andExpect(status().isBadRequest());
        mvc.perform(get(PREFIX+"force-readings").param("systemCode","ZQJ-01").param("fromAt","invalid-time"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.data.errorCode").value("INVALID_RANGE"));
        verifyNoInteractions(display);
        doThrow(new PageApiException(403,"FORBIDDEN","没有系统权限")).when(display).managementDates(any(),any(),eq(false));
        mvc.perform(get(PREFIX+"force-readings/dates").param("systemCode","ZQJ-01"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.data.errorCode").value("FORBIDDEN"));
        doThrow(new DataAccessResourceFailureException("unavailable")).when(display).managementDates(any(),any(),eq(true));
        mvc.perform(get(PREFIX+"device-force-totals/dates").param("systemCode","ZQJ-01"))
                .andExpect(status().isInternalServerError()).andExpect(jsonPath("$.data.errorCode").value("INTERNAL_ERROR"));
    }

    @Test void managementListsExposeSampleTimeWithoutRunNavigationFields() throws Exception {
        var row = new com.company.project.repository.cleaning.ForceManagementData.Entry(
                "sample-1", "动力一号", "钢绳一号", java.math.BigDecimal.ONE,
                new java.math.BigDecimal("0.42"), new java.math.BigDecimal("5"),
                java.time.OffsetDateTime.parse("2026-11-23T10:00:00+08:00"));
        var page = new ForceDisplayQueryService.ManagementPage(List.of(row),1,1,12);
        for (boolean totals : new boolean[]{false,true}) {
            doReturn(page).when(display).managementPage(any(),any(),eq(totals));
            mvc.perform(get(PREFIX+(totals ? "device-force-totals" : "force-readings"))
                            .param("systemCode","ZQJ-01")
                            .param("fromAt","2026-11-23T00:00:00+08:00")
                            .param("toAt","2026-11-24T00:00:00+08:00"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.pageSize").value(12))
                    .andExpect(jsonPath("$.data.entries[0].sampledAt").value("2026-11-23T10:00:00+08:00"))
                    .andExpect(jsonPath("$.data.entries[0].recordCode").doesNotExist())
                    .andExpect(jsonPath("$.data.entries[0].runId").doesNotExist())
                    .andExpect(jsonPath("$.data.entries[0].runNo").doesNotExist());
        }
    }

    @Test void combinedOptionsReturnPageSpecificSourcesAndOmitLatestWhenEmpty() throws Exception {
        var date=LocalDate.of(2026,11,23);
        var device=new com.company.project.repository.cleaning.ForceDataQueries.DeviceChoice("1","动力一号");
        var detail=new com.company.project.repository.cleaning.ForceManagementData.SourceChoice("1","ROPE_1","钢绳1-1");
        var total=new com.company.project.repository.cleaning.ForceManagementData.SourceChoice("1","SENSOR_TOTAL","传感器总拉力");
        doReturn(new ForceDisplayQueryService.ManagementFilterOptions(List.of(date),date,List.of(device),List.of(detail)))
                .when(display).managementFilterOptions(any(),any(),eq(false));
        doReturn(new ForceDisplayQueryService.ManagementFilterOptions(List.of(),null,List.of(device),List.of(total)))
                .when(display).managementFilterOptions(any(),any(),eq(true));
        mvc.perform(get(PREFIX+"force-readings/filter-options").param("systemCode","ZQJ-01"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.latestDate").value("2026-11-23"))
                .andExpect(jsonPath("$.data.dates[0]").value("2026-11-23"))
                .andExpect(jsonPath("$.data.devices[0].id").value("1"))
                .andExpect(jsonPath("$.data.sources[0].sourceKey").value("ROPE_1"));
        mvc.perform(get(PREFIX+"device-force-totals/filter-options").param("systemCode","ZQJ-01"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.dates").isEmpty())
                .andExpect(jsonPath("$.data.latestDate").doesNotExist())
                .andExpect(jsonPath("$.data.sources[0].sourceKey").value("SENSOR_TOTAL"));
    }
}
