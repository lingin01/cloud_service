package com.company.project.service.cleaning;
import static org.mockito.Mockito.*;
import com.company.project.config.PlcAccessProperties;
import com.company.project.domain.bo.CleaningSettingsBo;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.PlcReadGroup;
import com.company.project.service.cleaning.ReportIdleWindow.Round;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ReportIdleWindowTest {
    private final PlcAccessProperties.Device device=new PlcAccessProperties.Device();
    private final Instant morning=Instant.parse("2026-12-14T00:00:00Z");
    private final Instant evening=morning.plusSeconds(14*3600);
    private final Round bottom=new Round(null,false,null,null,null);
    private final CleaningSettingsBo settings=new CleaningSettingsBo(LocalTime.of(8,30),3600L,BigDecimal.TEN,7200);

    private static PlcDeviceSnapshotBo.Point point(String field,int slot,int value) {
        return new PlcDeviceSnapshotBo.Point(field+slot,field,slot,null,null,null,null,
                BigDecimal.ONE,BigDecimal.valueOf(value),true);
    }

    private static List<PlcDeviceSnapshotBo.Point> stopped(int stage) {
        var points=new ArrayList<PlcDeviceSnapshotBo.Point>();
        points.add(point("systemState",1,2));
        points.add(point("automaticRunState",1,stage));
        points.add(point("automaticCycleActive",1,stage==0?0:1));
        for (int i=1;i<=4;i++) {
            points.add(point("winchUp",i,0));
            points.add(point("winchDown",i,0));
        }
        return points;
    }

    private boolean allows(Instant now,boolean daily,Round round,List<PlcDeviceSnapshotBo.Point> points) {
        var observed=points.stream().map(p->new PlcDeviceSnapshotBo.Point(p.pointId(),p.field(),p.index(),
                null,null,null,null,p.activeValue(),p.value(),p.valid(),p.value(),now)).toList();
        var status=new PlcDeviceSnapshotBo("plc",true,1,now,observed);
        return ReportIdleWindow.allows(device,device.collectionPolicy(),status,round,settings,now,daily);
    }

    @Test void serviceRechecksTheLatestFeedbackBeforeHistoryProcessingCatchesUp() {
        var devices=mock(com.company.project.repository.device.DeviceManager.class);
        var systems=mock(com.company.project.repository.device.PageSystemRegistry.class);
        when(systems.all()).thenReturn(List.of(new com.company.project.domain.bo.page.PageSystemBo(
                "system","一号","plc",List.of(),Set.of())));
        var statistics=mock(com.company.project.service.CleaningStatisticsService.class);
        when(statistics.runtimeEnabled()).thenReturn(true);
        when(statistics.runtimeConfiguration("plc")).thenReturn(Map.of("settingsApplied",settings));
        when(devices.activeDevice("plc")).thenReturn(Optional.of(device));
        var service=new CleaningServiceImpl(devices,mock(com.company.project.service.CleaningCommandService.class),
                statistics,systems);
        var points=stopped(0);
        points.add(point("operationMode",1,1));
        var still=new PlcDeviceSnapshotBo("plc",true,1,morning,points);
        when(devices.snapshot("plc")).thenReturn(Optional.of(still));
        assertFalse(service.allowsReports(morning,true));
        service.acceptDeviceSnapshot(still);
        assertTrue(service.allowsReports(morning,true));
        var up=new PlcDeviceSnapshotBo("plc",true,2,morning.plusMillis(100),stopped(1));
        when(devices.displayGroup("plc",PlcReadGroup.RUN_STATE)).thenReturn(Optional.of(
                new com.company.project.repository.device.DisplayReadings.View(true,up)));
        assertFalse(service.allowsReports(morning.plusMillis(100),true));
    }

    @Test void topNeedsConfirmedArrivalAndFiveMinutesRemainingAndNeverClosesAnEvening() {
        var top=stopped(2);
        var arrived=morning.minusSeconds(6900);
        var run=new Round(null,true,arrived,Map.of("topDwellSeconds",7200),null);
        assertTrue(allows(morning,true,run,top));
        assertFalse(allows(morning.plusSeconds(1),true,run,top));
        assertFalse(allows(morning,true,new Round(null,true,arrived,null,null),top));
        assertFalse(allows(morning,true,new Round(null,true,null,settings,null),top));
        assertFalse(allows(morning,true,run,stopped(0)));
        assertFalse(allows(morning,true,bottom,top));
        assertFalse(allows(evening,false,new Round(null,true,evening.minusSeconds(30),settings,null),top));
    }

    @Test void noMotionOnEveryAxisAndFreshMatchingEvidenceRequired() {
        assertTrue(allows(morning,true,bottom,stopped(0)));
        assertFalse(allows(morning,true,null,stopped(0)));
        assertFalse(allows(morning,true,new Round("prior",false,null,null,null),stopped(0)));
        for (int stage:new int[]{1,3,9}) assertFalse(allows(morning,true,bottom,stopped(stage)));
        var points=stopped(0);
        points.remove(points.size()-1);
        assertFalse(allows(morning,true,bottom,points));
        points.add(point("winchDown",4,1));
        assertFalse(allows(morning,true,bottom,points));
        for (boolean online:new boolean[]{false,true}) {
            var status=new PlcDeviceSnapshotBo("plc",online,1,online?morning.minusSeconds(30):morning,stopped(0));
            assertFalse(ReportIdleWindow.allows(device,device.collectionPolicy(),status,bottom,settings,morning,true));
        }
    }

    @Test void timedStartAndIntervalBlockImminentWork() {
        assertFalse(allows(morning.plusSeconds(26*60),true,bottom,stopped(0)));
        var previous=new Round(null,false,null,null,morning.minusSeconds(3400));
        assertFalse(allows(morning,true,previous,stopped(0)));
        assertTrue(allows(evening,false,bottom,stopped(0)));
        assertTrue(allows(evening,false,new Round(null,false,null,null,evening.minusSeconds(600)),stopped(0)));
    }

    @Test void eveningUsesActualStopAndOnlyReservesAnImminentStart() {
        var points=stopped(0);
        int address=20;
        for (String field:List.of("nextStartHour","nextStartMinute")) {
            var mapping=new PlcAccessProperties.Point();
            mapping.setEnabled(true);
            mapping.setAddress(address++);
            mapping.setField(field);
            mapping.setReadGroupKey(PlcReadGroup.RUN_STATE);
            mapping.setDataType(PlcAccessProperties.DataType.INT16);
            device.getPoints().add(mapping);
        }
        points.add(point("nextStartHour",1,23));
        assertTrue(allows(evening,false,bottom,points));
        points.add(point("nextStartMinute",1,0));
        assertTrue(allows(evening,false,bottom,points));
        assertFalse(allows(evening.plusSeconds(57*60),false,bottom,points));
        assertTrue(allows(evening.plusSeconds(3*3600),false,bottom,points));
        assertTrue(allows(evening.plusSeconds(3700),false,bottom,points));
        points.set(points.size()-2,point("nextStartHour",1,0));
        points.set(points.size()-1,point("nextStartMinute",1,1));
        assertFalse(allows(evening.plusSeconds(118*60),false,bottom,points));
    }
}
