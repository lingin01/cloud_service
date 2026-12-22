package com.company.project.service.cleaning;

import com.company.project.domain.bo.*;
import com.company.project.domain.bo.page.PageSystemBo;
import com.company.project.presentation.web.PageSnapshotConverter;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** 验证采集转换、连续断线、重启恢复和首页响应中的最后一次测量数据。 */
class DisconnectedHomeSnapshotTest {
    private PageSystemBo system() {
        var winches=new ArrayList<PageSystemBo.Winch>();
        for(int i=1;i<=4;i++) {
            int a=2*i-1,b=2*i;
            winches.add(new PageSystemBo.Winch("WINCH-"+i,"动力设备"+i,"W"+i,i,List.of(
                    new PageSystemBo.Sensor("SENSOR-"+a,"钢绳"+i+"-1","S"+a,"S"+a,1),
                    new PageSystemBo.Sensor("SENSOR-"+b,"钢绳"+i+"-2","S"+b,"S"+b,2))));
        }
        return new PageSystemBo("SYS","系统","plc",winches,Set.of());
    }
    @Test void recoveryBeforeDeadlineClearsThePreviousDisconnectTime() {
        var converter=new CleaningDeviceConverter();
        var store=new CleaningSystemState();
        var pages=new PageSnapshotConverter();
        for(int seq=1;seq<=5;seq++) {
            boolean online=seq==1 || seq==4;
            var raw=RunHistoryTrackerTest.raw(seq,online,0,0,0,online?"12.5":"0",2,0);
            assertTrue(store.update(converter.toRealtime(raw,store.latest("plc").orElse(null)),raw));
            var current=pages.home(system(),store.realtime("plc",raw.sampledAt()));
            if(online) {
                assertTrue(current.online());
            } else {
                assertEquals("CONNECTING",current.systemStatus());
                // 离线快照保留上次有效测量时刻，确认窗口以原始断线帧时刻为准。
                if(seq==5) {
                    assertEquals("CONNECTING",pages.home(system(),store.realtime("plc",raw.sampledAt().plusMillis(2999))).systemStatus());
                    assertEquals("OFFLINE",pages.home(system(),store.realtime("plc",raw.sampledAt().plusSeconds(3))).systemStatus());
                }
            }
        }
    }

    @Test void repeatedDisconnectionPreservesLastMeasurementAndConfirmsOfflineAtThreeSeconds() {
        var converter=new CleaningDeviceConverter();
        var pages=new PageSnapshotConverter();
        var store=new CleaningSystemState();
        var raw=RunHistoryTrackerTest.raw(2,true,1,0,0,"12.5",1,0);
        var sample=converter.toRealtime(raw,null);
        sample=sample.withForceReadings(sample.ropes().stream().map(r->r.withDisplayTension(r.tension())).toList(),sample.winches())
                .withForcePolicy(OperationMode.AUTO,OperationMode.AUTO,raw.sampledAt(),null);
        store.update(sample,raw);
        var before=pages.home(system(),store.realtime("plc",raw.sampledAt()));
        assertTrue(before.totalTension().signum()>0);
        for (int seq=3;seq<=7;seq++) {
            var offlineRaw=RunHistoryTrackerTest.raw(seq,false,0,0,0,"0",2,0);
            var previous=store.latest("plc").orElseThrow();
            var offline=converter.toRealtime(offlineRaw,previous)
                    .withForcePolicy(null,OperationMode.AUTO,raw.sampledAt(),null);
            store.update(offline,offlineRaw);
            // 连续离线帧不能推迟首次断线的确认时刻，覆盖 2999 和 3000 毫秒边界。
            boolean pending=seq<6;
            var now=pending?offlineRaw.sampledAt().plusMillis(999):offlineRaw.sampledAt();
            var current=pages.home(system(),store.realtime("plc",now));
            String expected=pending?"CONNECTING":"OFFLINE";
            assertEquals(expected,current.systemStatus());
            assertEquals(!pending,current.statusValid());
            assertTrue(current.winches().stream().allMatch(w->expected.equals(w.operatingStatus())));
            assertFalse(store.latest("plc").orElseThrow().status().online());
            assertEquals("AUTO",current.operationMode());
            assertEquals(before.totalTension(),current.totalTension());
            assertEquals(before.systemCurrentHeight(),current.systemCurrentHeight());
            assertEquals(before.updatedAt(),current.updatedAt());
            assertNull(current.movementDirection());
        }
        var restarted=new CleaningSystemState();
        restarted.restore(sample);
        var cached=pages.home(system(),restarted.realtime("plc"));
        assertEquals("OFFLINE",cached.systemStatus());
        assertEquals(before.totalTension(),cached.totalTension());
        assertEquals(before.updatedAt(),cached.updatedAt());
    }

    @Test void startupDisplaysOfflineAndInitialHeightUntilReceivingActualStandby() {
        var properties = new com.company.project.config.PlcAccessProperties();
        var device = new com.company.project.config.PlcAccessProperties.Device();
        device.setId("plc");
        device.setEnabled(true);
        device.setHeightMin(BigDecimal.ONE);
        device.setHeightMax(new BigDecimal("27"));
        properties.setEnabled(true);
        properties.setDevices(List.of(device));
        var pages = new PageSnapshotConverter(properties);
        var converter = new CleaningDeviceConverter();
        var cached = converter.toRealtime(RunHistoryTrackerTest.raw(1, true, 0, 0, 0, "-2", 2, 0), null);
        var store = new CleaningSystemState();
        store.restore(cached);
        for (var sample : List.of(Optional.<TelemetrySample>empty(), store.realtime("plc"))) {
            var home = pages.home(system(), sample);
            assertFalse(home.online());
            assertEquals("离线", home.systemStatusText());
            assertTrue(home.statusValid());
            assertTrue(home.winches().stream().allMatch(w -> "离线".equals(w.statusText())));
            assertTrue(home.sensors().stream().allMatch(s -> "离线".equals(s.statusText())));
            assertTrue(home.faultSources().isEmpty());
            assertEquals(0, BigDecimal.ONE.compareTo(home.systemCurrentHeight()));
            assertEquals(BigDecimal.ONE, home.initialHeight());
            assertEquals("最低位置", home.heightPositionText());
            assertTrue(home.winches().stream().allMatch(w -> BigDecimal.ONE.compareTo(w.currentHeight()) == 0
                    && BigDecimal.ONE.equals(w.initialHeight()) && w.speed().signum() == 0));
        }

        var raw = RunHistoryTrackerTest.raw(2, true, 0, 0, 0, "12.5", 2, 0);
        var standby = converter.toRealtime(raw, null);
        var online = pages.home(system(), Optional.of(standby));
        assertEquals("待机", online.systemStatusText());
        assertTrue(online.winches().stream().allMatch(w -> "待机".equals(w.statusText()) && w.initialHeight() == null));
        assertEquals(new BigDecimal("12.5"), online.systemCurrentHeight());
        assertNull(online.initialHeight());
    }

    @Test void offlineDoesNotPresentNegativeCachedRopeReadingOrUseItInTotals() {
        var converter=new CleaningDeviceConverter();
        var raw=RunHistoryTrackerTest.raw(1,true,0,0,0,"12",2,0);
        var points=raw.points().stream().map(p->"ropeTension".equals(p.field())&&p.index()==1
                ?new com.company.project.domain.bo.plc.PlcDeviceSnapshotBo.Point("ropeTension-1",p.field(),1,p.ropeId(),p.sensorId(),p.winchId(),"kg",
                        BigDecimal.ZERO,new BigDecimal("-1.019716"),true):p).toList();
        var snapshot=new com.company.project.domain.bo.plc.PlcDeviceSnapshotBo(raw.deviceId(),true,raw.sequence(),raw.sampledAt(),points);
        var online=converter.toRealtime(snapshot,null);
        var stored=online.withForceReadings(online.ropes().stream().map(rope ->
                rope.withDisplayTension(rope.signedTensionKg().signum() < 0 ? null : rope.tension())).toList(), online.winches())
                .withForcePolicy(OperationMode.AUTO,OperationMode.AUTO,raw.sampledAt(),null);
        var state=new CleaningSystemState();
        state.restore(stored);
        var page=new PageSnapshotConverter().home(system(),state.realtime("plc"));
        assertEquals(BigDecimal.ZERO,page.sensors().get(0).pressure());
        assertEquals("OFFLINE",page.sensors().get(0).quality());
        assertEquals("LAST_KNOWN",page.sensors().get(1).quality());
        assertEquals(new BigDecimal("102"),page.sensors().get(1).pressure());
        assertEquals(new BigDecimal("102"),page.winches().get(0).totalTension());
        assertEquals(new BigDecimal("207"),page.winches().get(1).totalTension());
        assertEquals(new BigDecimal("735"),page.totalTension());
        assertTrue(online.ropes().get(0).signedTensionKg().signum()<0,"原始缓存仍可用于诊断");
    }

    @Test void latestPlcResponseOverridesOfflineEvenWhenHistoryWriteFails() {
        var properties = new com.company.project.config.PlcAccessProperties();
        var devices = new com.company.project.repository.device.DeviceManager(properties,
                org.mockito.Mockito.mock(com.company.project.repository.cleaning.CleaningDeviceDao.class));
        var commands = org.mockito.Mockito.mock(com.company.project.service.CleaningCommandService.class);
        var statistics = org.mockito.Mockito.mock(com.company.project.service.CleaningStatisticsService.class);
        org.mockito.Mockito.when(statistics.runtimeEnabled()).thenReturn(true);
        org.mockito.Mockito.doThrow(new IllegalStateException("历史暂存不可用"))
                .when(statistics).acceptRuntimeWrite(org.mockito.ArgumentMatchers.any());
        var service = new CleaningServiceImpl(devices, commands, statistics);
        var offline = RunHistoryTrackerTest.raw(1, false, 0, 0, 0, "1", 2, 0);
        service.acceptRealtimeSnapshot(offline);
        var pages = new PageSnapshotConverter();
        assertEquals("离线", pages.home(system(), service.latest("plc")).systemStatusText());
        assertThrows(IllegalStateException.class, () -> service.acceptDeviceSnapshot(offline));

        service.acceptRealtimeSnapshot(RunHistoryTrackerTest.raw(2, true, 0, 0, 0, "1.2", 2, 0));
        var home = pages.home(system(), service.latest("plc"));
        assertTrue(home.online());
        assertEquals("待机", home.systemStatusText());
        assertEquals(new BigDecimal("1.2"), home.systemCurrentHeight());
    }
}
