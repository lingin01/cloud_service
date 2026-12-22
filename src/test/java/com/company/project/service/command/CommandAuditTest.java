package com.company.project.service.command;

import com.company.project.config.*;
import com.company.project.domain.bo.*;
import com.company.project.domain.bo.plc.*;
import com.company.project.info.buffer.plc.PlcMessageBuffer;
import com.company.project.info.buffer.cleaning.DurableHistoryInbox;
import com.company.project.infrastructure.plc.PlcDeviceService;
import com.company.project.repository.cleaning.*;
import com.company.project.repository.device.*;
import com.company.project.service.statistics.CleaningStatisticsServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalTime;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CommandAuditTest {
    @TempDir Path temp;

    @Test void partialRegisterWriteKeepsAcknowledgementCountAndDoesNotWaitForReadback() {
        var now = Instant.now();
        var expires = now.plusSeconds(30);
        var settings = new CleaningSettingsBo(LocalTime.of(8, 30), 5400L, BigDecimal.valueOf(5), 900, BigDecimal.valueOf(3));
        var writes = PlcParameterMapping.writes(settings);
        var command = new CleaningCommand("cmd", "plc-001", "update_cleaning_parameters",
                Map.of("settings", settings, "expectedVersion", 0L), now, "request", "user", expires);
        var operation = new PlcOperationBo("request", "cmd", "plc-001", command.type(), expires,
                0, 0L, settings, writes, 12L);
        var state = new CommandState();
        state.register(command);
        state.mark("request", CleaningCommandStatusBo.State.QUEUED, "QUEUED", "已入队");
        state.applyDeviceResult(new PlcOperationResultBo(operation, false, true, 5, PlcOperationResultBo.NOT_SUBMITTED, true,
                now, false, new PlcParameterMapping.WriteEvidence(12L, 7L, "session", writes), "5/8 个应答，未触发 PLC 采用"));

        state.expire(expires);
        var result = state.find("request").orElseThrow().status();
        assertFalse(result.awaitingParameterReadback());
        assertEquals(CleaningCommandStatusBo.State.REJECTED, result.state());
        assertTrue(result.transport().parameterDispatchBlocked());
        assertEquals(5, result.transport().confirmedWrites());
        assertTrue(result.message().contains("5/8"));
    }

    @Test void restoringAnUnansweredM20KeepsTheOriginalRequestWithoutEnqueuingWrites() {
        var now = Instant.now();
        var settings = new CleaningSettingsBo(LocalTime.of(8,30), 5400L, BigDecimal.valueOf(5), 900, BigDecimal.valueOf(3));
        var command = new CleaningCommand("cmd", "plc-001", "update_cleaning_parameters", Map.of("settings",settings,
                "expectedVersion",0L), now, "unknown", "user", now.plusSeconds(30));
        var plan = new PlcParameterMapping.WriteEvidence(12L,7L,"old-session",PlcParameterMapping.writes(settings));
        var transport = new CleaningCommandStatusBo.Transport(true,false,8,now,plan,PlcOperationResultBo.COMMIT_UNKNOWN);
        var original = new CleaningCommandStatusBo(command.requestId(),command.commandId(),command.deviceId(),command.type(),
                CleaningCommandStatusBo.State.UNCONFIRMED,PlcOperationResultBo.COMMIT_UNKNOWN,"下发待确认",now,
                command.expiresAt(),now,transport);
        var dao = mock(RuntimeHistoryDao.class);
        when(dao.unconfirmedCommands()).thenReturn(List.of(command));
        when(dao.operation(command.deviceId(),command.requestId(),null)).thenReturn(Optional.of(original));
        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("dao",dao);
        var messages = new PlcMessageBuffer();
        var service = new CleaningCommandServiceImpl(new DeviceManager(new PlcAccessProperties(),mock(CleaningDeviceDao.class)),
                messages,beans.getBeanProvider(RuntimeHistoryDao.class),beans.getBeanProvider(DurableHistoryInbox.class));
        service.restorePending();
        var retry = service.submit(command);
        assertEquals(command.commandId(),retry.commandId());
        assertEquals(PlcOperationResultBo.COMMIT_UNKNOWN,retry.transport().resultCode());
        assertFalse(retry.transport().parameterDispatchConfirmed());
        assertFalse(retry.awaitingParameterReadback());
        assertNull(messages.pollOperation());
        verify(dao, never()).claimParameterSubmission(any(),any());
    }

    @Test void rejectsAnAlreadyRegisteredSaveWhenItsVersionChangesBeforeClaim() {
        var now = Instant.now();
        var command = new CleaningCommand("cmd","plc-001","update_cleaning_parameters",
                Map.of("settings",CleaningSettingsBo.defaults(),"expectedVersion",0L),now,"changed","user",now.plusSeconds(30));
        var initial = new CleaningCommandStatusBo(command.requestId(),command.commandId(),command.deviceId(),command.type(),
                CleaningCommandStatusBo.State.CREATED,"SETTINGS_REQUEST_REGISTERED","已登记",now,command.expiresAt(),now);
        var dao = mock(RuntimeHistoryDao.class);
        when(dao.operation(command.deviceId(),command.requestId(),null)).thenReturn(Optional.of(initial));
        when(dao.claimParameterSubmission(eq(command),any()))
                .thenThrow(new org.springframework.dao.OptimisticLockingFailureException("version changed"));
        when(dao.rejectUnsubmittedParameter(eq(command),any()))
                .thenAnswer(call -> Optional.of(call.getArgument(1,CleaningCommandStatusBo.class)));
        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("dao",dao);
        var messages = new PlcMessageBuffer();
        var service = new CleaningCommandServiceImpl(new DeviceManager(new PlcAccessProperties(),mock(CleaningDeviceDao.class)),
                messages,beans.getBeanProvider(RuntimeHistoryDao.class),beans.getBeanProvider(DurableHistoryInbox.class));
        var rejected = service.submit(command);
        assertEquals(CleaningCommandStatusBo.State.REJECTED,rejected.state());
        assertEquals("CONFIGURATION_VERSION_CONFLICT",rejected.code());
        assertFalse(rejected.transport().sent());
        assertNull(messages.pollOperation());
    }

    @Test void registeredSaveQueuesWithTheLastCommittedVersion() {
        var props = new PlcAccessProperties();
        props.setEnabled(true);
        var device = new PlcAccessProperties.Device();
        device.setId("plc");
        device.setEnabled(true);
        device.setWritesEnabled(true);
        var fields = List.of("startTime", "intervalSeconds", "groupSpeedMetersPerMinute");
        var units = List.of("MINUTES_OF_DAY", "MINUTES", "IDENTITY");
        for (int index = 0; index < fields.size(); index++) {
            var point = new PlcAccessProperties.Point();
            point.setField(fields.get(index));
            point.setEncoding(units.get(index));
            point.setEnabled(true);
            point.setFunctionCode(6);
            point.setAddress(100 + index);
            point.setDataType(PlcAccessProperties.DataType.INT16);
            device.getParameters().add(point);
        }
        props.getDevices().add(device);
        var dao = mock(RuntimeHistoryDao.class);
        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("dao", dao);
        var messages = new PlcMessageBuffer();
        var service = new CleaningCommandServiceImpl(new DeviceManager(props, mock(CleaningDeviceDao.class)), messages,
                beans.getBeanProvider(RuntimeHistoryDao.class), beans.getBeanProvider(DurableHistoryInbox.class));
        var sent = CleaningSettingsBo.defaults();
        Instant now = Instant.now();
        when(dao.claimParameterSubmission(any(),any())).thenReturn(true);
        when(dao.operation("plc", "parameters", null)).thenReturn(Optional.of(new CleaningCommandStatusBo(
                "parameters", "saved-command", "plc", "update_cleaning_parameters", CleaningCommandStatusBo.State.CREATED,
                "SETTINGS_REQUEST_REGISTERED", "", now, now.plusSeconds(30), now)));
        var command = new CleaningCommand("new-command", "plc", "update_cleaning_parameters",
                Map.of("settings", sent, "expectedVersion", 0L), now, "parameters", "user", now.plusSeconds(30));
        var receipt = service.submit(command);
        assertEquals(CleaningCommandStatusBo.State.QUEUED, receipt.state());
        assertEquals("saved-command", receipt.commandId());
        var operation=messages.pollOperation().payload();
        assertEquals(0L,operation.expectedVersion());
        assertEquals(Long.valueOf(0),operation.initialVersion());
        var writes = operation.writes();
        assertEquals(List.of(100, 101, 102), writes.stream().map(PlcOperationBo.Write::address).toList());
        assertEquals(List.of(List.of(510), List.of(180), List.of(5)), writes.stream().map(PlcOperationBo.Write::registers).toList());
    }

    @Test void emergencyReleasesResultCapacityAfterDurableStagingEvenIfDatabaseFails() throws Exception {
        var props=new PlcAccessProperties();props.setEnabled(true);
        var device=new PlcAccessProperties.Device();device.setId("plc");device.setEnabled(true);device.setWritesEnabled(true);
        var point=new PlcAccessProperties.Point();point.setEnabled(true);point.setFunctionCode(5);point.setAddress(15);
        point.setDataType(PlcAccessProperties.DataType.BOOLEAN);point.setValue(BigDecimal.ONE);device.setEmergencyStop(point);
        props.getDevices().add(device);
        var dao=mock(RuntimeHistoryDao.class);var messages=new PlcMessageBuffer();
        try(var inbox=new DurableHistoryInbox(temp.resolve("inbox").toString(),new ObjectMapper().findAndRegisterModules())) {
            var beans=new DefaultListableBeanFactory();beans.registerSingleton("dao",dao);beans.registerSingleton("inbox",inbox);
            var plc=mock(PlcDeviceService.class);
            when(plc.emergencyStopBlockReason("plc")).thenReturn(Optional.empty());
            when(dao.reserveOperation(any(),any())).thenReturn(true);
            beans.registerSingleton("plc",plc);
            var service=new CleaningCommandServiceImpl(new DeviceManager(props,mock(CleaningDeviceDao.class)),messages,
                    beans.getBeanProvider(RuntimeHistoryDao.class),beans.getBeanProvider(DurableHistoryInbox.class),
                    beans.getBeanProvider(PlcDeviceService.class));
            try(var statistics=new CleaningStatisticsServiceImpl(
                    beans.getBeanProvider(RuntimeHistoryDao.class),beans.getBeanProvider(DurableHistoryInbox.class),messages,
                    new PageSystemRegistry(new PageAccessProperties()),temp.resolve("export").toString())) {
                Instant now=Instant.now();
                var command=new CleaningCommand(UUID.randomUUID().toString(),"plc","emergency_stop",Map.of(),now,"stop","user",now.plusSeconds(30));
                assertEquals(CleaningCommandStatusBo.State.QUEUED,service.submit(command).state());
                var operation=messages.pollOperation().payload();
                var result=new PlcOperationResultBo(operation,true,false,1,"OK");messages.offerResult(result);
                var message=messages.peekResult();service.acceptDeviceResult(result);
                assertTrue(messages.completeResult(message.messageId()));assertEquals(1,inbox.pendingCount());
                doThrow(new IllegalStateException("db unavailable")).doNothing().when(dao).save(any());
                Instant afterRetry = now.plusSeconds(6);
                try (var clock=mockStatic(Instant.class,CALLS_REAL_METHODS)) {
                    clock.when(Instant::now).thenReturn(now);
                    statistics.runAuditCycle();
                    assertEquals(1,inbox.pendingCount());
                    clock.when(Instant::now).thenReturn(afterRetry);
                    statistics.runAuditCycle();
                }
                assertEquals(0,inbox.pendingCount());
                verify(dao,times(2)).save(any());
                assertNull(messages.peekResult());
                assertEquals("PLC_EMERGENCY_WRITE_CONFIRMED", service.find("plc","stop").orElseThrow().code());
                verify(dao).reserveOperation(eq(command),any());
                verify(dao).saveOperation(eq(command),argThat(receipt -> "QUEUED".equals(receipt.code())));
            }
        }
    }
}
