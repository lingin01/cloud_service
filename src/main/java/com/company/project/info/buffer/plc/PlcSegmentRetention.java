package com.company.project.info.buffer.plc;

import com.company.project.info.thread.core.BackgroundWorkerRegistrar;
import com.company.project.domain.bo.plc.ArchiveSettlement;
import org.springframework.beans.factory.annotation.Autowired;
import com.company.project.infrastructure.logging.MaintenanceLog;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import static com.company.project.info.buffer.plc.PlcSegmentArchive.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Runs outside the acquisition, spool, and dispatch workers. Dispatch is not evidence of database commit. */
@Component
@ConditionalOnProperty(prefix="cleaning.plc",name={"enabled","history-spool-enabled"},havingValue="true")
final class PlcSegmentRetention {
    private static final String TASK="plc-segment-retention";
    enum Mode { OFF, PREVIEW, ARCHIVE }
    record Mark(long observedMs,long delivered) {}
    record Report(long through,long files,long bytes,long eligible,long removed,long packedBytes) {}
    record Inventory(long files,long bytes,long expired,long expiredBytes,long held,long unverified) {}
    private static final class Batch {
        final List<Part> parts=new ArrayList<>();
        long bytes;
    }
    private final PlcHistorySpool spool;
    private final BackgroundWorkerRegistrar workers;
    private final ObjectMapper mapper;
    private final Path root;
    private final PlcSegmentArchive archive;
    private final PlcArchiveClearance clearance;
    @Autowired(required=false) List<ArchiveSettlement> checks=List.of();
    @Value("${cleaning.plc.segment-retention.purge-enabled:true}") boolean purgeEnabled=true;
    private Instant nextEvidenceNotice=Instant.MIN;
    private final Mode mode;
    private final int hours,days;
    private volatile boolean stopping;
    private Instant nextArchive=Instant.MIN,nextReview=Instant.MIN;
    private Instant lastDiskNotice=Instant.MIN;
    private long lastFree=-1;
    private Instant lastSpaceAt;

    PlcSegmentRetention(PlcHistorySpool spool,BackgroundWorkerRegistrar workers,ObjectMapper mapper,
            @Value("${cleaning.plc.segment-retention.mode:ARCHIVE}") String mode,
            @Value("${cleaning.plc.segment-retention.hours:2}") int hours,
            @Value("${cleaning.plc.segment-retention.days:7}") int days){
        this.spool=spool;this.workers=workers;this.mapper=mapper;
        this.mode=Mode.valueOf(mode.trim().toUpperCase(Locale.ROOT));
        if(hours<1 || hours>8760 || days<1 || days>3650)throw new IllegalArgumentException("PLC 分段保留周期超出范围");
        this.hours=hours;this.days=days;
        root=spool.directory().resolveSibling(spool.directory().getFileName()+"-archive");
        if(this.mode==Mode.ARCHIVE){spool.handled.enable();spool.trackBusiness=true;}
        archive=new PlcSegmentArchive(spool,mapper,root,this::active);
        clearance=new PlcArchiveClearance(spool,mapper,archive,this::active);
    }
    @Value("${cleaning.history.detail-evidence-directory:var/history-inbox/force-detail-evidence}")
    void travelDirectory(String path){clearance.travelDirectory=Path.of(path).toAbsolutePath().normalize();}
    @PostConstruct void start(){
        if(mode!=Mode.OFF && !workers.registerDedicatedPeriodic(TASK,this::tick,Duration.ofMinutes(1)))
            throw new IllegalStateException("Duplicate "+TASK);
    }
    @PreDestroy void stop(){
        stopping=true;
        if(mode!=Mode.OFF)workers.unregister(TASK);
        synchronized(this){ /* Let an interrupted archive leave its receipt before releasing owner.lock. */ }
    }
    private boolean active(){return !stopping && !Thread.currentThread().isInterrupted();}
    private synchronized void tick(){
        if(!active())return;
        Instant now=Instant.now();
        try {
            if(!now.isBefore(lastDiskNotice.plusSeconds(300))){
                disk(now);lastDiskNotice=now;
            }
            if(mode==Mode.ARCHIVE){
                try {
                    String reason=certify(now);
                    if(reason!=null && !now.isBefore(nextEvidenceNotice)){
                        MaintenanceLog.PIPE.info("PLC 归档等待业务核对，{}",reason);
                        nextEvidenceNotice=now.plusSeconds(3600);
                    }
                } catch(IOException|RuntimeException e){
                    if(!now.isBefore(nextEvidenceNotice)){
                        MaintenanceLog.PIPE.warn("PLC 业务核对暂停，保留压缩包，{}",e.toString());
                        nextEvidenceNotice=now.plusSeconds(300);
                    }
                }
            }
            if(!now.isBefore(nextReview)){
                try {
                    review(now);
                    var next=now.atZone(BJ).toLocalDate().atTime(3,45).atZone(BJ);
                    nextReview=(next.toInstant().isAfter(now)?next:next.plusDays(1)).toInstant();
                } catch(IOException|RuntimeException failure){
                    nextReview=now.plusSeconds(300);
                    MaintenanceLog.PIPE.warn("PLC 到期核对未完成，稍后重试，{}",failure.toString());
                }
            }
            if(!now.isBefore(nextArchive)){
                Report r=run(now);
                MaintenanceLog.PIPE.info("PLC 原始队列{}，确认后保留 {} 小时，本次可处理至序号 {}，扫描 {} 段、{} 字节，符合条件 {} 段，已校验并移除散文件 {} 个，新归档 {} 字节",
                        mode==Mode.ARCHIVE?"归档":"预览",hours,r.through,r.files,r.bytes,r.eligible,r.removed,r.packedBytes);
                Instant next=now.truncatedTo(ChronoUnit.HOURS).plusSeconds(600);
                nextArchive=next.isAfter(now)?next:next.plusSeconds(3600);
            }
        } catch(IOException|RuntimeException failure){
            nextArchive=now.plusSeconds(300);
            MaintenanceLog.PIPE.warn("PLC 分段维护暂停，未核实的原件保留，下次重试。原因 {}",failure.toString());
            MaintenanceLog.SYSTEM.warn("PLC 分段维护未完成，详见采集与入库日志");
        }
    }
    private void disk(Instant now)throws IOException{
        long free=Files.getFileStore(spool.directory()).getUsableSpace();
        long margin=free-spool.reserveBytes();
        if(margin<1024L*1024*1024)MaintenanceLog.PIPE.warn("PLC 队列磁盘接近采集预留线，可用 {} 字节，预留 {} 字节",free,spool.reserveBytes());
        if(lastSpaceAt!=null && lastFree>free){
            long seconds=Duration.between(lastSpaceAt,now).toSeconds();
            double hoursLeft=margin/(double)(lastFree-free)*seconds/3600;
            if(seconds>=300 && hoursLeft<72)MaintenanceLog.PIPE.warn("按最近 {} 秒整盘净增长估算，约 {} 小时触及采集预留线，可用 {} 字节，请核对持续增长和积压",
                    seconds,Math.max(0,(long)hoursLeft),free);
        }
        lastFree=free;lastSpaceAt=now;
    }
    // Record only observed acknowledgements. Age never derives solely from a segment's write time.
    long boundary(Instant now,long delivered)throws IOException{
        if(delivered<=0)return 0;
        directory(root);
        Path file=root.resolve("confirmed.json");
        var marks=new ArrayList<Mark>();
        if(!Files.notExists(file,NOFOLLOW_LINKS)){
            if(!Files.isRegularFile(file,NOFOLLOW_LINKS))throw new IOException("确认记录不是普通文件");
            marks.addAll(Arrays.asList(mapper.readValue(file.toFile(),Mark[].class)));
        }
        long previous=0,at=0,through=0;
        long cutoff=now.minus(Duration.ofHours(hours)).toEpochMilli();
        for(Mark mark:marks){
            if(mark.observedMs<=at || mark.observedMs>now.toEpochMilli() || mark.delivered<previous || mark.delivered>delivered)
                throw new IOException("确认进度或时间倒退，保留原件");
            if(mark.observedMs<=cutoff)through=mark.delivered;
            previous=mark.delivered;at=mark.observedMs;
        }
        if(previous<delivered)marks.add(new Mark(now.toEpochMilli(),delivered));
        while(marks.size()>1 && marks.get(1).observedMs<=cutoff)marks.remove(0);
        publish(file,mapper.writeValueAsBytes(marks));
        return through;
    }
    synchronized Report run(Instant now)throws IOException{
        if(mode==Mode.OFF)return new Report(0,0,0,0,0,0);
        if(!active() || !spool.maintenanceReady())throw new IOException("队列繁忙、落盘受阻或上次分发结果待核对");
        long delivered=spool.confirmedThrough(),through=boundary(now,delivered);
        Instant cutoff=now.minus(Duration.ofHours(hours));
        long files=0,bytes=0,eligible=0,removed=0,packed=0;
        if(mode==Mode.ARCHIVE && (!Files.notExists(root.resolve(".keep"),NOFOLLOW_LINKS)
                || !Files.notExists(spool.directory().resolve(".keep"),NOFOLLOW_LINKS)
                || !Files.notExists(root.resolve(now.atZone(BJ).toLocalDate().toString()).resolve(".keep"),NOFOLLOW_LINKS)))
            throw new IOException("目录已标记保留");
        if(mode==Mode.ARCHIVE && through>0){
            Result resumed=archive.resume(through,now);
            if(resumed!=null){
                clearance.packed(resumed);
                removed+=resumed.removed();packed+=resumed.bytes();
                MaintenanceLog.PIPE.info("继续核对上次归档 {}，移除散文件 {} 个",resumed.file(),resumed.removed());
            }
        }
        // Mixed directory order must not produce one tiny archive per switch between old and tracked data.
        var tracked=new Batch();
        var legacy=new Batch();
        try(var stream=Files.newDirectoryStream(spool.directory(),"*.json")){
            for(Path p:stream){
                if(!active() || !spool.maintenanceReady())throw new IOException("队列繁忙或维护停止");
                if(!PlcHistorySpool.FILE.matcher(p.getFileName().toString()).matches())continue;
                var attr=Files.readAttributes(p,BasicFileAttributes.class,NOFOLLOW_LINKS);
                if(!attr.isRegularFile())continue;
                files++;bytes+=attr.size();
                Part part=part(p,attr.size());
                // Keep the newest segment as a witness. Never split a partially delivered block.
                if(part==null || part.last()>through || part.last()>=delivered || attr.lastModifiedTime().toInstant().isAfter(cutoff)
                        || held(p))continue;
                if(part.size()>MAX_BYTES){
                    MaintenanceLog.PIPE.warn("分段超过单包上限，保留原件 {}",p.getFileName());continue;
                }
                eligible++;
                if(mode==Mode.PREVIEW)continue;
                Batch batch=spool.handled.observed(part)?tracked:legacy;
                if(batch.parts.size()>=MAX_FILES || batch.bytes+part.size()>MAX_BYTES){
                    Result r=pack(batch.parts,now,through);
                    removed+=r.removed();packed+=r.bytes();
                    batch.parts.clear();batch.bytes=0;
                    try {Thread.sleep(100);}catch(InterruptedException stop){
                        Thread.currentThread().interrupt();throw new IOException("维护停止",stop);
                    }
                }
                batch.parts.add(part);batch.bytes+=part.size();
            }
        }
        for(var batch:List.of(tracked,legacy))if(!batch.parts.isEmpty()){
            Result r=pack(batch.parts,now,through);removed+=r.removed();packed+=r.bytes();
        }
        return new Report(through,files,bytes,eligible,removed,packed);
    }
    private Result pack(List<Part> batch,Instant now,long through)throws IOException{
        Result r=archive.pack(batch,now,through);
        clearance.packed(r);
        MaintenanceLog.PIPE.info("PLC 分段归档校验通过 {}，移除散文件 {} 个，压缩后 {} 字节",r.file(),r.removed(),r.bytes());
        return r;
    }

    String certify(Instant now)throws IOException{return clearance.certify(now,checks);}
    Inventory inventory(Instant now)throws IOException{return inspect(now,false);}
    synchronized Inventory review(Instant now)throws IOException{return inspect(now,true);}
    private Inventory inspect(Instant now,boolean report)throws IOException{
        long files=0,bytes=0,expired=0,expiredBytes=0,held=0,unknown=0,deleted=0,released=0;
        if(mode==Mode.OFF || Files.notExists(root,NOFOLLOW_LINKS))return new Inventory(0,0,0,0,0,0);
        if(!Files.isDirectory(root,NOFOLLOW_LINKS))throw new IOException("归档目录异常");
        boolean purge=report && mode==Mode.ARCHIVE && purgeEnabled;
        long cutoff=now.minus(Duration.ofDays(days)).toEpochMilli();
        Map<String,Long> reasons=new LinkedHashMap<>();
        try(var dirs=Files.newDirectoryStream(root)){
            for(Path dir:dirs){
                if(!Files.isDirectory(dir,NOFOLLOW_LINKS) || !dir.getFileName().toString().matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"))continue;
                try(var bundles=Files.newDirectoryStream(dir,"*.tar.gz")){
                    for(Path file:bundles){
                        if(!active())throw new IOException("维护停止");
                        if(!Files.isRegularFile(file,NOFOLLOW_LINKS))continue;
                        long size=Files.size(file);files++;bytes+=size;
                        if(protectedPack(file)){held++;continue;}
                        try {
                            var r=clearance.receipt(file);
                            long verified=attributes(PlcArchiveClearance.side(file,".verified.json")).lastModifiedTime().toMillis();
                            if(Math.max(verified,r.completedMs())>cutoff)continue;
                            expired++;expiredBytes+=size;
                            if(!purge)continue;
                            var decision=clearance.review(file,now,cutoff,checks);
                            if(decision.deleted()){deleted++;released+=size;}
                            else{
                                reasons.merge(decision.reason(),1L,Long::sum);
                                MaintenanceLog.PIPE.info("PLC 到期包保留 {}，{}",file,decision.reason());
                            }
                        }catch(IOException|RuntimeException failure){
                            unknown++;
                            if(report)MaintenanceLog.PIPE.warn("PLC 归档核对异常，请核查文件及凭据 {}，{}",file,failure.toString());
                        }
                    }
                }
            }
        }
        if(report){
            MaintenanceLog.PIPE.info("PLC 原始队列盘点，扫描 {} 包、{} 字节，满 {} 天且无包级保留标记 {} 包、{} 字节，标记保留 {} 包，核对异常 {} 包，允许到期核对清除 {}，已清除 {} 包、{} 字节，保留原因 {}",
                    files,bytes,days,expired,expiredBytes,held,unknown,purge,deleted,released,reasons);
            if(unknown>0 || !reasons.isEmpty())MaintenanceLog.SYSTEM.warn("PLC 归档存在待核对文件，详见采集与入库日志，异常 {} 包，保留原因 {}",unknown,reasons);
        }
        return new Inventory(files,bytes,expired,expiredBytes,held,unknown);
    }
}
