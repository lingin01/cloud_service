package com.company.project.infrastructure.plc;

import com.company.project.config.PlcAccessProperties;
import com.company.project.domain.bo.CleaningSettingsBo;
import com.company.project.domain.bo.plc.PlcOperationBo;
import com.company.project.domain.bo.plc.PlcAcquisition;
import com.company.project.domain.bo.plc.PlcReadGroup;
import com.company.project.domain.bo.plc.PlcParameterMapping;
import com.company.project.domain.bo.plc.PlcOperationResultBo;
import com.company.project.domain.message.Message;
import com.company.project.dto.plc.PlcReadSnapshotDto;
import com.company.project.info.buffer.plc.PlcMessageBuffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import java.math.BigDecimal;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 在 TCP 字节交换处模拟柜响应，写帧、读帧、调度及解码均走生产代码。 */
class PlcParameterTransportTest {
    private static PlcAccessProperties.Device cabinet() throws Exception {
        var env = new StandardEnvironment();
        var yaml = new ClassPathResource("sw22-fixtures/plc.yml");
        for (var source : new YamlPropertySourceLoader().load("test-cabinet", yaml))
            env.getPropertySources().addFirst(source);
        var config = Binder.get(env).bind("cleaning.plc", Bindable.of(PlcAccessProperties.class)).get();
        config.validate();
        var device = config.getDevices().get(0);
        device.setHost("127.0.0.1");
        device.setWritesEnabled(true);
        device.setConfigurationVersion(12L);
        return device;
    }

    @Test void onlyExactSingleWordLoggingCanObserveAParameterWriteAddress() throws Exception {
        var device=cabinet();
        var p=new PlcAccessProperties.Point();
        p.setId("event-D90"); p.setSymbol("D90"); p.setAddress(90); p.setField("fieldEvent_D90");
        p.setEnabled(true); p.setFunctionCode(3); p.setDataType(PlcAccessProperties.DataType.INT16);
        p.setReadGroupKey(PlcReadGroup.FAULT_STATUS);
        p.setLogMode(com.company.project.domain.bo.plc.PlcPointEvidence.LogMode.CHANGE);
        device.getPoints().add(p);
        assertDoesNotThrow(()->PlcParameterMapping.validate(device));
        p.setDataType(PlcAccessProperties.DataType.INT32);
        assertThrows(IllegalArgumentException.class,()->PlcParameterMapping.validate(device));
        p.setDataType(PlcAccessProperties.DataType.INT16);
        p.setReadGroupKey(PlcReadGroup.RUN_PARAMETERS);
        assertThrows(IllegalArgumentException.class,()->PlcParameterMapping.validate(device));
        p.setReadGroupKey(PlcReadGroup.FAULT_STATUS);
        p.setAddress(91); p.setSymbol("D91"); p.setField("fieldEvent_D91");
        assertThrows(IllegalArgumentException.class,()->PlcParameterMapping.validate(device));
    }

    private static PlcAccessProperties.Point addInput(PlcAccessProperties.Device device, String symbol) {
        var input=new PlcAccessProperties.Point();
        input.setId("event-"+symbol); input.setSymbol(symbol); input.setField("fieldEvent_"+symbol);
        input.setEnabled(true); input.setAddress(20480+Integer.parseInt(symbol.substring(1),8)); input.setFunctionCode(2);
        input.setDataType(PlcAccessProperties.DataType.BOOLEAN);
        input.setReadGroupKey(PlcReadGroup.FAULT_STATUS);
        device.getPoints().add(input);
        return input;
    }

    private static org.mockito.MockedConstruction<ModbusTcpClient> readCabinet(List<List<Integer>> frames) {
        return mockConstruction(ModbusTcpClient.class,(client,context)->{
            when(client.exchange(any(),any())).thenAnswer(call->{
                byte[] request=call.getArgument(0);
                var parts=fields(request);
                frames.add(parts);
                int fc=parts.get(0), count=parts.get(2);
                int length=fc<=2?(count+7)/8:count*2;
                byte[] payload=new byte[length];
                if (fc==2) payload[0]=1;
                return ByteBuffer.allocate(9+length).put(request,0,4).putShort((short)(3+length))
                        .put(request[6]).put((byte)fc).put((byte)length).put(payload).array();
            });
        });
    }

    @Test void supplementaryInputUsesFc02AndLeavesNormalAlarmBatchIntact() throws Exception {
        var device=cabinet();
        addInput(device,"X7");
        var frames=new ArrayList<List<Integer>>();
        try(var clients=readCabinet(frames)) {
            var scheduler=new PlcReadScheduler(device);
            var extra=scheduler.periodicDue(System.nanoTime(),false,true,false);
            assertNotNull(extra);
            var result=scheduler.step(extra);
            assertTrue(result.eventOnly());
            assertTrue(result.points().get(0).valid());
            assertEquals(1,result.points().get(0).rawValue().intValueExact());
            assertEquals(List.of(2,20487,1),frames.get(frames.size()-1).subList(0,3));
            var main=scheduler.periodicDue(extra.due-1,false,true,false);
            var normal=readBatch(scheduler,main);
            assertFalse(normal.eventOnly());
            assertTrue(frames.stream().skip(1).noneMatch(f->f.get(0)==2));
            assertSame(extra,scheduler.periodicDue(extra.due,false,true,false));
        }
    }

    private static PlcReadSnapshotDto readBatch(PlcReadScheduler scheduler, PlcReadScheduler.Job job) {
        PlcReadSnapshotDto result=null;
        for (int i=0;result==null && i<job.blocks.size();i++) result=scheduler.step(job);
        assertNotNull(result);
        return result;
    }

    @Test void fastSwitchesHaveTheirOwnDeadlineAndDoNotReplaceOtherAlarmReadings() throws Exception {
        var device=cabinet();
        var ordinary=List.of("X4","X5","X6","X7","X10","X11","X12","X13","X14","X15","X16","X17");
        for (var symbol:List.of("X0","X2","X3")) addInput(device,symbol);
        for (var symbol:ordinary) addInput(device,symbol);
        var frames=new ArrayList<List<Integer>>();
        try (var clients=readCabinet(frames)) {
            var scheduler=new PlcReadScheduler(device);
            var buffer=new PlcMessageBuffer();
            var fast=scheduler.periodicDue(System.nanoTime(),false,true,false);
            assertEquals(50,fast.interval);
            assertNull(scheduler.periodicDue(System.nanoTime(),false,false,false));
            assertNull(scheduler.step(fast));
            assertSame(fast,scheduler.periodicDue(System.nanoTime(),true,true,true));
            var switches=scheduler.step(fast);
            assertEquals(List.of(List.of(2,20480,1),List.of(2,20482,2)),frames);
            assertTrue(switches.eventOnly());
            assertEquals(List.of("fieldEvent_X0","fieldEvent_X2","fieldEvent_X3"),
                    switches.points().stream().map(PlcReadSnapshotDto.PointValue::field).toList());
            assertEquals(List.of(1,1,0),switches.points().stream().map(p->p.rawValue().intValueExact()).toList());
            buffer.recordDiagnostic(switches);

            // X7 所在的连续输入段不必等整批 M、D 点，快速输入再次到期也不能把它挤掉。
            var other=scheduler.periodicDue(fast.due,false,true,false);
            assertEquals(100,other.interval);
            var buttons=readBatch(scheduler,other);
            assertEquals(List.of(2,20484,12),frames.get(2));
            assertEquals(ordinary.stream().map(symbol->"fieldEvent_"+symbol).toList(),
                    buttons.points().stream().map(PlcReadSnapshotDto.PointValue::field).toList());
            buffer.recordDiagnostic(buttons);
            // 三次连续输入请求后，主故障组仍能执行。
            var main=scheduler.periodicDue(fast.due,false,true,false);
            assertNotSame(fast,main);
            assertEquals(100,main.interval);
            var alarm=readBatch(scheduler,main);
            assertTrue(alarm.points().stream().anyMatch(p->"fault".equals(p.field())));
            assertTrue(alarm.points().stream().noneMatch(p->PlcReadSnapshotDto.eventField(p.field())));
            buffer.recordDiagnostic(alarm);
            assertNull(scheduler.periodicDue(Math.min(fast.due,Math.min(other.due,main.due))-1,false,true,false));
            assertSame(fast,scheduler.periodicDue(fast.due,false,true,false));

            // 先读运行组，然后检查快速输入不夹带运行数据，也不会替换测量组引用的故障数据。
            readBatch(scheduler,scheduler.periodicDue(System.nanoTime(),true,false,false));
            var next=readBatch(scheduler,fast);
            assertTrue(next.eventOnly());
            buffer.recordDiagnostic(next);
            var current=buffer.diagnostic(device.getId()).orElseThrow().groups().get(PlcReadGroup.FAULT_STATUS);
            assertEquals(alarm.points().size()+buttons.points().size()+next.points().size(),current.points().size());
            assertTrue(current.points().containsAll(buttons.points()));
            assertTrue(current.points().containsAll(next.points()));
            var measurement=readBatch(scheduler,scheduler.periodicDue(Long.MIN_VALUE,true,false,false));
            assertTrue(measurement.points().stream().anyMatch(p->"fault".equals(p.field())));
            assertTrue(measurement.points().stream().noneMatch(p->PlcReadSnapshotDto.eventField(p.field())));
        }
    }

    @Test void busyMainGroupsCannotStarveX7OrSupplementaryLogPoints() throws Exception {
        var device=cabinet();
        for (var symbol:List.of("X0","X2","X3","X7")) addInput(device,symbol);
        var extra=new PlcAccessProperties.Point();
        extra.setId("event-M201"); extra.setField("fieldEvent_M201"); extra.setSymbol("M201");
        extra.setAddress(201); extra.setFunctionCode(1); extra.setEnabled(true);
        extra.setDataType(PlcAccessProperties.DataType.BOOLEAN);
        extra.setReadGroupKey(PlcReadGroup.FAULT_STATUS);
        device.getPoints().add(extra);
        var frames=new ArrayList<List<Integer>>();
        try (var clients=readCabinet(frames)) {
            var scheduler=new PlcReadScheduler(device);
            // 模拟运行、主故障、测量、参数组持续有到期任务。每步都重新选取下一帧。
            for (int i=0;i<8;i++) {
                var job=scheduler.periodicDue(Long.MIN_VALUE,true,true,true);
                assertNotNull(job);
                var batch=scheduler.step(job);
                if (i==2 || i==7) {
                    assertNotNull(batch);
                    assertTrue(batch.eventOnly());
                    assertEquals(List.of(i==2 ? "fieldEvent_X7" : "fieldEvent_M201"),
                            batch.points().stream().map(PlcReadSnapshotDto.PointValue::field).toList());
                    assertEquals(100,job.interval);
                }
            }
            assertEquals(List.of(2,20487,1),frames.get(2));
            assertEquals(List.of(1,201,1),frames.get(7));
            assertTrue(frames.subList(3,7).stream().allMatch(frame->frame.get(0)!=2));
        }
    }

    @Test void inputDeadlinesHonorCapacityBackoffAndMaintenanceWithoutPollingEarly() throws Exception {
        var device=cabinet();
        device.getPoints().clear();
        device.setOperationModeCoversForceBatch(false);
        addInput(device,"X0");
        addInput(device,"X7");
        var frames=new ArrayList<List<Integer>>();
        try (var clients=readCabinet(frames)) {
            var scheduler=new PlcReadScheduler(device);
            assertEquals(Long.MAX_VALUE,scheduler.nextReadNanos(0,false,true));
            var fast=scheduler.periodicDue(0,true,true,true);
            readBatch(scheduler,fast);
            var buttons=scheduler.periodicDue(0,true,true,true);
            readBatch(scheduler,buttons);
            long due=Math.min(fast.due,buttons.due);
            assertEquals(due,scheduler.nextReadNanos(due-1,true,true));
            assertNull(scheduler.periodicDue(due-1,true,true,true));
            assertNull(scheduler.periodicDue(due,true,false,true));
            assertEquals(2,frames.size());
            scheduler.failed("test");
            long retry=scheduler.nextReadNanos(due,true,true);
            assertTrue(retry>due);
            assertNull(scheduler.periodicDue(retry-1,true,true,true));
            assertNotNull(scheduler.periodicDue(retry,true,true,true));
            scheduler.responded();
            scheduler.stopPeriodicCommunication();
            assertEquals(Long.MIN_VALUE,scheduler.nextReadNanos(0,true,true));
            readBatch(scheduler,scheduler.periodicDue(Long.MIN_VALUE,true,true,true));
            assertSame(buttons,scheduler.periodicDue(Long.MIN_VALUE,true,true,true));
        }
    }

    @Test void fastInputsRespectDisabledPointsPolicySelectionAndMaintenance() throws Exception {
        var device=cabinet();
        addInput(device,"X0").setEnabled(false);
        addInput(device,"X2");
        addInput(device,"X3");
        addInput(device,"X5");
        var frames=new ArrayList<List<Integer>>();
        try (var clients=readCabinet(frames)) {
            var scheduler=new PlcReadScheduler(device);
            var fast=scheduler.periodicDue(System.nanoTime(),false,true,false);
            readBatch(scheduler,fast);
            assertEquals(List.of(List.of(2,20482,2)),frames);
            scheduler.stopPeriodicCommunication();
            assertSame(fast,scheduler.periodicDue(Long.MIN_VALUE,false,true,false));
            var policy=scheduler.policy;
            var groups=policy.groups().stream().map(g->g.groupKey()!=PlcReadGroup.FAULT_STATUS ? g :
                    new com.company.project.domain.bo.plc.PlcCollectionPolicy.GroupConfig(
                            g.groupKey(),g.category(),true,250,List.of("event-X5"))).toList();
            scheduler.apply(new com.company.project.domain.bo.plc.PlcCollectionPolicy(policy.runtimeIntervalMs(),
                    policy.alarmIntervalMs(),policy.controlIdleIntervalMs(),policy.controlVerifyIntervalMs(),
                    policy.requestTimeoutMs(),groups),2L);
            assertEquals(0,scheduler.fastInputBlocks());
            var remaining=scheduler.periodicDue(System.nanoTime(),false,true,false);
            assertEquals(250,remaining.interval);
            assertEquals("fieldEvent_X5",readBatch(scheduler,remaining).points().get(0).field());
        }
    }

    @Test void readsFourDiagnosticMirrorsOnlyWhenEnabledAndMoving() throws Exception {
        var device=cabinet();
        device.setMaxReadRegisters(120);
        var frames=new ArrayList<List<Integer>>();
        var moving = new java.util.concurrent.atomic.AtomicBoolean();
        try(var mockClients=mockConstruction(ModbusTcpClient.class,(client,context)->{
            when(client.exchange(any(),any())).thenAnswer(call->{
                byte[] request=call.getArgument(0);
                var parts=fields(request);
                frames.add(parts);
                int function=parts.get(0), count=parts.get(2);
                int length=function==1?(count+7)/8:count*2;
                byte[] payload = new byte[length];
                if (function == 1 && parts.get(1) == 402 && moving.get()) payload[0]=1;
                return ByteBuffer.allocate(9+length).put(request,0,4).putShort((short)(3+length))
                        .put(request[6]).put((byte)function).put((byte)length).put(payload).array();
            });
        })) {
            var scheduler=new PlcReadScheduler(device);
            var directionPoints=device.getPoints().stream()
                    .filter(p -> List.of("winchUp-1","winchDown-1").contains(p.getId())).toList();
            var state = new PlcReadScheduler.Job(PlcAcquisition.Group.RUNTIME, java.util.Set.of(PlcReadGroup.RUN_STATE),
                    ModbusTcpDevice.buildReadBlocks(directionPoints,120), 1000, null);
            assertNull(scheduler.diagnosticDue(System.nanoTime(),null,true));
            assertNotNull(scheduler.step(state));
            assertNull(scheduler.diagnosticDue(System.nanoTime(),null,true));
            moving.set(true);
            assertNotNull(scheduler.step(state));
            frames.clear();
            assertNull(scheduler.diagnosticDue(System.nanoTime(),null,false));
            var job=scheduler.diagnosticDue(System.nanoTime(),null,true);
            assertNotNull(job);
            assertTrue(scheduler.diagnosticJob(job));
            var sample=readBatch(scheduler,job);
            assertEquals(List.of(List.of(1,4,1),List.of(1,100,1),List.of(1,300,4),
                    List.of(1,610,56),List.of(3,120,80),List.of(3,500,4)),frames);
            assertEquals(146,sample.points().size());
            assertTrue(sample.points().stream().allMatch(p->p.valid() && p.rawValue().signum()==0));
            // 已有日志点时仅需原来的三帧驱动器诊断，复用值仍须按 M 地址进入 CSV。
            var signals=com.company.project.domain.bo.plc.RoundDiagnosticPoints.readPoints().stream()
                    .filter(p->p.getFunctionCode()==1 && p.getAddress()<610).toList();
            signals.forEach(p->{
                p.setReadGroupKey(PlcReadGroup.FAULT_STATUS);
                p.setField("fieldEvent_"+p.getSymbol());
                p.setId("event-"+p.getSymbol());
            });
            var logs=new PlcReadScheduler.Job(PlcAcquisition.Group.ALARM,java.util.Set.of(PlcReadGroup.FAULT_STATUS),
                    ModbusTcpDevice.buildReadBlocks(signals,120),100,null);
            readBatch(scheduler,logs);
            frames.clear();
            var reused=readBatch(scheduler,job);
            assertEquals(List.of(List.of(1,610,56),List.of(3,120,80),List.of(3,500,4)),frames);
            assertEquals(146,reused.points().size());
            assertTrue(reused.points().stream().anyMatch(p->"M302".equals(p.pointId()) && p.valid()));
            assertNull(scheduler.diagnosticDue(System.nanoTime(),null,false));
            moving.set(false);
            assertNotNull(scheduler.step(state));
            assertNull(scheduler.diagnosticDue(System.nanoTime(),null,true));
        }
    }

    private static PlcOperationBo operation(long mapping) {
        var settings = new CleaningSettingsBo(LocalTime.of(8, 30), 5400L, BigDecimal.valueOf(5), 900,
                BigDecimal.valueOf(3));
        return new PlcOperationBo("request-20", "command-20", "mock-cabinet", "update_cleaning_parameters",
                Instant.now().plusSeconds(30), 0, 0L, settings, PlcParameterMapping.writes(settings), mapping);
    }

    enum Scenario { WAITING, TOP_STAY, MOVING_AFTER_WRITES, WINDOW_AFTER_WRITES, EMERGENCY_AFTER_WRITES, D_TIMEOUT,
        M20_TIMEOUT, M20_REJECTED, WRONG_MAPPING }

    @ParameterizedTest
    @EnumSource(Scenario.class)
    void dispatchesOnlyAfterEightEchoesAndASecondFreshSafetyRead(Scenario scenario) throws Exception {
        var device = cabinet();
        var clock = new AtomicReference<>(Instant.parse("2026-12-02T06:14:59Z"));
        var frames = new ArrayList<List<Integer>>();
        var messages = new PlcMessageBuffer();
        var properties = new PlcAccessProperties();
        properties.setEnabled(true);
        properties.setDevices(List.of(device));
        try (var time = mockStatic(Instant.class, CALLS_REAL_METHODS);
             var clients = mockConstruction(ModbusTcpClient.class, (client, context) -> {
                 when(client.connected()).thenReturn(true);
                 when(client.exchange(any(), any())).thenAnswer(call -> {
                     byte[] frame = call.getArgument(0);
                     frames.add(fields(frame));
                     boolean secondSweep = frames.stream().filter(f -> f.get(0) == 6).count() == 8;
                     return readReply(frame, scenario, secondSweep);
                 });
                 when(client.exchange(any(), any(), anyBoolean(), any())).thenAnswer(call -> {
                     byte[] frame = call.getArgument(0);
                     var parts = fields(frame);
                     frames.add(parts);
                     call.getArgument(3, Runnable.class).run();
                     if (scenario == Scenario.WINDOW_AFTER_WRITES && parts.get(0) == 6 && parts.get(1) == 114)
                         clock.updateAndGet(value -> value.plusSeconds(1));
                     if (scenario == Scenario.EMERGENCY_AFTER_WRITES && parts.get(0) == 6 && parts.get(1) == 114) {
                         var stop = new PlcOperationBo("stop", "stop-command", "mock-cabinet", "emergency_stop",
                                 clock.get().plusSeconds(30), 0, null, null, List.of(new PlcOperationBo.Write(5,15,List.of(),true)),12L);
                         assertTrue(messages.offer(Message.create("stop", "mock-cabinet",
                                 Message.Type.PLC_OPERATION,100,stop.expiresAt(),stop),2));
                     }
                     if (scenario == Scenario.D_TIMEOUT && parts.get(0) == 6 && parts.get(1) == 90
                             || scenario == Scenario.M20_TIMEOUT && parts.get(0) == 5)
                         throw new SocketTimeoutException("写应答丢失");
                     if (scenario == Scenario.M20_REJECTED && parts.get(0) == 5)
                         return ByteBuffer.allocate(9).put(frame, 0, 4).putShort((short)3)
                                 .put(frame[6]).put((byte)0x85).put((byte)2).array();
                     return frame.clone();
                 });
             })) {
            time.when(Instant::now).thenAnswer(call -> clock.get());
            var service = new PlcDeviceService(properties, messages);
            service.initialize();
            service.publishPolicy(device.getId(), device.collectionPolicy(), 7L);
            service.setAutomaticRunGuard(id -> scenario == Scenario.TOP_STAY);
            var op = operation(scenario == Scenario.WRONG_MAPPING ? 11L : 12L);
            assertTrue(messages.offer(Message.create(op.requestId(), op.deviceId(),
                    Message.Type.PLC_OPERATION, 10, op.expiresAt(), op), 1));
            for (int round = 0; round < 100 && messages.pendingResults().stream()
                    .noneMatch(message -> op.requestId().equals(message.payload().operation().requestId())); round++)
                service.runCycle();
            var result = messages.pendingResults().stream().map(message -> message.payload())
                    .filter(receipt -> op.requestId().equals(receipt.operation().requestId())).findFirst().orElseThrow();
            for (int round = 0; round < 6; round++) service.runCycle();
            var writes = frames.stream().filter(frame -> frame.get(0) == 5 || frame.get(0) == 6).toList();
            var registerFrames = List.of(List.of(6,100,8),List.of(6,101,30),List.of(6,102,1),
                    List.of(6,103,30),List.of(6,104,5),List.of(6,90,3),List.of(6,113,0),List.of(6,114,15));
            var trigger = List.of(5,20,0xff00);
            assertEquals(op.requestId(), result.operation().requestId());
            if (scenario == Scenario.WRONG_MAPPING) {
                assertTrue(writes.isEmpty());
                assertFalse(result.requestSent());
                return;
            }
            if (scenario == Scenario.D_TIMEOUT) {
                assertEquals(registerFrames.subList(0,6), writes);
                assertEquals(5,result.confirmedWrites());
                assertEquals(PlcOperationResultBo.NOT_SUBMITTED, result.code());
                assertFalse(result.readbackScheduled());
                return;
            }
            assertEquals(registerFrames,writes.subList(0,8));
            assertEquals(8,result.confirmedWrites());
            assertEquals(12L,result.parameterWrites().mappingVersion());
            assertEquals(7L,result.parameterWrites().policyVersion());
            if (scenario == Scenario.EMERGENCY_AFTER_WRITES) {
                assertFalse(writes.contains(trigger));
                assertEquals(PlcOperationResultBo.NOT_SUBMITTED,result.code());
                assertTrue(result.detail().contains("急停"));
                return;
            }
            if (scenario == Scenario.WINDOW_AFTER_WRITES || scenario == Scenario.MOVING_AFTER_WRITES) {
                assertEquals(8,writes.size());
                assertEquals(PlcOperationResultBo.NOT_SUBMITTED,result.code());
                assertTrue(result.detail().contains(scenario == Scenario.WINDOW_AFTER_WRITES ? "5 分钟" : "待机"));
                assertFalse(result.readbackScheduled());
                return;
            }
            assertEquals(List.of(trigger),writes.subList(8,writes.size()));
            var second = frames.subList(frames.indexOf(registerFrames.get(7))+1,frames.indexOf(trigger));
            assertTrue(second.contains(List.of(3,20,2)), "M20 之前应重新读回 D20/D21");
            assertTrue(second.contains(List.of(3,200,2)), "M20 之前应重新读回 D200/D201");
            if (scenario == Scenario.M20_TIMEOUT || scenario == Scenario.M20_REJECTED) {
                assertEquals(scenario == Scenario.M20_TIMEOUT ? PlcOperationResultBo.COMMIT_UNKNOWN
                        : PlcOperationResultBo.NOT_SUBMITTED, result.code());
                assertEquals(scenario == Scenario.M20_TIMEOUT,result.uncertain());
                assertFalse(result.readbackScheduled());
                return;
            }
            assertEquals(PlcOperationResultBo.COMMIT_CONFIRMED,result.code());
            assertTrue(result.success());
            assertTrue(result.readbackScheduled());
            var readback = messages.peekCritical(PlcAcquisition.Group.CONTROL);
            while (readback != null && !op.requestId().equals(readback.payload().acquisition().requestId())) {
                messages.completeCritical(PlcAcquisition.Group.CONTROL,readback.messageId());
                readback = messages.peekCritical(PlcAcquisition.Group.CONTROL);
            }
            assertNotNull(readback);
            assertEquals(op.requestId(),readback.payload().acquisition().requestId());
            assertEquals(8,readback.payload().points().size());
            assertTrue(readback.payload().points().stream().anyMatch(p -> p.field().equals("settingsDownSpeed")
                    && p.valid() && p.value().intValueExact() == 3));
        }
    }

    private static byte[] readReply(byte[] frame, Scenario scenario, boolean secondSweep) {
        var parts = fields(frame);
        int function = parts.get(0), first = parts.get(1), count = parts.get(2);
        int bytes = function == 1 ? (count + 7) / 8 : count * 2;
        var payload = ByteBuffer.allocate(bytes);
        if (function == 1 && scenario == Scenario.TOP_STAY && first <= 106 && first + count > 106)
            payload.put((106 - first) / 8, (byte)(1 << ((106 - first) % 8)));
        if (function == 3) for (int address = first; address < first + count; address++) {
            int value = switch (address) {
                case 20 -> 14;
                case 21 -> 20;
                case 200 -> scenario == Scenario.TOP_STAY ? 2 : secondSweep && scenario == Scenario.MOVING_AFTER_WRITES ? 1 : 0;
                case 201 -> 2;
                case 91 -> 3;
                case 105 -> 8;
                case 106,109 -> 30;
                case 108 -> 1;
                case 110 -> 5;
                case 112 -> 15;
                default -> 0;
            };
            payload.putShort((short)value);
        }
        return ByteBuffer.allocate(9+bytes).put(frame,0,4).putShort((short)(3+bytes)).put(frame[6])
                .put((byte)function).put((byte)bytes).put(payload.array()).array();
    }

    private static List<Integer> fields(byte[] frame) {
        assertEquals(12, frame.length);
        var buffer = ByteBuffer.wrap(frame);
        return List.of(Byte.toUnsignedInt(frame[7]), Short.toUnsignedInt(buffer.getShort(8)),
                Short.toUnsignedInt(buffer.getShort(10)));
    }
}
