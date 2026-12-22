package com.company.project.cleaning;

import com.company.project.config.PlcAccessProperties;
import com.company.project.config.PlcAccessProperties.*;
import com.company.project.domain.bo.*;
import com.company.project.domain.bo.plc.*;
import com.company.project.info.buffer.plc.PlcMessageBuffer;
import com.company.project.service.command.CleaningCommandServiceImpl;
import com.company.project.service.cleaning.CleaningServiceImpl;

import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class PlcMessageFlowTest {
    static PlcAccessProperties configured() {
        var props=new PlcAccessProperties();props.setEnabled(true);
        var device=new Device();device.setId("plc-test");
        device.setHost("127.0.0.1");device.setEnabled(true);device.setWritesEnabled(true);
        device.setConfigurationVersion(0L);
        var stop=new Point();stop.setEnabled(true);stop.setAddress(7);stop.setFunctionCode(5);
        stop.setDataType(DataType.BOOLEAN);stop.setValue(BigDecimal.ONE);device.setEmergencyStop(stop);
        List<Point> parameters=new ArrayList<>();
        int address=100;
        for(String field:List.of("startTime","intervalSeconds","groupSpeedMetersPerMinute")){
            var p=new Point();p.setEnabled(true);p.setAddress(address++);p.setFunctionCode(6);
            p.setDataType(DataType.UINT16);p.setField(field);
            p.setEncoding(field.equals("startTime")?"HHMM":field.equals("intervalSeconds")?"SECONDS":"IDENTITY");
            parameters.add(p);
        }
        device.setParameters(parameters);props.setDevices(List.of(device));props.validate();
        return props;
    }
    static CleaningCommand command(String request,String type){
        Instant now=Instant.now();
        Map<String,Object> parameters=type.equals("emergency_stop")?Map.of("reason","test"):
            Map.of("settings",new CleaningSettingsBo(LocalTime.of(8,30),3600L,new BigDecimal("6")),"expectedVersion",0L);
        return new CleaningCommand(UUID.randomUUID().toString(),"plc-test",type,parameters,now,request,"tester",now.plusSeconds(30));
    }
    @Test void emergencyPriorityAndResultCapacityReservation(){
        var props=configured();var buffer=new PlcMessageBuffer();
        var settings=TestServices.prepare(props,command("cfg","update_cleaning_parameters"));
        var emergency=TestServices.prepare(props,command("stop","emergency_stop"));
        assertTrue(buffer.offer(settings,2));assertTrue(buffer.offer(emergency,2));
        assertEquals("stop",buffer.pollOperation().payload().requestId());
        assertFalse(buffer.offer(TestServices.prepare(props,command("stop2","emergency_stop")),2));
        var result=new PlcOperationResultBo(emergency.payload(),true,false,1,"OK");
        buffer.offerResult(result);buffer.offerResult(result);
        var next=buffer.peekResult();buffer.completeResult(next.messageId());
        assertNull(buffer.peekResult());
        assertTrue(buffer.offer(TestServices.prepare(props,command("stop2","emergency_stop")),2));
        assertEquals("stop2",buffer.pollOperation().payload().requestId());
        assertEquals("cfg",buffer.pollOperation().payload().requestId());
    }
    @Test void concurrentSettingsAreSerializedAndEmergencyStillAllowed() throws Exception{
        var buffer=new PlcMessageBuffer();
        var service=TestServices.commandsWithReadyTransport(configured(),buffer);
        ExecutorService pool=Executors.newFixedThreadPool(4);
        try{
            List<Future<CleaningCommandStatusBo>> results=new ArrayList<>();
            for(int i=0;i<16;i++){final int n=i;results.add(pool.submit(()->service.submit(command("cfg"+n,"update_cleaning_parameters"))));}
            int queued=0;
            for(var result:results)if(result.get(3,TimeUnit.SECONDS).state()==CleaningCommandStatusBo.State.QUEUED)queued++;
            assertEquals(1,queued);
            assertEquals(CleaningCommandStatusBo.State.QUEUED,service.submit(command("stop","emergency_stop")).state());
            var emergency=buffer.pollOperation().payload();service.acceptDeviceResult(new PlcOperationResultBo(emergency,true,false,1,"OK"));
            assertEquals(CleaningCommandStatusBo.State.UNCONFIRMED,service.find("plc-test","stop").orElseThrow().state());
            var settings=buffer.pollOperation().payload();service.acceptDeviceResult(new PlcOperationResultBo(settings,true,false,3,"OK"));
            assertEquals(CleaningCommandStatusBo.State.UNCONFIRMED,service.find("plc-test",settings.requestId()).orElseThrow().state());
            assertEquals("SETTINGS_IN_PROGRESS",service.submit(command("cfg-next","update_cleaning_parameters")).code());
        }finally{pool.shutdownNow();}
    }
    @Test void parametersEncodeAllThreeValuesAndRejectUnknownAddress(){
        var props=configured();var message=TestServices.prepare(props,command("cfg","update_cleaning_parameters"));
        assertEquals(List.of(830),message.payload().writes().get(0).registers());
        assertEquals(List.of(3600),message.payload().writes().get(1).registers());
        assertEquals(List.of(6),message.payload().writes().get(2).registers());
        props.getDevices().get(0).getEmergencyStop().setAddress(null);
        assertThrows(IllegalArgumentException.class,props::validate);
    }
    @Test void partialWriteRemainsUnconfirmedButExplicitRejectionAllowsNextRequest(){
        var buffer=new PlcMessageBuffer();
        var service=TestServices.commands(configured(),buffer);
        service.submit(command("partial","update_cleaning_parameters"));
        var partial=buffer.pollOperation().payload();
        service.acceptDeviceResult(new PlcOperationResultBo(partial,false,true,1,"PLC_WRITE_UNCONFIRMED"));
        assertEquals(CleaningCommandStatusBo.State.UNCONFIRMED,service.find("plc-test","partial").orElseThrow().state());
        assertEquals("SETTINGS_IN_PROGRESS",service.submit(command("after-partial","update_cleaning_parameters")).code());
        var secondBuffer=new PlcMessageBuffer();
        var second=TestServices.commands(configured(),secondBuffer);
        second.submit(command("rejected","update_cleaning_parameters"));
        var rejected=secondBuffer.pollOperation().payload();
        second.acceptDeviceResult(new PlcOperationResultBo(rejected,false,false,0,"PLC_WRITE_REJECTED_2"));
        assertEquals(CleaningCommandStatusBo.State.FAILED,second.find("plc-test","rejected").orElseThrow().state());
        assertEquals(CleaningCommandStatusBo.State.QUEUED,second.submit(command("after-rejected","update_cleaning_parameters")).state());
    }
    @Test void disabledConfigurationCreatesNoWorkers(){
        var workers=org.mockito.Mockito.mock(com.company.project.info.thread.core.BackgroundWorkerRegistrar.class);
        var tasks=new com.company.project.presentation.plc.PlcDataIngress(new PlcAccessProperties(),workers,
                org.mockito.Mockito.mock(com.company.project.infrastructure.plc.PlcDeviceService.class),
                new PlcMessageBuffer(),org.mockito.Mockito.mock(com.company.project.presentation.plc.PlcDevicePresentation.class));
        tasks.start();
        org.mockito.Mockito.verifyNoInteractions(workers);
    }
    @Test void orderlyShutdownDispatchesAllAlreadyReadSnapshotsInOrder() {
        var props=configured();var buffer=new PlcMessageBuffer();
        var workers=org.mockito.Mockito.mock(com.company.project.info.thread.core.BackgroundWorkerRegistrar.class);
        org.mockito.Mockito.when(workers.registerDedicatedPeriodic(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.any())).thenReturn(true);
        org.mockito.Mockito.when(workers.registerDedicatedAdaptive(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.any())).thenReturn(true);
        var device=org.mockito.Mockito.mock(com.company.project.infrastructure.plc.PlcDeviceService.class);
        var presentation=org.mockito.Mockito.mock(com.company.project.presentation.plc.PlcDevicePresentation.class);
        var ingress=new com.company.project.presentation.plc.PlcDataIngress(props,workers,device,buffer,presentation);
        ingress.start();
        for(int sequence=1;sequence<=257;sequence++)buffer.offerSnapshot(new com.company.project.dto.plc.PlcReadSnapshotDto(
                "plc-test",true,sequence,Instant.now(),List.of()));
        ingress.stop();
        var frames=org.mockito.ArgumentCaptor.forClass(com.company.project.dto.plc.PlcReadSnapshotDto.class);
        org.mockito.Mockito.verify(presentation,org.mockito.Mockito.times(257)).onSnapshot(frames.capture());
        for(int i=0;i<257;i++)assertEquals(i+1,frames.getAllValues().get(i).sequence());
        assertNull(buffer.peekOrderedSnapshot());
        org.mockito.Mockito.verify(device).shutdown();
    }
    @Test void dispatchesRealtimeAndOrderedSamplesWhileOldAuditsRemain() {
        var workers=org.mockito.Mockito.mock(com.company.project.info.thread.core.BackgroundWorkerRegistrar.class);
        org.mockito.Mockito.when(workers.registerDedicatedPeriodic(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.any())).thenReturn(true);
        org.mockito.Mockito.when(workers.registerDedicatedAdaptive(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.any())).thenReturn(true);
        var device=org.mockito.Mockito.mock(com.company.project.infrastructure.plc.PlcDeviceService.class);
        var presentation=org.mockito.Mockito.mock(com.company.project.presentation.plc.PlcDevicePresentation.class);
        var statistics=org.mockito.Mockito.mock(com.company.project.service.CleaningStatisticsService.class);
        var buffer=new PlcMessageBuffer();
        var ingress=new com.company.project.presentation.plc.PlcDataIngress(configured(),workers,device,buffer,presentation);
        org.springframework.test.util.ReflectionTestUtils.setField(ingress,"statistics",statistics);
        org.mockito.Mockito.when(statistics.runtimeRecovering()).thenReturn(true);
        var first=new com.company.project.dto.plc.PlcReadSnapshotDto("plc-test",true,1,Instant.now(),List.of());
        var latest=new com.company.project.dto.plc.PlcReadSnapshotDto("plc-test",true,2,Instant.now(),List.of());
        ingress.start();
        try {
            buffer.offerSnapshot(first);
            buffer.offerSnapshot(latest);
            var poll = org.mockito.ArgumentCaptor.forClass(Runnable.class);
            var delay = org.mockito.ArgumentCaptor.forClass(java.util.function.LongSupplier.class);
            org.mockito.Mockito.verify(workers).registerDedicatedAdaptive(org.mockito.ArgumentMatchers.eq("plc-device-io"),
                    poll.capture(), delay.capture());
            org.mockito.Mockito.when(device.nextIoDelayMs()).thenReturn(7L);
            poll.getValue().run();
            assertEquals(7L, delay.getValue().getAsLong());
            ingress.dispatchCycle();
            org.mockito.Mockito.verify(presentation).onRealtimeSnapshot(latest);
            var order=org.mockito.Mockito.inOrder(presentation);
            order.verify(presentation).onSnapshot(first);
            order.verify(presentation).onSnapshot(latest);
            assertNull(buffer.peekOrderedSnapshot());
        } finally {
            ingress.stop();
        }
    }
    @Test void blockedIoDoesNotOccupyDispatchAndShutdownDoesNotHoldCenterLock() throws Exception {
        var center=new com.company.project.info.thread.core.ThreadCenter();
        var ioStarted=new CountDownLatch(1);var dispatched=new CountDownLatch(1);var release=new CountDownLatch(1);
        try {
            assertTrue(center.registerDedicatedPeriodic("test-io",()->{
                ioStarted.countDown();try{release.await();}catch(InterruptedException e){Thread.currentThread().interrupt();}
            },Duration.ofMillis(50)));
            assertTrue(ioStarted.await(2,TimeUnit.SECONDS));
            assertTrue(center.registerDedicatedPeriodic("test-dispatch",dispatched::countDown,Duration.ofMillis(50)));
            assertTrue(dispatched.await(2,TimeUnit.SECONDS));
            center.unregister("test-io");assertFalse(center.isRegistered("test-io"));
        }finally{release.countDown();center.shutdown();}
    }
    static PlcDeviceSnapshotBo.Point point(String field,int index,String winch,String rope,String sensor,String value){
        return new PlcDeviceSnapshotBo.Point(field+index,field,index,rope,sensor,winch,"kg",BigDecimal.ONE,new BigDecimal(value),true);
    }
    @Test void actualBusinessIdsMissingMetricsAndManualMode(){
        var points=List.of(point("manualMode",1,"","","","1"),point("running",1,"","","","0"),
            point("ropeTension",1,"W1","R1","S1","400"),point("ropeTension",2,"W1","R2","S2","600"),
            point("ropeTension",3,"W2","R3","S3","700"),point("winchSpeed",1,"W1","","","6"),
            point("winchTorque",1,"W1","","","123"),point("groupSpeed",1,"","","","5"));
        var cleaning=TestServices.cleaning(TestServices.commands(new PlcAccessProperties(),new PlcMessageBuffer()));
        cleaning.acceptDeviceSnapshot(new PlcDeviceSnapshotBo("plc-test",true,1,Instant.now(),points));
        var sample=cleaning.latest("plc-test").orElseThrow();
        assertEquals(SystemRealtimeStatusBo.Status.MAINTENANCE,sample.status().systemStatus());
        assertEquals(0,new BigDecimal("500").compareTo(sample.winches().get(0).tensionAverage()));
        assertNull(sample.winches().get(1).tensionAverage());
        assertEquals("R1",sample.ropes().get(0).ropeId());
        assertNull(sample.ringHeightMeters());assertFalse(sample.heightValid());
        assertNull(sample.winches().get(1).speed());
        assertEquals(new BigDecimal("123"),sample.winches().get(0).torqueKg());
        assertEquals(new BigDecimal("5"),sample.groupSpeedMetersPerMinute());
        assertEquals(3,sample.validTensionCount());
    }

    @Test void lobbyRejectsEmergencyBeforeTheFirstValidStateRead() {
        var props=configured();
        var buffer=new PlcMessageBuffer();
        var device=new com.company.project.infrastructure.plc.PlcDeviceService(props,buffer);
        device.initialize();
        var beans=new org.springframework.beans.factory.support.DefaultListableBeanFactory();
        beans.registerSingleton("plc",device);
        var commands=new CleaningCommandServiceImpl(TestServices.devices(props),buffer,
                beans.getBeanProvider(com.company.project.repository.cleaning.RuntimeHistoryDao.class),
                beans.getBeanProvider(com.company.project.info.buffer.cleaning.DurableHistoryInbox.class),
                beans.getBeanProvider(com.company.project.infrastructure.plc.PlcDeviceService.class));
        var registry=new com.company.project.repository.device.PageSystemRegistry(new com.company.project.config.PageAccessProperties());
        registry.refresh(List.of(new com.company.project.domain.bo.page.PageSystemBo("SYS","模拟系统","plc-test",List.of(),Set.of("tester"))));
        var cleaning=new CleaningServiceImpl(TestServices.devices(props),commands,TestServices.statistics(),registry);
        var lobby=TestServices.lobby(cleaning);
        try {
            var context=new com.company.project.domain.param.cleaning.CleaningOperationContext("local-stop","plc-test","tester",
                    Set.of(com.company.project.security.RolePermissionService.REQUEST_EMERGENCY_STOP));
            var request=new com.company.project.domain.param.cleaning.EmergencyStopParam(context,"模拟");
            var receipt=lobby.emergencyStop(request);
            assertEquals(CleaningCommandStatusBo.State.REJECTED,receipt.state());
            assertEquals(receipt,lobby.emergencyStop(request));
            assertEquals(receipt,commands.find("plc-test","local-stop").orElseThrow());
            assertNull(buffer.pollOperation());
        } finally {device.shutdown();}
    }

    @Test void emergencyWithoutAnEchoReportsDispatchAndAllowsAnotherRequest() throws Exception {
        try (var server = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            var props = configured();
            var definition = props.getDevices().get(0);
            definition.setHost(server.getInetAddress().getHostAddress());
            definition.setPort(server.getLocalPort());
            var buffer = new PlcMessageBuffer();
            var service = TestServices.commandsWithReadyTransport(props, buffer);
            var executor = Executors.newSingleThreadExecutor();
            try (var device = new com.company.project.infrastructure.plc.ModbusTcpDevice(definition)) {
                var received = executor.submit(() -> {
                    try (var socket = server.accept()) {
                        socket.setSoTimeout(3000);
                        return socket.getInputStream().readNBytes(12);
                    }
                });
                assertEquals(CleaningCommandStatusBo.State.QUEUED, service.submit(command("no-echo", "emergency_stop")).state());
                var result = device.write(buffer.pollOperation().payload(), () -> false);
                assertEquals(12, received.get(3, TimeUnit.SECONDS).length);
                assertTrue(result.requestSent());
                assertFalse(result.success());
                assertEquals("PLC_EMERGENCY_SENT_NO_REPLY", service.acceptDeviceResult(result).code());
                assertEquals(CleaningCommandStatusBo.State.QUEUED, service.submit(command("retry-stop", "emergency_stop")).state());
            } finally {
                executor.shutdownNow();
            }
        }
    }
}
