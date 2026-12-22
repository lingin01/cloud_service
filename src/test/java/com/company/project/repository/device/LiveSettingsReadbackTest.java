package com.company.project.repository.device;

import com.company.project.config.PlcAccessProperties;
import com.company.project.domain.bo.StoredSettingsBo;
import com.company.project.domain.bo.plc.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalTime;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LiveSettingsReadbackTest {
    @Test void liveReadbackPreservesSavedVersionRejectsOldFramesAndExpires() {
        var config=mock(PlcAccessProperties.class);
        var device=new PlcAccessProperties.Device();
        device.setConfigurationVersion(24L);
        when(config.activeDevice("plc")).thenReturn(Optional.of(device));
        var manager=new DeviceManager(config,null);
        var now=Instant.parse("2026-12-05T08:51:30Z");
        var points=new ArrayList<PlcDeviceSnapshotBo.Point>();
        var group=PlcReadGroup.RUN_PARAMETERS;
        Map.of("settingsStartHour",16,"settingsStartMinute",52,"settingsIntervalHour",1,
                "settingsIntervalMinute",0,"settingsSpeed",2,"settingsDownSpeed",2,
                "settingsTopDwellHour",2,"settingsTopDwellMinute",0).forEach((field,n)->{
            var mapping=new PlcAccessProperties.Point();
            mapping.setEnabled(true);
            mapping.setField(field);
            mapping.setReadGroupKey(group);
            device.getPoints().add(mapping);
            var value=BigDecimal.valueOf(n);
            points.add(new PlcDeviceSnapshotBo.Point(field,field,1,null,null,null,null,null,value,true,value,now));
        });
        var source=new PlcAcquisition(group.category(),"s",2L,null,Set.of(group),null,24L);
        manager.recordParameterSnapshot(new PlcDeviceSnapshotBo("plc",true,2,now,points,false,null,source));
        manager.recordParameterSnapshot(new PlcDeviceSnapshotBo("plc",true,1,now.minusSeconds(1),List.of(),false,null,source));
        var stored=new StoredSettingsBo(7,null,null,null,"SAVED",null);
        var current=manager.displaySettings("plc",stored,now).orElseThrow();
        assertEquals(7,current.savedVersion());
        assertNull(current.saved());
        assertEquals(LocalTime.of(16,52),current.applied().startTime());
        assertEquals(3600L,current.applied().intervalSeconds());
        assertEquals(7200,current.applied().topDwellSeconds());
        assertEquals("GOOD",current.observations().get("startTime").quality());
        assertEquals("LAST_KNOWN",manager.displaySettings("plc",stored,now.plusSeconds(120))
                .orElseThrow().observations().get("startTime").quality());
        // 历史分发还未消费新参数时，页面可先看到采集器当批值。切换会话后只能显示保留值。
        var updated=new ArrayList<>(points);
        updated.removeIf(point->point.field().equals("settingsStartMinute"));
        var minute=BigDecimal.valueOf(58);
        updated.add(new PlcDeviceSnapshotBo.Point("minute","settingsStartMinute",1,null,null,null,null,null,
                minute,true,minute,now));
        var fresh=new PlcDeviceSnapshotBo("plc",true,3,now,updated,false,null,source);
        manager.setDisplayReadings((id,key)->Optional.of(new DisplayReadings.View(true,fresh)));
        assertEquals(LocalTime.of(16,58),manager.displaySettings("plc",stored,now).orElseThrow().applied().startTime());
        manager.setDisplayReadings((id,key)->Optional.of(new DisplayReadings.View(false,fresh)));
        assertEquals("LAST_KNOWN",manager.displaySettings("plc",stored,now).orElseThrow()
                .observations().get("startTime").quality());
        device.setConfigurationVersion(25L);
        assertTrue(manager.displaySettings("plc",stored,now).isEmpty());
    }
}
