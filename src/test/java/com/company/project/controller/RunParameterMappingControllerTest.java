package com.company.project.controller;

import com.company.project.config.PlcAccessProperties;
import com.company.project.domain.exception.PageApiException;
import com.company.project.infrastructure.plc.PlcDeviceService;
import com.company.project.repository.cleaning.*;
import com.company.project.service.CleaningService;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static com.company.project.repository.cleaning.PlcPublishedConfigurationStore.PublicationOutcome.PUBLISHED;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.hasKey;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class RunParameterMappingControllerTest {
    private static final String PATH = "/api/super/management/systems/1/sources/2";
    private final ManagementArchiveStore archive = mock(ManagementArchiveStore.class);
    private final PlcPublishedConfigurationStore configs = mock(PlcPublishedConfigurationStore.class);
    private final PlcDeviceService devices = mock(PlcDeviceService.class);
    private final CommunicationMaintenanceStore maintenance = mock(CommunicationMaintenanceStore.class);
    private final CleaningService cleaning = mock(CleaningService.class);
    private final PlcAccessProperties properties = new PlcAccessProperties();
    private final PlcPublishedConfigurationStore.Source source = new PlcPublishedConfigurationStore.Source(1,2,"plc-001","cabinet","MODBUS_TCP",true);
    private MockMvc mvc;
    private PlcAccessProperties.Device template;

    @BeforeEach void prepare() {
        when(archive.systems()).thenReturn(List.of(new ManagementArchiveStore.SystemRow("1","ZQJ-01","system","tank",true,false,4, Set.of())));
        when(configs.source(1,2)).thenReturn(source);
        template = new PlcAccessProperties.Device();
        template.setId("plc-001");
        var other = new PlcAccessProperties.Device();
        other.setId("other-source");
        properties.setDevices(List.of(other, template));
        var controller = new DeviceManagementController(archive, configs, properties, devices, maintenance, cleaning);
        // Match application.yml: null fields are normally omitted in the production response.
        var converter = new MappingJackson2HttpMessageConverter(Jackson2ObjectMapperBuilder.json()
                .serializationInclusion(JsonInclude.Include.NON_NULL)
                .featuresToDisable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).build());
        mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new PageWebExceptionHandler())
                .setMessageConverters(converter).build();
    }

    @Test void usesTheLoadedSourceTemplateAndReturnsTheAllocatedVersionWithoutSendingCommands() throws Exception {
        var definition = new PlcPublishedConfigurationStore.Definition(template, template.collectionPolicy());
        when(configs.publishRunParameterMapping(1,2,5,"operator",template))
                .thenReturn(new PlcPublishedConfigurationStore.PublicationView(9,definition,PUBLISHED));
        mvc.perform(put(PATH + "/run-parameter-mapping").principal(user("SUPER"))
                        .contentType("application/json").content("{\"expectedVersion\":5}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.outcome").value("PUBLISHED"))
                .andExpect(jsonPath("$.data.version").value(9));
        verify(configs).publishRunParameterMapping(1,2,5,"operator",template);
        verify(configs, never()).draft(any(), anyString());
        verifyNoInteractions(devices,maintenance,cleaning);
    }

    @ParameterizedTest @ValueSource(longs = {0,5,9})
    void publishedAndActuallyAdoptedVersionsAreReturnedIndependently(long adopted) throws Exception {
        template.setConfigurationVersion(9L);
        when(configs.current(source)).thenReturn(new PlcPublishedConfigurationStore.View(9,
                new PlcPublishedConfigurationStore.Definition(template, template.collectionPolicy(),9L)));
        when(devices.appliedMappingVersion("plc-001")).thenReturn(adopted == 0 ? Optional.empty() : Optional.of(adopted));
        mvc.perform(get(PATH + "/configuration").principal(user("SUPER")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.published.version").value(9))
                .andExpect(jsonPath("$.data.published.definition.device.configurationVersion").value(9))
                .andExpect(jsonPath("$.data").value(hasKey("appliedVersion")))
                .andExpect(adopted == 0 ? jsonPath("$.data.appliedVersion").value(nullValue())
                        : jsonPath("$.data.appliedVersion").value(adopted))
                .andExpect(jsonPath("$.data").value(hasKey("firstRead")))
                .andExpect(jsonPath("$.data.firstRead").value(nullValue()));
        if (adopted != 9) verify(devices, never()).firstMappingRead(anyString(), anyLong());
        verify(configs, never()).draft(any(), anyString());
    }

    @Test void laterSystemPublicationDoesNotReplaceTheSourcesMappingOrAdoptedVersion() throws Exception {
        template.setConfigurationVersion(9L);
        when(configs.current(source)).thenReturn(new PlcPublishedConfigurationStore.View(12,
                new PlcPublishedConfigurationStore.Definition(template, template.collectionPolicy(),11L)));
        when(devices.appliedMappingVersion("plc-001")).thenReturn(Optional.of(9L));
        var observedAt = Instant.parse("2026-11-26T00:00:00Z");
        when(devices.firstMappingRead("plc-001", 9L))
                .thenReturn(Optional.of(new PlcDeviceService.FirstRead(9L, observedAt)));
        mvc.perform(get(PATH + "/configuration").principal(user("SUPER")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.published.version").value(12))
                .andExpect(jsonPath("$.data.published.definition.device.configurationVersion").value(9))
                .andExpect(jsonPath("$.data.appliedVersion").value(9))
                .andExpect(jsonPath("$.data.firstRead.mappingVersion").value(9))
                .andExpect(jsonPath("$.data.firstRead.observedAt").value(observedAt.toString()));
    }

    @ParameterizedTest @ValueSource(strings = {"NORMAL","ADVANCED"})
    void onlySuperMayReadOrPublishMappings(String role) throws Exception {
        mvc.perform(get(PATH + "/configuration").principal(user(role))).andExpect(status().isForbidden());
        mvc.perform(put(PATH + "/run-parameter-mapping").principal(user(role))
                .contentType("application/json").content("{\"expectedVersion\":5}")).andExpect(status().isForbidden());
        verifyNoInteractions(configs,devices,maintenance,cleaning);
    }

    @Test void nonexistentSystemDoesNotReadOrPublishOtherSource() throws Exception {
        when(archive.systems()).thenReturn(List.of());
        mvc.perform(put(PATH + "/run-parameter-mapping").principal(user("SUPER"))
                        .contentType("application/json").content("{\"expectedVersion\":5}"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.data.errorCode").value("SYSTEM_NOT_FOUND"));
        verifyNoInteractions(configs,devices,maintenance,cleaning);
    }

    @Test void missingLoadedTemplateIsExplicitAndDoesNotPublish() throws Exception {
        properties.setDevices(List.of());
        mvc.perform(put(PATH + "/run-parameter-mapping").principal(user("SUPER"))
                        .contentType("application/json").content("{\"expectedVersion\":5}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.data.errorCode").value("PARAMETER_TEMPLATE_UNAVAILABLE"));
        verify(configs, never()).publishRunParameterMapping(anyLong(),anyLong(),anyLong(),anyString(),any());
    }

    @ParameterizedTest @ValueSource(strings = {"{}","{\"expectedVersion\":-1}","{\"expectedVersion\":null}"})
    void baselineIsRequiredAndNonnegative(String body) throws Exception {
        mvc.perform(put(PATH + "/run-parameter-mapping").principal(user("SUPER"))
                .contentType("application/json").content(body)).andExpect(status().isBadRequest());
        verifyNoInteractions(configs,devices,maintenance,cleaning);
    }

    @ParameterizedTest @ValueSource(strings = {"VERSION_CONFLICT","PLC_COMMUNICATION_NOT_STOPPED","SYSTEM_RUN_ACTIVE","PLC_MAPPING_NOT_PUBLISHED"})
    void publicationFailureKeepsThePublicConflictCode(String code) throws Exception {
        when(configs.publishRunParameterMapping(1,2,5,"operator",template)).thenThrow(new PageApiException(409,code,"blocked"));
        mvc.perform(put(PATH + "/run-parameter-mapping").principal(user("SUPER"))
                        .contentType("application/json").content("{\"expectedVersion\":5}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.data.errorCode").value(code));
        verifyNoInteractions(devices,maintenance,cleaning);
    }

    private static UsernamePasswordAuthenticationToken user(String role) {
        return new UsernamePasswordAuthenticationToken("operator","",List.of(new SimpleGrantedAuthority("ROLE_" + role)));
    }
}
