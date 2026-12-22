package com.company.project.service.cleaning;

import com.company.project.info.thread.core.BackgroundWorkerRegistrar;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.*;
import java.util.regex.Pattern;

/** 只读容量预览。已分发不等于已提交或已备份，候选量不能直接作为删除清单。 */
@Component
@ConditionalOnProperty(prefix="cleaning.history",name="runtime-enabled",havingValue="true")
final class StoragePreview {
    private static final String TASK="cleaning-storage-preview";
    private static final Pattern BLOCK=Pattern.compile("([0-9]{19})-([0-9]{19})[.]json");
    private static final Pattern EXPORT=Pattern.compile("EXP-[0-9a-f-]{36}[.](xlsx|csv|zip)");
    private final Path history,exports;
    private final BackgroundWorkerRegistrar workers;
    private final ObjectMapper mapper;
    @Value("${cleaning.plc.history-spool-enabled:false}")
    private boolean spoolEnabled;
    @Value("${cleaning.plc.enabled:false}")
    private boolean plcEnabled;
    StoragePreview(BackgroundWorkerRegistrar workers,ObjectMapper mapper,
            @Value("${cleaning.plc.history-directory:${cleaning.history.spool-directory:var/history-inbox}/plc-ordered}") String history,
            @Value("${cleaning.exports.directory:var/exports}") String exports) {
        this.workers=workers;this.mapper=mapper;this.history=Path.of(history);this.exports=Path.of(exports);
    }
    @PostConstruct void start() {
        if (!workers.registerDedicatedDaily(TASK,this::report,LocalTime.of(3,25),ZoneId.of("Asia/Shanghai")))
            throw new IllegalStateException("容量预览任务重复");
    }
    @PreDestroy void stop() { workers.unregister(TASK); }
    record Counts(long files,long bytes,long reviewFiles,long reviewBytes,long usableBytes) {}
    Counts scan(Path dir,boolean ordered,Instant now) throws IOException {
        long count=0,size=0,review=0,bytes=0,through=-1;
        if (!Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS)) return new Counts(0,0,0,0,-1);
        var marker=dir.resolve("dispatch.json");
        if (ordered && Files.isRegularFile(marker,LinkOption.NOFOLLOW_LINKS)) {
            var state=mapper.readTree(marker.toFile());
            if (state.path("version").asInt()==1 && !state.hasNonNull("inFlight") && !state.hasNonNull("started"))
                through=state.path("delivered").asLong(-1);
        }
        Instant cutoff=now.minus(Duration.ofDays(30));
        try(var files=Files.newDirectoryStream(dir)) {
            for (var path:files) {
                if (Thread.currentThread().isInterrupted()) throw new IOException("容量扫描中止");
                BasicFileAttributes attr;
                try { attr=Files.readAttributes(path,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS); }
                catch(NoSuchFileException moved) { continue; }
                if (!attr.isRegularFile()) continue;
                count++;size+=attr.size();
                String name=path.getFileName().toString();
                if (!attr.lastModifiedTime().toInstant().isBefore(cutoff)) continue;
                if (ordered) {
                    var m=BLOCK.matcher(name);
                    if (!m.matches()) continue;
                    long first,end;
                    try { first=Long.parseLong(m.group(1));end=Long.parseLong(m.group(2)); }
                    catch(NumberFormatException invalid) { continue; }
                    if (first<=0 || end<first || end>through) continue;
                } else if (!EXPORT.matcher(name).matches()) continue;
                if (!Files.notExists(dir.resolve(name+".keep"),LinkOption.NOFOLLOW_LINKS)) continue;
                review++;bytes+=attr.size();
            }
        }
        return new Counts(count,size,review,bytes,Files.getFileStore(dir).getUsableSpace());
    }
    void report() {
        var log=LoggerFactory.getLogger(StoragePreview.class);
        for (boolean ordered:new boolean[]{true,false}) {
            // The spool owner already scans this directory and reports its own confirmation-based policy.
            if(ordered && spoolEnabled && plcEnabled)continue;
            var dir=ordered?history:exports;
            try {
                var c=scan(dir,ordered,Instant.now());
                log.info("容量预览 {} 文件数={} 总字节={} 超过30天待核对文件数={} 待核对字节={} 卷可用字节={} 删除数=0",
                        dir,c.files(),c.bytes(),c.reviewFiles(),c.reviewBytes(),c.usableBytes());
            } catch(IOException|RuntimeException ex) { log.warn("容量预览失败 {}",dir,ex); }
        }
    }
}
