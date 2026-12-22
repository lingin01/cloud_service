package com.company.project.presentation.plc;

import com.company.project.config.PlcAccessProperties;
import com.company.project.dto.plc.PlcReadSnapshotDto;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;

/** 可选只读观测：记录主Application实际处理的原始批次，不另开TCP读取。 */
@Component
public final class PlcSnapshotJournal {
    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    private final PlcAccessProperties properties;
    private final ObjectMapper mapper;
    private final String process=UUID.randomUUID().toString();
    private final Map<String,Long> last=new HashMap<>();
    public PlcSnapshotJournal(PlcAccessProperties properties,ObjectMapper mapper){this.properties=properties;this.mapper=mapper;}
    /** 按采集的北京时间归档，各进程独立追加，按设备序号避免同批观测重复写出。 */
    public synchronized void record(PlcReadSnapshotDto snapshot) {
        String key = snapshot.deviceId() + "/" + snapshot.acquisition().group();
        String directory=properties.getEvidenceDirectory();
        if(directory==null||directory.isBlank()||snapshot.sequence()<=last.getOrDefault(key,Long.MIN_VALUE))return;
        try {
            Path root=Path.of(directory).toAbsolutePath().normalize();Files.createDirectories(root);
            String line=mapper.writeValueAsString(Map.of("processId",process,"snapshot",snapshot))+"\n";
            var day = LocalDate.ofInstant(snapshot.sampledAt() == null ? Instant.now() : snapshot.sampledAt(), BEIJING);
            Files.writeString(root.resolve("application-raw-"+day+"-"+process+".jsonl"),line,StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,StandardOpenOption.APPEND);
            last.put(key,snapshot.sequence());
        } catch(java.io.IOException failure) {
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("原码观测记录失败；本批业务处理不因此改写，证据不完整",failure);
        }
    }
}
