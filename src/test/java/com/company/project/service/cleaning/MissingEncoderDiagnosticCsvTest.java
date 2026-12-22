package com.company.project.service.cleaning;

import com.company.project.config.PlcAccessProperties;
import com.company.project.domain.bo.OperationMode;
import com.company.project.domain.bo.plc.*;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Write;
import com.company.project.service.diagnostics.RoundCsvRecorder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class MissingEncoderDiagnosticCsvTest {
    @TempDir Path root;
    private static final String ID="现场采集";
    private final Instant start=Instant.now().plusSeconds(5);
    private final CleaningDeviceConverter converter=new CleaningDeviceConverter();
    private final PlcAccessProperties.Device config=new PlcAccessProperties.Device();
    private final List<Write> writes=new ArrayList<>();
    private RoundCsvRecorder recorder() { return new RoundCsvRecorder(root.toString(),ID,true); }

    @Test void noEncoderAtStartKeepsMeasurementsAcrossPauseAndRestartWithoutCreatingBusinessRuns() throws Exception {
        var tracker=new RunHistoryTracker();
        tracker.setDiagnosticCsv(recorder());
        submit(tracker,frame(1,0,false,false,0,"a"));
        submit(tracker,frame(2,1,true,false,0,"a"));
        submit(tracker,frame(3,0,false,false,0,"a")); // 暂停，不是结轮。
        tracker=new RunHistoryTracker();
        tracker.setDiagnosticCsv(recorder());
        var down=frame(4,-1,true,false,0,"b"); // 重连使用另一个采集会话。
        submit(tracker,down);
        submit(tracker,down);
        assertEquals(1,files().size());
        var lines=Files.readAllLines(files().get(0));
        assertEquals(4,lines.size());
        var header=Arrays.asList(lines.get(0).split(","));
        var row=lines.get(1).split(",",-1);
        assertEquals("",row[header.indexOf("轴1_高度(m)（D53-D54）")]);
        assertEquals("0",row[header.indexOf("轴1_编码器原值（D53-D54）")]);
        assertEquals("",row[header.indexOf("轴2_编码器原值（D55-D56）")]); // 二轴没有编码器和转矩点。
        assertEquals(0,new BigDecimal("102").compareTo(new BigDecimal(row[header.indexOf("轴2_绳1拉力(kg)（D32）")])));
        assertEquals("102",row[header.indexOf("轴2_绳1原值（D32）")]);
        assertEquals("STOP",lines.get(2).split(",",-1)[header.indexOf("轴1_方向（M402/M403）")]);
        assertEquals("DOWN",lines.get(3).split(",",-1)[header.indexOf("轴1_方向（M402/M403）")]);
        assertFalse(tracker.hasActiveRun(ID));
        assertTrue(writes.stream().allMatch(w->w.run()==null));

        tracker.acceptRunState(frame(5,0,false,true,0,"b"));
        // 此批在完成沿后才组装完，但携带的状态位是完成沿前读取的。
        var lateStatus=frame(4,1,true,false,0,"b");
        var lateFrame=new PlcDeviceSnapshotBo(ID,true,6,start.plusSeconds(6),lateStatus.points(),true,
                lateStatus.operationModeObservedAt(),lateStatus.acquisition());
        submit(tracker,lateFrame);
        submit(tracker,frame(7,1,true,false,0,"b"));
        assertEquals(2,files().size());
        assertEquals(4,Files.readAllLines(files().get(0)).size(),"完成后的待机采样不得追加到旧轮");
        assertEquals(2,Files.readAllLines(files().get(1)).size());
    }

    @Test void laterConfirmedBusinessNumberStaysInSameFileAfterRestart() throws Exception {
        var recorder=recorder();
        var first=frame(1,1,true,false,0,"a");
        recorder.recordFrame(null,null,first,sample(first),true);
        var file=files().get(0);
        var second=frame(2,1,true,false,0,"a");
        recorder.recordFrame("RUN-real",second.sampledAt(),second,sample(second),true);
        recorder=recorder();
        var third=frame(3,0,true,false,0,"b");
        recorder.recordFrame("RUN-real",second.sampledAt(),third,sample(third),true);
        assertEquals(List.of(file),files());
        var lines=Files.readAllLines(file);
        assertTrue(lines.get(1).split(",",-1)[4].startsWith("DIAG-"));
        assertEquals("RUN-real",lines.get(2).split(",",-1)[4]);
        assertEquals("RUN-real",lines.get(3).split(",",-1)[4]);
    }

    @Test void descendingThenAscendingStartsNewFileIfNoCompletionPulseWasSampled() throws Exception {
        var recorder=recorder();
        for (int i=1;i<=4;i++) {
            var raw=frame(i,i==1 || i==4?1:i==2?-1:0,true,false,0,"s");
            recorder.recordFrame(null,null,raw,sample(raw),true);
        }
        assertEquals(2,files().size());
        assertEquals(4,Files.readAllLines(files().get(0)).size());
        assertEquals(2,Files.readAllLines(files().get(1)).size());
    }

    @Test void disablingDuringFallbackDoesNotStartAPartialFileOnEnable() throws Exception {
        var recorder=recorder();
        var initial=atNow(frame(1,1,true,false,0,"s"));
        recorder.recordFrame(null,null,initial,sample(initial),true);
        recorder.setEnabled(ID,false);
        recorder.setEnabled(ID,true);
        var after=frame(2,0,true,false,0,"s");
        recorder.recordFrame(null,null,after,sample(after),true);
        assertEquals(2,Files.readAllLines(files().get(0)).size());
        recorder.recordFrame(null,null,frame(3,0,false,true,0,"s"),null,true);
        var next=frame(4,1,true,false,0,"s");
        recorder.recordFrame(null,null,next,sample(next),true);
        assertEquals(2,files().size());
    }

    private PlcDeviceSnapshotBo atNow(PlcDeviceSnapshotBo r) {
        return new PlcDeviceSnapshotBo(ID,true,r.sequence(),Instant.now(),r.points(),true,Instant.now(),r.acquisition());
    }

    private List<Path> files() throws Exception {
        // 同分钟的 -02.csv 按字典序排在 .csv 前面，按首条实测时间核对先后。
        try (var tree=Files.walk(root)) {
            return tree.filter(p->p.toString().endsWith(".csv") && !p.getParent().endsWith("诊断明细")).sorted(java.util.Comparator.comparing(p->{
                try { return Files.readAllLines(p).get(1).split(",",-1)[2]; }
                catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
            })).toList();
        }
    }
    private void submit(RunHistoryTracker tracker,PlcDeviceSnapshotBo raw) {
        tracker.accept(raw,sample(raw),config,Map.of(),false,null,false,0L,null,writes::add);
    }
    private com.company.project.domain.bo.TelemetrySample sample(PlcDeviceSnapshotBo raw) {
        return converter.toRealtime(raw,null,config).withForcePolicy(OperationMode.AUTO,OperationMode.AUTO,raw.sampledAt(),null);
    }
    private PlcDeviceSnapshotBo frame(int seq,int direction,boolean active,boolean done,int encoder,String session) {
        var at=start.plusSeconds(seq);
        var p=new ArrayList<PlcDeviceSnapshotBo.Point>();
        p.add(point("operationMode",1,1,null,null,at));
        p.add(point("automaticCycleActive",1,active?1:0,null,null,at));
        p.add(point("cycleCompleted",1,done?1:0,null,null,at));
        for(int i=1;i<=4;i++) {
            String id="电机"+i;
            p.add(point("winchUp",i,direction>0?1:0,id,null,at));
            p.add(point("winchDown",i,direction<0?1:0,id,null,at));
            p.add(point("ropeTension",2*i-1,100+i,id,"绳"+i,at));
            if (i!=2) p.add(point("encoderCount",i,encoder,id,null,at));
        }
        return new PlcDeviceSnapshotBo(ID,true,seq,at,p,true,at,new PlcAcquisition(PlcAcquisition.Group.RUNTIME,
                session,1L,null,Set.of(PlcReadGroup.SENSOR_FORCE,PlcReadGroup.HEIGHT_SPEED),null,1L));
    }
    private static PlcDeviceSnapshotBo.Point point(String field,int index,int n,String winch,String sensor,Instant at) {
        var v=BigDecimal.valueOf(n);
        return new PlcDeviceSnapshotBo.Point(field+index,field,index,sensor,sensor,winch,"kg",BigDecimal.ONE,v,true,v,at);
    }
}
