package com.company.project.service.cleaning;

import com.company.project.domain.bo.OperationMode;
import com.company.project.domain.bo.plc.FieldPointLog;
import com.company.project.domain.bo.telemetry.RunHistoryBo.SavedFrame;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Write;
import com.company.project.info.buffer.cleaning.OrdinaryWriteBuffer;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class OrdinaryWriteBufferTest {
    @Test void sharedCapacityDropsOnlyNewTasksAndAllowsTheOtherConsumerToCommit() {
        var buffer=new OrdinaryWriteBuffer();
        for (int i=1;i<=768;i++) {
            if (i%2==0) buffer.offerLog(log(i));
            else buffer.offerMeasurement(measurement(i));
            if (i==256) assertDepth(buffer,256,0,0);
            if (i==512) assertDepth(buffer,256,256,0);
        }
        assertDepth(buffer,256,256,256);
        buffer.offerMeasurement(measurement(769));
        buffer.offerLog(log(770));
        buffer.offerLog(log(771));
        var drop=buffer.status().bySource().get("plc");
        assertEquals(1,drop.measurementBatches());
        assertEquals(12,drop.forceRows());
        assertEquals(2,drop.pointLogs());
        assertEquals(14,buffer.status().totalRows());

        assertThrows(IllegalStateException.class,()->buffer.writeMeasurements(2,task->{throw new IllegalStateException();}));
        var logs=new ArrayList<Long>();
        buffer.writeLogs(2,task->logs.add(task.sequence()));
        assertEquals(List.of(2L,4L),logs);
        assertDepth(buffer,254,256,256);
        buffer.offerLog(log(772));
        var measurements=new ArrayList<Long>();
        buffer.writeMeasurements(2,task->measurements.add(task.sequence()));
        assertEquals(List.of(1L,3L),measurements);
        assertEquals(14,buffer.status().totalRows());
        assertEquals(0,new OrdinaryWriteBuffer().status().totalRows());
    }

    private static void assertDepth(OrdinaryWriteBuffer buffer,int a,int b,int c) {
        var depth=buffer.status();
        assertEquals(List.of(a,b,c),List.of(depth.first(),depth.second(),depth.third()));
    }

    private static Write measurement(long seq) {
        var raw=RunHistoryTrackerTest.raw(seq,true,0,0,0,"1",2,0);
        var sample=new CleaningDeviceConverter().toRealtime(raw,null)
                .withForcePolicy(OperationMode.MANUAL,OperationMode.MANUAL,raw.sampledAt(),null);
        var frame=new SavedFrame("test:"+seq,null,seq,raw.sampledAt(),Map.of(),raw,sample);
        return new Write("test","plc",seq,raw.sampledAt(),null,null,frame,List.of());
    }

    private static FieldPointLog log(long seq) {
        return new FieldPointLog("plc","test",seq,1L,Instant.EPOCH,"POINT_SNAPSHOT",Map.of(),Map.of(),Map.of());
    }
}
