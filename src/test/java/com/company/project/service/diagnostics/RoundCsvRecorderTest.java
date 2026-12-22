package com.company.project.service.diagnostics;

import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.plc.*;
import com.company.project.dto.plc.PlcReadSnapshotDto;
import com.company.project.service.cleaning.TestDeviceConverter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class RoundCsvRecorderTest {
    @TempDir Path dir;
    final Instant at=Instant.now().plusSeconds(5);
    final PlcAcquisition acq=new PlcAcquisition(PlcAcquisition.Group.RUNTIME,"session",1L,null);
    private static boolean detail(Path file) {
        return file.toString().endsWith(".csv") && !file.getParent().endsWith("诊断明细");
    }
    PlcDeviceSnapshotBo sample(int seq,String direction) {
        var points=new ArrayList<PlcDeviceSnapshotBo.Point>();
        for(String field:List.of("winchUp","winchDown")) {
            var value=BigDecimal.valueOf(field.equals(direction)?1:0);
            points.add(new PlcDeviceSnapshotBo.Point(field,field,1,null,null,"W1","",BigDecimal.ONE,value,true,value));
        }
        return new PlcDeviceSnapshotBo("plc-001",true,seq,at.plusMillis(seq*400L),points,true,at,acq);
    }
    private void append(RoundCsvRecorder writer,int seq,String dir) {
        var raw=sample(seq,dir);
        TelemetrySample engineering=new TestDeviceConverter().toRealtime(raw,null);
        writer.record("RUN-1",at,raw,engineering);
    }

    @Test void midTravelStopKeepsOnlyEdgesAndFaultTransitionsEvenAfterMinutes() throws Exception {
        var recorder=new RoundCsvRecorder(dir.toString(),"plc-001",true);
        append(recorder,1,"winchUp");
        for (int n=2;n<=502;n++) {
            var input=sample(n,"");
            var points=new ArrayList<>(input.points());
            var fault=n>=202 && n<=401 ? BigDecimal.ONE : BigDecimal.ZERO;
            points.add(new PlcDeviceSnapshotBo.Point("M3","fault",1,null,null,null,"",BigDecimal.ONE,
                    fault,true,fault,input.sampledAt()));
            var raw=new PlcDeviceSnapshotBo(input.deviceId(),true,n,input.sampledAt(),points,true,at,acq);
            recorder.record("RUN-1",at,raw,new TestDeviceConverter().toRealtime(raw,null));
        }
        append(recorder,503,"winchDown");
        append(recorder,504,"winchDown");
        try (var paths=Files.walk(dir)) {
            var file=paths.filter(RoundCsvRecorderTest::detail).findFirst().orElseThrow();
            var rows=Files.readAllLines(file);
            assertEquals(List.of(1,2,201,202,401,402,502,503,504),
                    rows.stream().skip(1).map(line->Integer.valueOf(line.split(",",2)[0])).toList());
            assertFalse(Files.exists(RoundCsvView.details(file)));
            assertTrue(rows.get(0).contains("轴1_编码器原值（D53-D54）"));
            assertTrue(rows.get(0).contains("轴4_绳2原值（D37）"));
            assertTrue(rows.get(0).contains("轴4_转矩原值（D73）"));
            assertTrue(rows.get(2).contains(",STOP,"));
            Files.writeString(file,"incomplete",StandardOpenOption.APPEND);
            append(new RoundCsvRecorder(dir.toString(),"plc-001",true),504,"winchDown");
            assertEquals(rows,Files.readAllLines(file));
        }
    }

    @Test void retryingTheLastStopAfterAnUnavailableViewDoesNotDuplicateEvidence() throws Exception {
        var recorder=new RoundCsvRecorder(dir.toString(),"plc-001",true);
        append(recorder,1,"");
        Path main;
        try (var paths=Files.walk(dir)) {
            main=paths.filter(RoundCsvRecorderTest::detail).findFirst().orElseThrow();
        }
        // 旧版双文件在重启后仍须恢复展示文件，且不能重复追加明细。
        var file=RoundCsvView.details(main);
        Files.createDirectories(file.getParent());
        Files.write(file,Files.readAllLines(main).stream().map(line->legacyRow(line,304)).toList());
        RoundCsvView.open(main,file);
        recorder=new RoundCsvRecorder(dir.toString(),"plc-001",true);
        append(recorder,2,"");
        append(recorder,3,""); // 重启后的第二帧才进入待写的停车末帧缓冲。
        var moved=Files.move(main,dir.resolve("unavailable"));
        assertFalse(recorder.settledForArchive());
        recorder.finishStop("plc-001");
        assertNotNull(recorder.status("plc-001").error());
        assertFalse(recorder.settledForArchive());
        Files.move(moved,main);
        recorder.finishStop("plc-001");
        assertNull(recorder.status("plc-001").error());
        assertTrue(recorder.settledForArchive());
        append(recorder,4,"winchUp");
        assertEquals(5,Files.readAllLines(main).size());
        assertEquals(5,Files.readAllLines(file).size());
    }

    @Test void viewShowsOneAutomaticSpeedExcludingPeerCopiesAndKeepsManualValuesSeparate() throws Exception {
        Path main=dir.resolve("test.csv");
        Path details=RoundCsvView.details(main);
        Files.createDirectories(details.getParent());
        String header="采集时间（北京时间）,运行模式,D201,轴1_高度(m),轴1_绳1拉力(kg),来源";
        for (int i=1;i<=4;i++) header+=",轴"+i+"_方向,轴"+i+"_有效速度,轴"+i+"_速度来源";
        String values="1.15369140625,234.7386232,\"plc,1\",UP,1.928,HEIGHT_DELTA,UP,2.000,MEASURED,"
                +"UP,2,SAME_FRAME_REFERENCE,UP,,UNAVAILABLE";
        String at="2026-12-13 08:58:51.599";
        Files.write(details,List.of(header,at+",1,1,"+values,at+",0,3,"+values,
                at+",1,2,"+values.replace("UP","STOP"),at+",1,2,"+values.replace("UP","STOP")
                .replace("1.928,HEIGHT_DELTA","0,CONFIRMED_STOP").replace("2.000,MEASURED","0,CONFIRMED_STOP")));
        RoundCsvView.open(main,details);
        var rows=Files.readAllLines(main);
        assertTrue(rows.get(1).startsWith(at+" 北京时间,自动,运行,上行,1.964,1.154,234.74,"));
        assertTrue(rows.get(2).contains(",手动,检修,上行,1号 1.928 / 2号 2,"));
        assertTrue(rows.get(3).contains(",停止,,"));
        assertTrue(rows.get(4).contains(",停止,0,"));
        assertTrue(rows.stream().allMatch(line->line.split(",",-1).length==21));
    }
    @Test void preparationBindsOnlyToTheNextRoundAndKeepsOneHeaderAndOneRowPerBatch() throws Exception {
        var recorder=new RoundCsvRecorder(dir.toString(),"plc-001",true);
        var evidence=new com.company.project.domain.bo.telemetry.RoundFrameEvidence("V5","STOP",1,400,false,
                BigDecimal.TEN,List.of(new com.company.project.domain.bo.telemetry.RoundFrameEvidence.Axis(
                BigDecimal.ONE,1,BigDecimal.ONE,BigDecimal.ZERO,"CONFIRMED_STOP","",null)));
        for (int seq:new int[]{1,2,2,3,3,4}) {
            var raw=sample(seq,seq<3?"":"winchUp");
            var value=new TestDeviceConverter().toRealtime(raw,null);
            recorder.recordFrame(seq<3?null:"RUN-1",sample(3,"winchUp").sampledAt(),raw,value,true,1,BigDecimal.ONE,evidence,seq<3);
        }
        var latest=recorder.status("plc-001").latest();
        assertEquals(4,latest.sequence());
        assertEquals("CONFIRMED_STOP",latest.evidence().axes().get(0).speedSource());
        try(var paths=Files.walk(dir)) {
            var lines=Files.readAllLines(paths.filter(RoundCsvRecorderTest::detail).findFirst().orElseThrow());
            assertEquals(5,lines.size());
            var header=List.of(lines.get(0).split(",",-1));
            for (var line:lines.subList(1,lines.size())) {
                String[] cells=line.split(",",-1);
                assertEquals(header.size(),cells.length);
                assertEquals("RUN-1",cells[4]);
                assertEquals("CONFIRMED_STOP",cells[header.indexOf("轴1_速度来源")]);
            }
            assertTrue(lines.get(1).contains("开轮前底部"));
            assertTrue(lines.get(3).contains("已绑定连续底部段"));
        }
    }

    @Test void terminalSignalsAndChangesOfReferenceInterruptSteadyCsvSampling() throws Exception {
        var recorder=new RoundCsvRecorder(dir.toString(),"plc-001",true);
        for (int n=1;n<=25;n++) {
            var input=sample(n,"");
            var points=new ArrayList<>(input.points());
            var complete=n<22 ? BigDecimal.ZERO : BigDecimal.ONE;
            points.add(new PlcDeviceSnapshotBo.Point("M204","cycleCompleted",1,null,null,null,"",BigDecimal.ONE,
                    complete,true,complete,input.sampledAt()));
            var raw=new PlcDeviceSnapshotBo(input.deviceId(),true,n,input.sampledAt(),points,true,at,acq);
            var engineering=new TestDeviceConverter().toRealtime(raw,null);
            int reference=n<18 ? 1 : 2;
            var evidence=new com.company.project.domain.bo.telemetry.RoundFrameEvidence("V5","STOP",reference,
                    400,false,BigDecimal.TEN,List.of());
            recorder.recordFrame("RUN-1",at,raw,engineering,true,reference,BigDecimal.ONE,evidence,
                    RoundCsvRecorder.Parked.RETURNED);
        }
        recorder.finishStop("plc-001");
        recorder.finishStop("plc-001");
        try(var paths=Files.walk(dir)) {
            var lines=Files.readAllLines(paths.filter(RoundCsvRecorderTest::detail).findFirst().orElseThrow());
            // 不再按 5 秒重复落盘。切换参考、完成反馈、正常关闭都保留边界。
            assertEquals(List.of(1,17,18,21,22,25),
                    lines.stream().skip(1).map(s->Integer.parseInt(s.split(",",2)[0])).toList());
        }
    }

    @Test void directionsWordsAgeAndSwitchSurviveRestart() throws Exception {
        var recorder=new RoundCsvRecorder(dir.toString(),"",true);
        assertFalse(recorder.enabled("plc-001"));
        recorder.setEnabled("plc-001",true);
        var points=new ArrayList<PlcReadSnapshotDto.PointValue>();
        for(var entry:Map.of("M610",1,"D121",65534,"D122",65535,"D130",65535,"D503",42).entrySet()) {
            BigDecimal v=BigDecimal.valueOf(entry.getValue());
            points.add(new PlcReadSnapshotDto.PointValue(entry.getKey(),"roundDiagnostic",1,null,null,null,"",BigDecimal.ONE,v,true,v,at));
        }
        for (int address : List.of(4,300,301,302,303,100)) {
            var value=BigDecimal.valueOf(address%2);
            points.add(new PlcReadSnapshotDto.PointValue("M"+address,"roundDiagnostic",1,null,null,null,
                    "",BigDecimal.ONE,value,true,value,at));
        }
        recorder.observe(new PlcReadSnapshotDto("plc-001",true,1,at,points,false,null,acq));
        append(recorder,1,"winchUp");
        append(recorder,2,"none");
        append(recorder,3,"winchDown");
        append(recorder,11,"winchDown");
        Path file;
        try(var tree=Files.walk(dir)) {file=tree.filter(RoundCsvRecorderTest::detail).findFirst().orElseThrow();}
        var lines=Files.readAllLines(file);
        assertEquals(5,lines.size(), "轮内停稳和下行批次均追加到本轮文件");
        assertEquals(file.toAbsolutePath().normalize().getParent().getParent().toString(), recorder.status("plc-001").directory());
        var header=Arrays.asList(lines.get(0).split(","));
        assertEquals(header.size(),new HashSet<>(header).size());
        assertEquals(310,header.size());
        assertEquals("格式版本",header.get(236));
        assertEquals("6",lines.get(1).split(",",-1)[236]);
        var data=lines.get(1).split(",",-1);
        assertEquals(header.size(),data.length);
        assertEquals(List.of("自动运行许可（M4）","最大拉力超过阈值（M300）","最小拉力低于阈值（M301）",
                "拉力过大停止（M302）","拉力过小停止（M303）","同步受控（M100）"),header.subList(304,310));
        assertEquals(List.of("0","0","1","0","1","0"),Arrays.asList(data).subList(304,310));
        assertTrue(Arrays.stream(lines.get(4).split(",",-1)).skip(304).allMatch(String::isEmpty));
        assertEquals("UP",data[header.indexOf("轴1_方向（M402/M403）")]);
        assertEquals("STOP",lines.get(2).split(",",-1)[header.indexOf("轴1_方向（M402/M403）")]);
        assertEquals("DOWN",lines.get(3).split(",",-1)[header.indexOf("轴1_方向（M402/M403）")]);
        assertEquals("-2",data[header.indexOf("轴1_目标位置_D121-D122")]);
        assertEquals("65534",data[header.indexOf("轴1_目标位置原字_D121")]);
        assertEquals("65535",data[header.indexOf("轴1_目标位置原字_D122")]);
        assertEquals("-1",data[header.indexOf("轴1_实际转矩反馈_D130")]);
        assertEquals("65535",data[header.indexOf("轴1_实际转矩反馈原字_D130")]);
        assertEquals("1",data[header.indexOf("轴1_状态反馈有效_M610")]);
        assertEquals("42",data[header.indexOf("轴4_轴错误编号_D503")]);
        assertEquals("",lines.get(4).split(",",-1)[header.indexOf("轴1_状态反馈有效_M610")]);
        Files.writeString(file,"unfinished",StandardOpenOption.APPEND);
        byte[] originalWithTail=Files.readAllBytes(file);
        var restarted=new RoundCsvRecorder(dir.toString(),"",true);
        append(restarted,11,"winchDown");
        assertEquals(lines,Files.readAllLines(file));
        try(var files=Files.list(file.getParent())) {
            var backup=files.filter(p->p.toString().endsWith(".bak")).findFirst().orElseThrow();
            assertArrayEquals(originalWithTail,Files.readAllBytes(backup));
        }
        restarted.setEnabled("plc-001",false);
        append(restarted,12,"winchDown");
        assertFalse(new RoundCsvRecorder(dir.toString(),"",true).enabled("plc-001"));
        assertEquals(lines,Files.readAllLines(file));
        var mapped=RoundDiagnosticPoints.readPoints();
        assertEquals(146,mapped.size());
        assertTrue(mapped.stream().allMatch(p->p.getFunctionCode()==1 || p.getFunctionCode()==3));
    }
    @Test void extendedRowsIdentifyActualGroupsAndTopWaitWithoutInventingMissingValues() throws Exception {
        var recorder=new RoundCsvRecorder(dir.toString(),"plc-001",true);
        var points=new ArrayList<>(sample(1,"winchUp").points());
        var seven=BigDecimal.valueOf(7);
        points.add(new PlcDeviceSnapshotBo.Point("D201","systemState",1,null,null,null,"",BigDecimal.ONE,seven,true,seven));
        var acquisition=new PlcAcquisition(PlcAcquisition.Group.RUNTIME,"session",1L,null,
                Set.of(PlcReadGroup.RUN_STATE,PlcReadGroup.HEIGHT_SPEED),null,42L);
        var raw=new PlcDeviceSnapshotBo("plc-001",true,1,at.plusSeconds(1),points,true,at,acquisition);
        recorder.record("RUN-1",at,raw,new TestDeviceConverter().toRealtime(raw,null));
        try(var tree=Files.walk(dir)) {
            var rows=Files.readAllLines(tree.filter(RoundCsvRecorderTest::detail).findFirst().orElseThrow());
            var header=Arrays.asList(rows.get(0).split(","));
            var data=rows.get(1).split(",",-1);
            assertEquals("HEIGHT_SPEED+RUN_STATE",data[header.indexOf("采集组")]);
            assertEquals("42",data[header.indexOf("映射版本")]);
            assertEquals("7",data[header.indexOf("D201")]);
            assertEquals("",data[header.indexOf("D200")]);
            assertEquals("",data[header.indexOf("代表高度(m)")]);
            assertEquals("0",data[header.indexOf("轴4_编码器读数有效")]);
        }
    }

    private static String legacyRow(String line,int width) {
        String[] cells=Arrays.copyOf(line.replaceAll("（[DM][0-9DM/-]+）","").split(",",-1),width);
        if (!cells[0].contains("采集序号")) {
            cells[2]=cells[2].replace(" 北京时间","");
            if (width>=264) cells[236]=width==264?"2":width==268?"3":"4";
        }
        return String.join(",",cells);
    }

    @Test void v5FileKeepsItsPointLabelsTimeAndWidthOnResume() throws Exception {
        append(new RoundCsvRecorder(dir.toString(),"plc-001",true),1,"winchUp");
        Path file;
        try(var files=Files.walk(dir)){file=files.filter(RoundCsvRecorderTest::detail).findFirst().orElseThrow();}
        Files.write(file,Files.readAllLines(file).stream().map(line->{
            var cells=Arrays.copyOf(line.split(",",-1),304);
            if (!cells[0].contains("采集序号")) cells[236]="5";
            return String.join(",",cells);
        }).toList());
        append(new RoundCsvRecorder(dir.toString(),"plc-001",true),2,"winchDown");
        var last=Files.readAllLines(file).get(2).split(",",-1);
        assertEquals(304,last.length);
        assertEquals("5",last[236]);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints={236,264,268,304})
    void legacyFileKeepsItsColumnsAndUnknownHeaderIsNeverModified(int width) throws Exception {
        var first=new RoundCsvRecorder(dir.toString(),"plc-001",true);
        append(first,1,"winchUp");
        Path f;
        try(var files=Files.walk(dir)){f=files.filter(RoundCsvRecorderTest::detail).findFirst().orElseThrow();}
        var old=Files.readAllLines(f).stream().map(line->legacyRow(line,width)).toList();
        Files.write(f,old);
        byte[] before=Files.readAllBytes(f);
        append(new RoundCsvRecorder(dir.toString(),"plc-001",true),2,"winchUp");
        assertArrayEquals(before,Arrays.copyOf(Files.readAllBytes(f),before.length));
        var rows=Files.readAllLines(f);
        assertEquals(3,rows.size());
        assertEquals(width,rows.get(2).split(",",-1).length);
        if (width>=264) assertEquals(old.get(1).split(",",-1)[236],rows.get(2).split(",",-1)[236]);
        Files.writeString(f,"unknown header");
        var next=new RoundCsvRecorder(dir.toString(),"plc-001",true);
        append(next,3,"winchDown");
        assertEquals("unknown header",Files.readString(f));
        assertNotNull(next.status("plc-001").error());
    }

    @Test void enablingDoesNotGeneratePastRoundsOrStartAnExistingRoundHalfway() throws Exception {
        var recorder=new RoundCsvRecorder(dir.toString(),"",true);
        recorder.setEnabled("plc-001",true);
        var raw=sample(2,"winchDown");
        var sample=new TestDeviceConverter().toRealtime(raw,null);
        recorder.record("old-round",Instant.EPOCH,raw,sample);
        var archived=new PlcDeviceSnapshotBo("plc-001",true,1,Instant.EPOCH,raw.points(),true,Instant.EPOCH,acq);
        recorder.record("archive",Instant.EPOCH,archived,sample);
        try(var paths=Files.walk(dir)) {assertFalse(paths.anyMatch(p->p.toString().endsWith(".csv")));}
        append(recorder,3,"winchUp");
        try(var paths=Files.walk(dir)) {assertEquals(1,paths.filter(RoundCsvRecorderTest::detail).count());}
    }
}
