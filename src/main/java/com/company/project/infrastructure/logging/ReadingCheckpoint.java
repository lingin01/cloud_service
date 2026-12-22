package com.company.project.infrastructure.logging;

import com.company.project.info.thread.core.BackgroundWorkerRegistrar;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import java.nio.file.*;
import java.time.*;

/** 故障影响仅限阅读副本。存盘在独立周期任务执行，不由采集线程等待磁盘。 */
@Component
@ConditionalOnProperty(prefix="cleaning.history",name="runtime-enabled",havingValue="true")
final class ReadingCheckpoint {
    private static final String TASK="maintenance-reading-checkpoint";
    private final BackgroundWorkerRegistrar workers;
    private final Path file;
    private final ObjectMapper mapper=new ObjectMapper();
    private final Path backup;
    private final RunReading reading;
    private long saved;
    private long lastSave;
    private boolean failed,trustPrimary;
    @org.springframework.beans.factory.annotation.Autowired
    ReadingCheckpoint(BackgroundWorkerRegistrar workers,@Value("${SMARTWASH_LOG_DIR:./logs}") String logs){
        this(workers,Path.of(logs),RunReading.LIVE);
    }
    ReadingCheckpoint(BackgroundWorkerRegistrar workers,Path logs,RunReading reading){
        this.workers=workers;
        this.reading=reading;
        file=logs.resolve("运行进度").resolve("现场小结.json");
        backup=file.resolveSibling("现场小结.上次.json");
    }
    @PostConstruct void start(){
        load();
        if(!workers.registerDedicatedPeriodic(TASK,this::tick,Duration.ofSeconds(1)))
            MaintenanceLog.SYSTEM.warn("现场小结进度任务未登记，重启后须核对技术资料");
    }
    void load(){
        for(Path path:java.util.List.of(file,backup)){
            try{
                if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))continue;
                var restored=mapper.readValue(path.toFile(),RunReading.State.class);
                synchronized(reading){
                    if(reading.revision!=0){
                        MaintenanceLog.SYSTEM.warn("现场小结启动时已有新事件，旧进度未覆盖当前记录，请核对技术资料");
                        return;
                    }
                    reading.restore(restored);
                }
                trustPrimary=path.equals(file);
                if(!trustPrimary)MaintenanceLog.SYSTEM.warn("已使用上次现场小结进度，最近记录可能不完整，请核对技术资料");
                return;
            }catch(Exception invalid){
                MaintenanceLog.SYSTEM.warn("现场小结进度不可读，记录可能不完整，请核对技术资料");
            }
        }
    }
    // 每秒只核对内存版本。重要边界尽早落盘，普通累计仍最多每五秒一次。
    synchronized void tick(){
        synchronized(reading){
            if(reading.urgent<=saved && System.nanoTime()-lastSave<Duration.ofSeconds(5).toNanos())return;
        }
        save();
    }
    synchronized void save(){
        try{
            // 仅把小结和集合快照留在锁内。大集合的编码及文件操作均在锁外。
            long revision;
            RunReading.State copy;
            synchronized(reading){
                reading.flushHours(Instant.now());
                lastSave=System.nanoTime();
                if(reading.revision==saved)return;
                revision=reading.revision;
                var state=reading.state;
                copy=new RunReading.State();
                state.rounds.forEach((k,v)->copy.rounds.put(k,v.copy()));
                copy.current.putAll(state.current);
                state.offline.forEach((s,v)->copy.offline.put(s,new java.util.TreeMap<>(v)));
                copy.stages.addAll(state.stages);
                copy.done.putAll(state.done);
                copy.recovered.addAll(state.recovered);
            }
            byte[] bytes=mapper.writeValueAsBytes(copy);
            Files.createDirectories(file.getParent());
            var tmp=Files.createTempFile(file.getParent(),"reading-",".tmp");
            try{
                try(var out=java.nio.channels.FileChannel.open(tmp,StandardOpenOption.WRITE)){
                    var buffer=java.nio.ByteBuffer.wrap(bytes);
                    while(buffer.hasRemaining())out.write(buffer);
                    out.force(true);
                }
                if(trustPrimary&&Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)){
                    Files.move(file,backup,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
                    trustPrimary=false;
                }
                Files.move(tmp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
                trustPrimary=true;
                if(java.io.File.separatorChar=='/'){
                    try(var directory=java.nio.channels.FileChannel.open(file.getParent(),StandardOpenOption.READ)){
                        directory.force(true);
                    }
                }
            }finally{Files.deleteIfExists(tmp);}
            saved=revision;
            if(failed)MaintenanceLog.SYSTEM.info("现场小结进度恢复写入，缺口仍须复核");
            failed=false;
        }catch(Exception error){
            if(!failed)MaintenanceLog.SYSTEM.warn("现场小结进度写入失败，将重试。原因 {}",error.getClass().getSimpleName());
            failed=true;
        }
    }
    @PreDestroy void stop(){workers.unregister(TASK);save();}
}
