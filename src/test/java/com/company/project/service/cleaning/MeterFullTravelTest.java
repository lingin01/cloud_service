package com.company.project.service.cleaning;

import com.company.project.config.PlcAccessProperties.Device;
import com.company.project.config.PlcAccessProperties.Point;
import com.company.project.domain.bo.ForceDisplaySettings;
import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.plc.*;
import com.company.project.domain.bo.telemetry.RunHistoryBo.*;
import com.company.project.infrastructure.plc.ModbusTcpCodec;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class MeterFullTravelTest {
    private static List<Write> replay(Device mapping) {
        var tracker = new RunHistoryTracker();
        var converter = new CleaningDeviceConverter();
        var display = new ForceDisplayResolver();
        var settings = ForceDisplaySettings.fromConfiguration(MeterTestDatabase.configuration(1,mapping).get("forceDisplaySettings"));
        var groups = Set.of(PlcReadGroup.RUN_STATE, PlcReadGroup.SENSOR_FORCE, PlcReadGroup.MOTOR_FORCE, PlcReadGroup.HEIGHT_SPEED);
        var acquisition = new PlcAcquisition(PlcAcquisition.Group.RUNTIME, "travel", 1L, null, groups, null, 1L, Map.of());
        var writes = new ArrayList<Write>();
        TelemetrySample previous = null;
        for (var frame : MeterPlcScript.fullTravel()) {
            var at = Instant.parse("2026-11-23T03:00:00Z").plusSeconds(frame.marker());
            var points = mapping.getPoints().stream().map(p -> decode(frame,p,at)).toList();
            var raw = new PlcDeviceSnapshotBo(mapping.getId(),true,frame.marker(),at,points,true,at,acquisition);
            var sample = display.apply(raw,converter.toRealtime(raw,previous,mapping,Map.of(),null),previous,settings);
            assertEquals(frame.cm(), sample.winches().get(0).heightMeters().movePointRight(2)
                    .setScale(0,java.math.RoundingMode.HALF_UP).intValueExact(), frame.label());
            tracker.accept(raw,sample,mapping,Map.of(),false,null,false,0L,
                    write -> { if (write.detailWork()) writes.add(write); });
            previous = sample;
        }
        return writes;
    }

    @Test void automaticStopsUseObservedHeightsInsideWiderLimits() {
        var mapping=MeterTestDatabase.fullTravelMapping(15021, 1);
        mapping.setHeightMin(BigDecimal.ONE);
        mapping.setHeightMax(BigDecimal.valueOf(28));
        var frames=replay(mapping).stream().flatMap(w->w.additionalFrames().stream()).toList();
        for (boolean auto : List.of(false,true)) {
            var points=frames.stream().filter(f->(f.recordCode()!=null)==auto)
                    .flatMap(f->f.detailPoints().values().stream()).toList();
            assertTrue(points.stream().anyMatch(p->p.motion()==DetailMotion.UP));
            assertEquals(auto,points.stream().anyMatch(p->p.motion()==DetailMotion.BOTTOM_STOP || p.motion()==DetailMotion.TOP_STOP));
        }
    }

    @Test void productionRetentionSelectsTheFullTripAndThreeDistinctStops() {
        var writes=replay(MeterTestDatabase.fullTravelMapping(15021, 1));
        var runs = writes.stream().map(Write::run).filter(Objects::nonNull).toList();
        assertEquals(1,runs.size());
        var run = runs.get(0);
        assertEquals("NORMAL_COMPLETED",run.result());
        assertEquals(4,run.startPoints().size());
        run.startPoints().values().forEach(p -> assertEquals(0,new BigDecimal("1.20").compareTo(p.height())));
        for (boolean auto : List.of(false,true)) {
            var saved = writes.stream().filter(w -> (w.run()!=null)==auto).flatMap(w->w.additionalFrames().stream()).toList();
            for (int slot=1; slot<=(auto?4:1); slot++) {
                int axis = slot;
                var details = saved.stream().map(f->f.detailPoints().get(axis)).filter(Objects::nonNull).toList();
                var stops = details.stream().filter(d->d.speedBasis()==DetailSpeedBasis.CONFIRMED_STOP).toList();
                assertEquals(List.of(DetailMotion.BOTTOM_STOP,DetailMotion.TOP_STOP,DetailMotion.BOTTOM_STOP),
                        stops.stream().map(DetailPoint::motion).toList(),"端点顺序 W"+axis);
                for (var stop : stops) {
                    assertEquals(stop.motion()==DetailMotion.TOP_STOP?2720:120,Math.round(stop.height().doubleValue()*100));
                    assertEquals(0,stop.speed().signum());
                    assertNull(stop.gridHeight());
                }
                assertTrue(details.stream().allMatch(d->d.servo() && d.sensors().size()==2));
                for (var motion : List.of(DetailMotion.UP,DetailMotion.DOWN)) {
                    var grid = details.stream().filter(d->d.motion()==motion).map(d->d.gridHeight().movePointRight(2).intValueExact()).sorted().toList();
                    int wanted = auto && motion==DetailMotion.DOWN ? 0 : 260;
                    assertEquals(wanted,grid.size(),"米格数 "+auto+" W"+axis+" "+motion);
                    for (int i=0;i<wanted;i++) assertEquals((motion==DetailMotion.UP?130:120)+10*i,grid.get(i));
                }
                if (auto) assertTrue(saved.stream().map(f->f.selections().get(axis)).filter(Objects::nonNull)
                        .anyMatch(s->s.plotHeight().compareTo(new BigDecimal("27.20"))==0),"最高处的上行代表点");
            }
        }
    }

    private static PlcDeviceSnapshotBo.Point decode(MeterPlcScript.Frame frame, Point point, Instant at) {
        boolean bits = point.getFunctionCode()==1;
        var payload = ByteBuffer.allocate(2*point.getDataType().words());
        if (bits) payload.put((byte)(frame.bit(point.getAddress())?1:0));
        else for (int i=0;i<point.getDataType().words();i++) payload.putShort((short)frame.word(point.getAddress()+i));
        var raw = ModbusTcpCodec.decodeRaw(point,payload.array(),0,bits);
        var value = ModbusTcpCodec.decode(point,payload.array(),0,bits);
        return new PlcDeviceSnapshotBo.Point(point.getId(),point.getField(),point.getIndex(),point.getRopeId(),point.getSensorId(),
                point.getWinchId(),point.getUnit(),point.getActiveValue(),value,value!=null,raw,at);
    }
}
