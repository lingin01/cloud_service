package com.company.project.service.diagnostics;

import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;

/** 每个来源只保留当前连续底部段的文件路径。按 4096 帧分卷，开轮时流式拼接。 */
final class BottomCsvBuffer {
    static final String PLACEHOLDER="__PENDING_RUN__";
    private final List<Path> parts=new ArrayList<>();
    private PlcDeviceSnapshotBo last;
    private int count;

    private boolean continuous(PlcDeviceSnapshotBo raw) {
        if (last==null) return false;
        var a=last.acquisition();
        var b=raw.acquisition();
        return raw.online() && raw.sequence()>last.sequence() && raw.sampledAt().isAfter(last.sampledAt())
                && Duration.between(last.sampledAt(),raw.sampledAt()).compareTo(Duration.ofSeconds(5))<=0
                && raw.deviceId().equals(last.deviceId()) && a.sessionId()!=null && a.sessionId().equals(b.sessionId())
                && Objects.equals(a.mappingVersion(),b.mappingVersion()) && Objects.equals(a.policyVersion(),b.policyVersion());
    }

    // 每次实际观测都更新连续性。相隔很久的两行可能只是同一段停车的首尾。
    boolean observe(PlcDeviceSnapshotBo raw, EndpointCsvSampler stops) throws IOException {
        if (last!=null && Objects.equals(last.acquisition().sessionId(),raw.acquisition().sessionId())
                && raw.sequence()<=last.sequence()) return false;
        if (!continuous(raw)) {
            stops.finish();
            clear();
        }
        last=raw;
        return true;
    }

    void append(Path directory,String row) throws IOException {
        if (count%4096==0) {
            Files.createDirectories(directory);
            parts.add(Files.createTempFile(directory,"bottom-",".part"));
        }
        Files.writeString(parts.get(parts.size()-1),row,StandardCharsets.UTF_8,StandardOpenOption.APPEND);
        count++;
    }

    boolean bind(Path file,String header,String run,PlcDeviceSnapshotBo raw) throws IOException {
        if (Files.exists(file) || !continuous(raw)) return false;
        var temp=Files.createTempFile(file.getParent(),"round-",".tmp");
        try {
            try (var out=Files.newBufferedWriter(temp,StandardCharsets.UTF_8)) {
                out.write("\ufeff"+header+"\r\n");
                for (var part:parts) try (var in=Files.newBufferedReader(part,StandardCharsets.UTF_8)) {
                    String line;
                    while ((line=in.readLine())!=null) {
                        out.write(line.replace(","+PLACEHOLDER+",",","+run+","));
                        out.write("\r\n");
                    }
                }
            }
            Files.move(temp,file,StandardCopyOption.ATOMIC_MOVE);
            return true;
        } finally { Files.deleteIfExists(temp); }
    }

    void clear() throws IOException {
        for (var part:parts) Files.deleteIfExists(part);
        parts.clear();
        last=null;
        count=0;
    }
}
