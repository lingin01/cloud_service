package com.company.project.service.cleaning;

import com.company.project.config.PlcAccessProperties;
import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.PlcEngineering;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 编码器0保留原值，但不能形成负高度、停止速度或跨缺测区间的速度。 */
class EncoderZeroFilteringTest {
    private final PlcAccessProperties.Device configuration=new PlcAccessProperties.Device();
    EncoderZeroFilteringTest() {
        configuration.setEncoderBottomCounts(Map.of(1,n(1000),2,n(2000),3,n(3000),4,n(4000)));
        configuration.setEncoderReferenceHeight(BigDecimal.ONE);
    }
    private static BigDecimal n(long value){return BigDecimal.valueOf(value);}
    private static PlcDeviceSnapshotBo.Point point(String field,int slot,BigDecimal value) {
        boolean rope="ropeTension".equals(field);
        int axis=rope?(slot-1)/2+1:slot;
        return new PlcDeviceSnapshotBo.Point(field+"-"+slot,field,slot,rope?"R"+slot:"",rope?"S"+slot:"","W"+axis,
                "kg",BigDecimal.ONE,value,true,value);
    }
    private PlcDeviceSnapshotBo frame(long seq,long offset,Set<Integer> zeroSlots,boolean moving,boolean timer) {
        var points=new ArrayList<PlcDeviceSnapshotBo.Point>();
        points.add(point("systemState",1,n(moving?1:2)));
        points.add(point("fault",1,BigDecimal.ZERO));
        for(int i=1;i<=4;i++) {
            points.add(point("encoderCount",i,zeroSlots.contains(i)?BigDecimal.ZERO:configuration.getEncoderBottomCounts().get(i).add(n(offset))));
            points.add(point("winchUp",i,n(moving?1:0)));points.add(point("winchDown",i,BigDecimal.ZERO));
            if(timer)points.add(point("axisRunSeconds",i,n(seq)));
            points.add(point("winchTorque",i,n(100)));
            // 即使有备用高度/速度，编码器0也不应伪装成有效计算结果。
            points.add(point("winchHeight",i,n(99)));points.add(point("winchSpeed",i,n(6)));
            points.add(point("ropeTension",i*2-1,n(200)));points.add(point("ropeTension",i*2,n(200)));
        }
        return new PlcDeviceSnapshotBo("zero-test",true,seq,Instant.EPOCH.plusSeconds(seq),points);
    }
    @Test void zeroCountsRemainInRawDataAndDoNotCalculateHeightOrStoppedSpeed() {
        var raw=frame(1,0,Set.of(1,2,3,4),false,true);
        var sample=new CleaningDeviceConverter().toRealtime(raw,null,configuration);
        for(var w:sample.winches()) {
            assertNull(w.heightMeters());assertFalse(w.heightValid());
            assertNull(w.speed());assertFalse(w.speedValid());
            assertTrue(w.torqueValid());assertNotNull(w.torqueKg());
        }
        assertNull(sample.ringHeightMeters());assertFalse(sample.heightValid());
        assertNull(sample.groupAverageHeight());assertEquals(0,sample.validSpeedCount());
        assertEquals(8,sample.validTensionCount());assertEquals(0,n(1600).compareTo(sample.systemTotalTension()));
        raw.points().stream().filter(p->"encoderCount".equals(p.field())).forEach(p->{
            assertTrue(p.valid());assertEquals(BigDecimal.ZERO,p.rawValue());assertEquals(BigDecimal.ZERO,p.value());
        });
    }
    @Test void oneZeroCountOnlyExcludesThatWinchAndDoesNotMoveTheRingUsingThreeHeights() {
        var sample=new CleaningDeviceConverter().toRealtime(frame(1,0,Set.of(3),false,true),null,configuration);
        assertNull(sample.winches().get(2).heightMeters());assertFalse(sample.winches().get(2).heightValid());
        for(int i:List.of(0,1,3))assertEquals(0,BigDecimal.ONE.compareTo(sample.winches().get(i).heightMeters()));
        assertEquals(0,BigDecimal.ONE.compareTo(sample.groupAverageHeight()));
        assertNull(sample.ringHeightMeters());assertFalse(sample.heightValid());assertEquals(3,sample.validSpeedCount());
    }
    @Test void speedRebasesAfterAZeroAndResumesFromTwoFreshNonzeroCounts() {
        var converter=new CleaningDeviceConverter();
        var a=converter.toRealtime(frame(1,0,Set.of(),true,true),null,configuration);
        var b=converter.toRealtime(frame(2,100,Set.of(),true,true),a,configuration);
        assertTrue(b.winches().stream().allMatch(w->w.speedValid()&&w.speed().signum()>0));
        var zero=converter.toRealtime(frame(3,0,Set.of(1,2,3,4),true,true),b,configuration);
        assertTrue(zero.winches().stream().allMatch(w->!w.heightValid()&&!w.speedValid()));
        var recovered=converter.toRealtime(frame(4,300,Set.of(),true,true),zero,configuration);
        assertTrue(recovered.winches().stream().allMatch(w->w.heightValid()&&!w.speedValid()));
        var next=converter.toRealtime(frame(5,400,Set.of(),true,true),recovered,configuration);
        for(int i=0;i<4;i++) {
            var expected=next.winches().get(i).heightMeters().subtract(recovered.winches().get(i).heightMeters()).multiply(n(60));
            assertTrue(next.winches().get(i).speedValid());assertEquals(0,expected.compareTo(next.winches().get(i).speed()));
        }
    }
    @Test void zeroCountCannotUseFallbackHeightOrSpeedWhenCalibrationOrTimerIsAbsent() {
        var raw=frame(1,0,Set.of(1,2,3,4),true,false);
        for(var config:List.of(configuration,new PlcAccessProperties.Device())) {
            var sample=new CleaningDeviceConverter().toRealtime(raw,null,config);
            assertTrue(sample.winches().stream().allMatch(w->w.heightMeters()==null&&w.speed()==null&&!w.heightValid()&&!w.speedValid()));
        }
    }
    @Test void sharedEngineeringFormulaSkipsZeroButKeepsAnActualBottomPosition() {
        assertNull(PlcEngineering.height(BigDecimal.ZERO,n(1000)));
        assertNull(PlcEngineering.height(configuration,1,BigDecimal.ZERO));
        assertNull(PlcEngineering.height(null,n(1000)));
        assertEquals(0,BigDecimal.ZERO.compareTo(PlcEngineering.height(n(1000),n(1000))));
        assertEquals(0,BigDecimal.ONE.compareTo(PlcEngineering.height(configuration,1,n(1000))));
    }
}
