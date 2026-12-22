package com.company.project.cleaning;

import com.company.project.config.SecurityConfig;
import com.company.project.controller.*;
import com.company.project.domain.User;
import com.company.project.domain.AccountProjections.SessionAccount;
import com.company.project.domain.bo.CleaningCommandStatusBo;
import com.company.project.domain.bo.CleaningSettingsBo;
import com.company.project.domain.bo.CleaningSettingsViewBo;
import com.company.project.domain.bo.StoredSettingsBo;
import com.company.project.domain.bo.page.PageSystemBo;
import com.company.project.domain.bo.plc.PlcParameterMapping;
import com.company.project.domain.exception.PageApiException;
import com.company.project.domain.param.cleaning.CleaningOperationContext;
import com.company.project.presentation.web.*;
import com.company.project.security.*;
import com.company.project.service.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.time.LocalTime;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest({CommandCenterController.class, AlarmEventController.class, DataExportController.class})
@Import({SecurityConfig.class, JwtAuthenticationFilter.class, RolePermissionService.class,
        CleaningWebConverter.class, PageAccess.class, PageSnapshotConverter.class,
        CommandCenterPresentation.class, AlarmEventPresentation.class, DataExportPresentation.class})
class CommandCenterControllerTest {
    @Autowired MockMvc mvc;
    @MockBean UserService users;
    @MockBean CleaningLobbyService lobby;
    @MockBean JwtTokenProvider tokens;
    @MockBean HomeStreamPresentation stream;
    @MockBean com.company.project.repository.cleaning.AlarmPopupStore alarmPopups;
    @MockBean SuperBehaviorLogQueryService behaviorLogs;
    @MockBean com.company.project.security.ParameterPageAccess parameterAccess;
    @MockBean com.company.project.config.PlcAccessProperties plc;

    private User current;
    private PageSystemBo system;

    @BeforeEach void configureActualIdentity() {
        current = new User();
        current.setUsername("alice"); current.setStatus(1); current.setRoleCode("SUPER");
        when(users.findSessionAccountByUsername("alice")).thenAnswer(call ->
                new SessionAccount(42L, current.getUsername(), current.getRoleCode(), current.getStatus()));
        system = new PageSystemBo("SITE-01", "测试档案名称", "actual-plc", List.of(
                new PageSystemBo.Winch("WINCH-A", "测试动力名称", "axis-a", 1, List.of(
                        new PageSystemBo.Sensor("SENSOR-A", "左索", "sensor-a", "rope-a", 1),
                        new PageSystemBo.Sensor("SENSOR-B", "右索", "sensor-b", "rope-b", 2)))), Set.of("alice"));
        when(lobby.pageSystem(any(), eq("SITE-01"), anyString())).thenAnswer(invocation -> {
            CleaningOperationContext context = invocation.getArgument(0);
            String permission = invocation.getArgument(2);
            if (!context.permissions().contains(permission)) throw new AccessDeniedException("denied");
            return system;
        });
        when(lobby.queryRealtime(any())).thenReturn(Optional.empty());
        when(lobby.querySettings(any())).thenReturn(new CleaningSettingsViewBo("actual-plc", "NOT_SYNCHRONIZED", null, null));
    }

    @Test void allNewReadRoutesRequireLoginBeforeParametersOrServices() throws Exception {
        for (String path : List.of("home", "home/stream", "winch/detail", "winch/tension/trend", "archive",
                "history/list", "history/detail", "history/point", "parameter-settings", "commands/cmd-1",
                "commands/by-request/req-1", "winch/tension/average-comparison",
                "alarms/latest", "alarms/history", "events/history", "events/event-1", "exports",
                "exports/task-1", "exports/task-1/files/file-1")) {
            mvc.perform(get("/api/command-center/" + path)).andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.data.errorCode").value("UNAUTHENTICATED"));
        }
        mvc.perform(post("/api/command-center/emergency-stop")).andExpect(status().isUnauthorized());
        mvc.perform(put("/api/command-center/parameter-settings")).andExpect(status().isUnauthorized());
        mvc.perform(put("/api/command-center/winch/tension-thresholds")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/command-center/exports")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/auth/user-info")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/auth/logout")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/users")).andExpect(status().isUnauthorized());
        verifyNoInteractions(lobby);
    }

    @Test void refreshTokenCannotReadNewPages() throws Exception {
        when(tokens.validateToken("refresh")).thenReturn(true);
        when(tokens.isRefreshToken("refresh")).thenReturn(true);
        mvc.perform(get("/api/command-center/home").param("systemCode", "SITE-01")
                .header("Authorization", "Bearer refresh")).andExpect(status().isUnauthorized());
        verifyNoInteractions(lobby);
    }

    @Test @WithMockUser(username = "alice", roles = "SUPER")
    void homeUsesMappedPlcAndMarksOfflineDisplayValues() throws Exception {
        mvc.perform(get("/api/command-center/home").param("systemCode", "SITE-01"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.systemCode").value("SITE-01"))
                .andExpect(jsonPath("$.data.available").value(false))
                .andExpect(jsonPath("$.data.systemCurrentHeight").value(1.0))
                .andExpect(jsonPath("$.data.sensors[0].sensorCode").value("SENSOR-A"))
                .andExpect(jsonPath("$.data.sensors[0].pressure").value(0))
                .andExpect(jsonPath("$.data.sensors[0].quality").value("OFFLINE"));
        verify(lobby).queryRealtime(argThat(context -> context.deviceId().equals("actual-plc")));
    }

    @Test @WithMockUser(username = "alice", roles = "SUPER")
    void homeReturnsThePlcScheduleSeparatelyFromTheFirstStart() throws Exception {
        when(lobby.savedStartTime(any())).thenReturn(Optional.of(LocalTime.of(8, 30)));
        when(lobby.nextStartTime(any())).thenReturn(Optional.of(new com.company.project.domain.bo.plc.NextStartReading(
                java.time.LocalDateTime.of(2026,12,3,14,20), true)));
        mvc.perform(get("/api/command-center/home").param("systemCode","SITE-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.startTime").value("08:30"))
                .andExpect(jsonPath("$.data.nextStartTime").value("14:20"))
                .andExpect(jsonPath("$.data.nextStartDate").value("2026-12-03"))
                .andExpect(jsonPath("$.data.nextStartTimeRetained").value(true));
    }

    @Test @WithMockUser(username = "alice", roles = "SUPER")
    void offlineHomeCarriesConfiguredFirstStartWithoutInventingNextSchedule() throws Exception {
        when(lobby.savedStartTime(any())).thenReturn(Optional.of(LocalTime.of(0, 0)));
        mvc.perform(get("/api/command-center/home").param("systemCode", "SITE-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.startTime").value("00:00"))
                .andExpect(jsonPath("$.data.nextStartTime").doesNotExist());
        verify(lobby).savedStartTime(argThat(context -> context.deviceId().equals("actual-plc")));
    }

    @Test @WithMockUser(username = "alice", roles = "SUPER")
    void checksActualEnabledAccountAndCurrentPermissions() throws Exception {
        current.setStatus(0);
        mvc.perform(get("/api/command-center/home").param("systemCode", "SITE-01")).andExpect(status().isForbidden());
        verify(lobby, never()).queryRealtime(any());
        current.setStatus(1); current.setRoleCode("VIEWER");
        mvc.perform(post("/api/command-center/emergency-stop").contentType("application/json")
                .content("{\"systemCode\":\"SITE-01\",\"requestId\":\"request-1\"}"))
                .andExpect(status().isForbidden());
        verify(lobby, never()).emergencyStop(any());
    }

    @Test @WithMockUser(username = "alice", roles = "SUPER")
    void acceptedEmergencyUsesLoggedInOperatorAndBusinessCode200() throws Exception {
        var now = Instant.now();
        when(lobby.emergencyStop(any())).thenReturn(new CleaningCommandStatusBo("request-1", "command-1", "actual-plc",
                "emergency_stop", CleaningCommandStatusBo.State.QUEUED, "QUEUED", "等待下发", now, now.plusSeconds(30), now));
        mvc.perform(post("/api/command-center/emergency-stop").contentType("application/json")
                .content("{\"systemCode\":\"SITE-01\",\"requestId\":\"request-1\",\"operatorId\":\"mallory\"}"))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.commandCode").value("command-1"))
                .andExpect(jsonPath("$.data.deviceExecutionConfirmed").value(false));
        verify(lobby).emergencyStop(argThat(request -> request.context().operatorId().equals("alice")
                && request.context().deviceId().equals("actual-plc")));
    }

    @Test @WithMockUser(username = "alice", roles = "SUPER")
    void commandLookupUsesCommandCodeAndDoesNotReportWriteAckAsStopped() throws Exception {
        var now = Instant.now();
        when(lobby.queryOperationByCommandCode(any(), eq("command-1"))).thenReturn(Optional.of(
                new CleaningCommandStatusBo("request-1", "command-1", "actual-plc", "emergency_stop",
                        CleaningCommandStatusBo.State.SUCCEEDED, "PLC_EMERGENCY_WRITE_CONFIRMED", "写应答", now, now.plusSeconds(30), now)));
        mvc.perform(get("/api/command-center/commands/command-1").param("systemCode", "SITE-01"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.phase").value("WRITE_CONFIRMED"))
                .andExpect(jsonPath("$.data.requestSent").value(true))
                .andExpect(jsonPath("$.data.writeAcknowledged").value(true))
                .andExpect(jsonPath("$.data.deviceExecutionConfirmed").value(false));
        verify(lobby, never()).queryOperation(any(), anyString());
    }

    @Test @WithMockUser(username = "alice", roles = "SUPER")
    void currentFrontendQueriesBindButMissingBusinessReturnsExplicit503() throws Exception {
        mvc.perform(get("/api/command-center/winch/tension/trend").param("systemCode", "SITE-01")
                .param("winchCode", "WINCH-A").param("viewType", "FORCE_COMPARISON").param("comparisonView", "COUNT"))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.data.errorCode").value("HISTORY_NOT_READY"));
        mvc.perform(get("/api/command-center/history/detail").param("systemCode", "SITE-01")
                .param("recordCode", "RUN-1").param("yearGrouping", "MONTH").param("resolution", "RAW"))
                .andExpect(status().isServiceUnavailable());
        mvc.perform(get("/api/command-center/history/list").param("systemCode", "SITE-01").param("scope", "RUN")
                .param("startTime", "2026-10-01T00:00:00+08:00").param("endTime", "2026-10-27T00:00:00+08:00")
                .param("endExclusive", "true").param("includeAvailableDates", "true"))
                .andExpect(status().isServiceUnavailable());
        mvc.perform(get("/api/command-center/alarms/latest").param("systemCode", "SITE-01"))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.data.errorCode").value("EVENTS_NOT_READY"));
        mvc.perform(get("/api/command-center/alarms/history").param("systemCode", "SITE-01").param("levels", ""))
                .andExpect(status().isServiceUnavailable());
        mvc.perform(get("/api/command-center/exports").param("systemCode", "SITE-01"))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.data.errorCode").value("EXPORT_NOT_READY"));
    }

    @Test @WithMockUser(username = "alice", roles = "SUPER")
    void rejectsMissingWriteIdentityAndOutOfBudgetWithoutSubmittingCommands() throws Exception {
        mvc.perform(post("/api/command-center/emergency-stop").contentType("application/json")
                .content("{\"systemCode\":\"SITE-01\"}")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/command-center/history/detail").param("systemCode", "SITE-01").param("recordCode", "RUN-1")
                .param("maxPointsPerSeries", "2001")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/command-center/history/detail").param("systemCode", "SITE-01").param("recordCode", "RUN-1")
                .param("yearGrouping", "YEAR")).andExpect(status().isBadRequest());
        verify(lobby, never()).emergencyStop(any());
    }

    @Test @WithMockUser(username = "alice", roles = "SUPER")
    void independentArchiveRangesAndLegacyRejectionAreBoundAtHttpBoundary() throws Exception {
        var query = get("/api/command-center/archive").param("systemCode", "SITE-01").param("winchCode", "WINCH-A")
                .param("metric", "SPEED").param("period", "WEEK").param("comparisonType", "SELECTED_PERIODS")
                .param("changeStartDate", "2026-10-01").param("changeEndDate", "2026-10-08")
                .param("currentStartDate", "2026-10-08").param("currentEndDate", "2026-10-15")
                .param("referenceStartDate", "2026-09-01").param("referenceEndDate", "2026-09-08");
        mvc.perform(query).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.data.errorCode").value("STATISTICS_NOT_READY"));
        mvc.perform(query.param("compareStart", "2026-10-01")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.errorCode").value("RANGE_INCOMPLETE"));
    }

    @Test @WithMockUser(username = "alice", roles = "SUPER")
    void configurationsRemainUnconfirmedAndWritesDoNotReachPlc() throws Exception {
        mvc.perform(get("/api/command-center/parameter-settings").param("systemCode", "SITE-01"))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.data.errorCode").value("PARAMETER_SETTINGS_UNCONFIRMED"));
        mvc.perform(put("/api/command-center/parameter-settings").contentType("application/json")
                .content("{\"systemCode\":\"SITE-01\",\"requestId\":\"p-1\",\"expectedVersion\":\"1\",\"startTime\":\"08:00\",\"intervalMinutes\":30,\"speedMPerMinute\":5}"))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.data.errorCode").value("PARAMETER_SETTINGS_UNCONFIRMED"));
        mvc.perform(put("/api/command-center/winch/tension-thresholds").contentType("application/json")
                .content("{\"systemCode\":\"SITE-01\",\"winchCode\":\"WINCH-A\",\"requestId\":\"t-1\",\"expectedVersion\":\"1\",\"thresholds\":[{\"sensorCode\":\"SENSOR-A\",\"alarmThreshold\":0.8,\"safetyValue\":1.2},{\"sensorCode\":\"SENSOR-B\",\"alarmThreshold\":0.8,\"safetyValue\":1.2}]}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.data.errorCode").value("THRESHOLD_SETTINGS_MOVED"));
        verify(lobby, never()).updateSettings(any());
    }

    @Test @WithMockUser(username = "alice", roles = "SUPER")
    void returnsObservedParametersAndTheirTimeWithoutASavedBaseline() throws Exception {
        var at = java.time.Instant.parse("2026-11-26T08:00:00Z");
        var observed = new com.company.project.domain.bo.CleaningSettingsBo(null,3900L,java.math.BigDecimal.valueOf(2),0);
        when(lobby.storedSettings(any())).thenReturn(new com.company.project.domain.bo.StoredSettingsBo(0,null,null,
                observed,"UNSUPPORTED",null,null,null,null,java.util.Map.of("intervalSeconds",
                new com.company.project.domain.bo.StoredSettingsBo.Observation(at,"GOOD"))));
        mvc.perform(get("/api/command-center/parameter-settings").param("systemCode", "SITE-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.savedVersion").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.savedSettings").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.appliedVersion").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.appliedSettings.startTime").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.appliedSettings.intervalMinutes").value(65))
                .andExpect(jsonPath("$.data.appliedSettings.topDwellSeconds").value(0))
                .andExpect(jsonPath("$.data.appliedObservations.intervalMinutes.observedAt").value(at.toString()))
                .andExpect(jsonPath("$.data.canAttemptWrite").value(false));
        verify(lobby, never()).saveSettings(any(),anyLong(),any());
    }

    @Test @WithMockUser(username = "alice", roles = "SUPER")
    void parameterViewExplainsTheLockAndApiRejectsIntervalsOverSevenDays() throws Exception {
        var saved=new com.company.project.domain.bo.CleaningSettingsBo(java.time.LocalTime.of(8,0),1800L,
                java.math.BigDecimal.valueOf(3),120);
        when(lobby.storedSettings(any())).thenReturn(new com.company.project.domain.bo.StoredSettingsBo(
                0, saved, null, null, "SAVED", null));
        when(lobby.parameterEditBlockedReason(any())).thenReturn("请等待一次完整上行和下行结束");
        mvc.perform(get("/api/command-center/parameter-settings").param("systemCode", "SITE-01"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.canEdit").value(true))
                .andExpect(jsonPath("$.data.canAttemptWrite").value(false))
                .andExpect(jsonPath("$.data.writeBlockedReason").value("请等待一次完整上行和下行结束"));
        mvc.perform(put("/api/command-center/parameter-settings").contentType("application/json")
                .content("{\"systemCode\":\"SITE-01\",\"requestId\":\"p-max\",\"expectedVersion\":\"0\",\"startTime\":\"08:00\",\"intervalMinutes\":10081,\"speedMPerMinute\":5}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("运行间隔最多为7天"));
        verify(lobby, never()).saveSettings(any(), anyLong(), any());
    }

    @Test @WithMockUser(username = "alice", roles = "NORMAL")
    void malformedMinuteValuesCannotReachParameterSave() throws Exception {
        current.setRoleCode("NORMAL");
        var valid = """
                {"systemCode":"SITE-01","requestId":"invalid-param","expectedVersion":"0",
                 "startTime":"08:30","intervalMinutes":90,"speedMPerMinute":5,"topStayTime":15}
                """;
        for (String invalid : List.of(valid.replace("08:30", "08:30:00"),
                valid.replace(":90", ":90.5"), valid.replace("\"speedMPerMinute\":5", "\"speedMPerMinute\":5.5"),
                valid.replace("\"topStayTime\":15", "\"topDwellSeconds\":61"),
                valid.replace(":15}", ":15,\"topDwellSeconds\":60}"))) {
            mvc.perform(put("/api/command-center/parameter-settings").contentType("application/json").content(invalid))
                    .andExpect(status().isBadRequest());
        }
        verify(lobby, never()).saveSettings(any(), anyLong(), any());
    }

    @Test @WithMockUser(username = "alice", roles = "SUPER")
    void parameterReceiptsKeepPollingUntilReadbackAndShowTheSavedValuesAfterConfirmation() throws Exception {
        var now = Instant.now();
        var value = new CleaningSettingsBo(LocalTime.of(8, 30), 5400L, BigDecimal.valueOf(5), 900, BigDecimal.valueOf(3));
        var plan = new PlcParameterMapping.WriteEvidence(12L, 7L, "test-session", PlcParameterMapping.writes(value));
        var sent = new CleaningCommandStatusBo.Transport(true, true, 8, now, plan, "PLC_PARAMETERS_M20_CONFIRMED");
        var waiting = new CleaningCommandStatusBo("p-22", "p-command", "actual-plc", "update_cleaning_parameters",
                CleaningCommandStatusBo.State.UNCONFIRMED, "PLC_SETTINGS_WRITTEN_STORAGE_PENDING", "等待读回",
                now, now.plusSeconds(30), now, sent);
        when(lobby.queryOperation(any(), eq("p-22"))).thenReturn(Optional.of(waiting));

        mvc.perform(get("/api/command-center/commands/by-request/p-22").param("systemCode", "SITE-01"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.commandStatus").value("AWAITING_READBACK"))
                .andExpect(jsonPath("$.data.phase").value("WRITE_CONFIRMED"))
                .andExpect(jsonPath("$.data.pointReadbackConfirmed").value(false))
                .andExpect(jsonPath("$.data.parameterDispatchConfirmed").value(true))
                .andExpect(jsonPath("$.data.confirmedWriteCount").value(8)).andExpect(jsonPath("$.data.expectedWriteCount").value(8));

        var readbackAt = now.plusMillis(1);
        var readbackFields = List.of("settingsStartHour","settingsStartMinute","settingsIntervalHour","settingsIntervalMinute",
                "settingsSpeed","settingsDownSpeed","settingsTopDwellHour","settingsTopDwellMinute");
        var readbackAddresses = List.of(105,106,108,109,110,91,111,112);
        var readings = java.util.stream.IntStream.range(0,8).mapToObj(i -> {
            int register = plan.writes().get(i).registers().get(0);
            return new PlcParameterMapping.Reading(readbackAddresses.get(i),readbackFields.get(i),
                    BigDecimal.valueOf(register),register,readbackAt,"GOOD");
        }).toList();
        var feedback = new PlcParameterMapping.Feedback("actual-plc", "p-22", 12L, 7L, "test-session",readbackAt,readings,null);
        var confirmed = new CleaningCommandStatusBo("p-22", "p-command", "actual-plc", "update_cleaning_parameters",
                CleaningCommandStatusBo.State.SUCCEEDED, "PLC_SETTINGS_READBACK_CONFIRMED", "已读回",
                now, now.plusSeconds(30), now.plusMillis(2), sent, feedback);
        when(lobby.queryOperation(any(), eq("p-22"))).thenReturn(Optional.of(confirmed));
        var observed = value;
        when(lobby.storedSettings(any())).thenReturn(new StoredSettingsBo(8, value, 8L, observed, "APPLIED", null).withReceipt(confirmed));

        mvc.perform(get("/api/command-center/commands/by-request/p-22").param("systemCode", "SITE-01"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.commandStatus").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data.phase").value("FEEDBACK_CONFIRMED"))
                .andExpect(jsonPath("$.data.parameterReadback").doesNotExist());
        mvc.perform(get("/api/command-center/commands/by-request/p-22").param("systemCode", "SITE-01")
                        .header(ParameterPageAccess.HEADER, "unlocked-test"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.parameterReadback.quality").value("GOOD"));
        verify(parameterAccess).require(eq("actual-plc"), any(), eq("unlocked-test"));
        doThrow(new PageApiException(403, "PARAMETER_ACCESS_REQUIRED", "请输入设置密码"))
                .when(parameterAccess).require(eq("actual-plc"), any(), eq("expired-test"));
        mvc.perform(get("/api/command-center/commands/by-request/p-22").param("systemCode", "SITE-01")
                        .header(ParameterPageAccess.HEADER, "expired-test"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.data.errorCode").value("PARAMETER_ACCESS_REQUIRED"));
        mvc.perform(get("/api/command-center/parameter-settings").param("systemCode", "SITE-01")
                        .header(ParameterPageAccess.HEADER, "unlocked-test"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.savedVersion").value("8"))
                .andExpect(jsonPath("$.data.appliedVersion").value("8"))
                .andExpect(jsonPath("$.data.appliedSettings.startTime").value("08:30"))
                .andExpect(jsonPath("$.data.appliedSettings.intervalMinutes").value(90))
                .andExpect(jsonPath("$.data.appliedSettings.speedMPerMinute").value(5))
                .andExpect(jsonPath("$.data.appliedSettings.topStayTime").value(15))
                .andExpect(jsonPath("$.data.appliedSettings.downSpeedMPerMinute").value(3))
                .andExpect(jsonPath("$.data.receipt.parameterReadback.sampledAt").exists())
                .andExpect(jsonPath("$.data.receipt.parameterReadback.startSecond").doesNotExist());

        var partialTransport = new CleaningCommandStatusBo.Transport(true, false, 5, now, plan, "PLC_WRITE_UNCONFIRMED");
        var timedOut = new CleaningCommandStatusBo("p-22", "p-command", "actual-plc", "update_cleaning_parameters",
                CleaningCommandStatusBo.State.UNCONFIRMED, "PLC_SETTINGS_READBACK_TIMEOUT", "部分写入后读回超时",
                now, now.plusSeconds(30), now.plusSeconds(30), partialTransport);
        when(lobby.queryOperation(any(), eq("p-22"))).thenReturn(Optional.of(timedOut));
        mvc.perform(get("/api/command-center/commands/by-request/p-22").param("systemCode", "SITE-01"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.commandStatus").value("UNCONFIRMED"))
                .andExpect(jsonPath("$.data.confirmedWriteCount").value(5)).andExpect(jsonPath("$.data.expectedWriteCount").value(8))
                .andExpect(jsonPath("$.data.errorCode").value("PLC_SETTINGS_READBACK_TIMEOUT"));
    }

    @Test @WithMockUser(username = "alice", roles = "NORMAL")
    void normalParameterRejectionIncludesTheOriginalSavedValues() throws Exception {
        current.setRoleCode("NORMAL");
        var saved=new com.company.project.domain.bo.CleaningSettingsBo(java.time.LocalTime.of(8,0),1800L,
                java.math.BigDecimal.valueOf(3),120);
        var now=Instant.now();
        var denied=new CleaningCommandStatusBo("p-stop","p-operation","actual-plc","update_cleaning_parameters",
                CleaningCommandStatusBo.State.REJECTED,"PARAMETER_WINDOW_CLOSED","设备仍在运行",now,now.plusSeconds(30),now);
        when(lobby.saveSettings(any(),eq(7L),any())).thenReturn(new com.company.project.domain.bo.StoredSettingsBo(
                7,saved,7L,saved,"APPLIED",null).withReceipt(denied));
        mvc.perform(put("/api/command-center/parameter-settings").contentType("application/json")
                .content("{\"systemCode\":\"SITE-01\",\"requestId\":\"p-stop\",\"expectedVersion\":\"7\",\"startTime\":\"08:30\",\"intervalMinutes\":40,\"speedMPerMinute\":4}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.data.errorCode").value("PARAMETER_WINDOW_CLOSED"))
                .andExpect(jsonPath("$.data.savedVersion").value("7")).andExpect(jsonPath("$.data.savedSettings.startTime").value("08:00"))
                .andExpect(jsonPath("$.data.savedSettings.speedMPerMinute").value(3))
                .andExpect(jsonPath("$.data.receipt.phase").value("NOT_SENT"));
    }

    @Test @WithMockUser(username = "alice", roles = "SUPER")
    void absentMappingIsReportedBeforeAccessingAnyPlc() throws Exception {
        when(lobby.pageSystem(any(), eq("SITE-01"), anyString()))
                .thenThrow(new PageApiException(503, "SYSTEM_MAPPING_NOT_READY", "尚未配置公开身份"));
        mvc.perform(get("/api/command-center/home").param("systemCode", "SITE-01"))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.data.errorCode").value("SYSTEM_MAPPING_NOT_READY"));
        verify(lobby, never()).queryRealtime(any());
    }

    @Test @WithMockUser(username = "alice", roles = "SUPER")
    void unexpectedFailureKeepsPublicErrorContractWithoutDiagnosticDetails() throws Exception {
        when(lobby.queryRealtime(any())).thenThrow(new IllegalStateException("internal-test-diagnostic"));
        mvc.perform(get("/api/command-center/home").param("systemCode", "SITE-01"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.data.errorCode").value("INTERNAL_ERROR"))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("internal-test-diagnostic"))));
    }
}
