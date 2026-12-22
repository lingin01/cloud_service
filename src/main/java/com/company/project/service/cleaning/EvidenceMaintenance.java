package com.company.project.service.cleaning;

import com.company.project.domain.bo.plc.ArchiveSettlement;
import com.company.project.info.buffer.plc.PlcHistorySpool;
import com.company.project.info.thread.core.BackgroundWorkerRegistrar;
import com.company.project.infrastructure.logging.MaintenanceLog;
import com.company.project.repository.cleaning.EvidenceCommitCheck;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;
import java.io.IOException;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.company.project.service.cleaning.EvidenceDay.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** 启动时只登记任务。直接清理须显式配置，与旧的双份归档策略共用同一套业务与恢复检查。 */
@Component
@ConditionalOnProperty(prefix="cleaning.history",name={"runtime-enabled","evidence-retention.enabled"},havingValue="true")
@EnableConfigurationProperties(EvidenceMaintenance.Settings.class)
final class EvidenceMaintenance {
    @ConfigurationProperties("cleaning.history.evidence-retention")
    record Settings(boolean enabled,boolean cleanupEnabled,String sourceDirectory,String archiveDirectory,
                    String backupDirectory,int detailDays,int ownedDays,long reserveBytes,boolean directCleanup,
                 boolean cleanupAfterSettlement,String logDirectory,int retainCalendarDays,RemovedPrefix removedPrefix) {
        @org.springframework.boot.context.properties.bind.ConstructorBinding
        Settings {}
        Settings(boolean enabled,boolean cleanupEnabled,String sourceDirectory,String archiveDirectory,
                 String backupDirectory,int detailDays,int ownedDays,long reserveBytes,boolean directCleanup,
                 boolean cleanupAfterSettlement,String logDirectory,int retainCalendarDays) {
            this(enabled,cleanupEnabled,sourceDirectory,archiveDirectory,backupDirectory,detailDays,ownedDays,
                    reserveBytes,directCleanup,cleanupAfterSettlement,logDirectory,retainCalendarDays,null);
        }
        Settings(boolean enabled,boolean cleanupEnabled,String sourceDirectory,String archiveDirectory,
                 String backupDirectory,int detailDays,int ownedDays,long reserveBytes,boolean directCleanup,
                 boolean cleanupAfterSettlement,String logDirectory) {
            this(enabled,cleanupEnabled,sourceDirectory,archiveDirectory,backupDirectory,detailDays,ownedDays,
                    reserveBytes,directCleanup,cleanupAfterSettlement,logDirectory,0);
        }
        Settings(boolean enabled,boolean cleanupEnabled,String sourceDirectory,String archiveDirectory,
                 String backupDirectory,int detailDays,int ownedDays,long reserveBytes,boolean directCleanup) {
            this(enabled,cleanupEnabled,sourceDirectory,archiveDirectory,backupDirectory,detailDays,ownedDays,
                    reserveBytes,directCleanup,false,null);
        }
    }
    private static final LocalTime CLEANUP_TIME=LocalTime.of(3,15);
    private static final String ARCHIVE="cleaning-evidence-archive",CLEANUP="cleaning-evidence-cleanup";
    // 每天还会新增一天的采样，缩短保留期后每天多处理一天，逐步消化积压。
    private static final int DIRECT_GROUPS_PER_PASS=2;
    private final Settings settings;
    private final BackgroundWorkerRegistrar workers;
    private final ObjectProvider<PlcHistorySpool> queue;
    private final ObjectProvider<ArchiveSettlement> settlements;
    private final ForceDetailSpool spool;
    private final EvidenceCommitCheck db;
    private final ObjectMapper mapper;
    private final Path csv;
    private final int keep;
    private final AtomicBoolean busy=new AtomicBoolean();

    EvidenceMaintenance(Settings settings,BackgroundWorkerRegistrar workers,ObjectProvider<PlcHistorySpool> queue,
                        ObjectProvider<ArchiveSettlement> settlements,ForceDetailSpool spool,EvidenceCommitCheck db,
                        ObjectMapper mapper,@Value("${cleaning.diagnostics.csv-directory:var/round-diagnostics}") String csv,
                        @Value("${cleaning.history.travel-keep-days:7}") int days) {
        this.settings=settings;this.workers=workers;this.queue=queue;this.settlements=settlements;
        this.spool=spool;this.db=db;this.mapper=mapper;
        this.csv=Path.of(csv).toAbsolutePath().normalize();
        check(!settings.cleanupAfterSettlement() || settings.directCleanup() && settings.logDirectory()!=null
                && !settings.logDirectory().isBlank(),"结算后清理需指定直接清理及日志路径");
        check(days>0 && settings.detailDays()>0 && settings.ownedDays()>0 && settings.reserveBytes()>=0,"留存设置无效");
        check(settings.retainCalendarDays()==0 || settings.cleanupAfterSettlement()
                && settings.retainCalendarDays()>=2,"结算清理须至少保留今天和昨天");
        keep=Math.max(days,Math.max(settings.detailDays(),settings.ownedDays()));
    }

    private volatile Instant nextCheck;
    private static Instant dailyAfter(Instant now) {
        var local=now.atZone(ZONE);
        var next=local.toLocalDate().atTime(CLEANUP_TIME).atZone(ZONE);
        return (next.isAfter(local)?next:next.plusDays(1)).toInstant();
    }
    // 调度器登记后立即回调一次。首轮只计算首次检查时刻，不能在启动恢复期间删除文件。
    Instant scheduledCheck(Instant now){
        if(nextCheck==null)return nextCheck=dailyAfter(now);
        if(now.isBefore(nextCheck))return nextCheck;
        nextCheck=dailyAfter(now);
        var report=maintain(now,true);
        if(report.retry){
            Instant retry=now.plus(Duration.ofMinutes(30));
            if(retry.isBefore(nextCheck))nextCheck=retry;
            MaintenanceLog.SYSTEM.info("采样维护本轮推迟或仍有积压，下一次核对 {}",nextCheck.atZone(ZONE));
        }
        return nextCheck;
    }
    LocalDate firstKept(LocalDate today){
        if(settings.retainCalendarDays()>0)return today.minusDays(settings.retainCalendarDays()-1L);
        return settings.cleanupAfterSettlement()?today:today.minusDays(keep);
    }

    @PostConstruct void start() {
        if(!settings.directCleanup()
                && !workers.registerDedicatedDaily(ARCHIVE,()->maintain(Instant.now(),false),LocalTime.of(2,30),ZONE))
            throw new IllegalStateException("证据归档任务重复");
        boolean registered=settings.retainCalendarDays()>0
                ?workers.registerDedicatedAdaptive(CLEANUP,()->scheduledCheck(Instant.now()),
                    ()->Math.max(1,Duration.between(Instant.now(),nextCheck).toMillis()+1))
                :workers.registerDedicatedDaily(CLEANUP,()->maintain(Instant.now(),true),CLEANUP_TIME,ZONE);
        if(!registered)
            throw new IllegalStateException("证据清理任务重复");
        MaintenanceLog.SYSTEM.info("本机证据维护已登记 每日北京时间={} 范围={} 清理开关={} 到期策略={}",
                CLEANUP_TIME,settings.retainCalendarDays()>0?"含今天保留自然日="+settings.retainCalendarDays()+"，忙时30分钟重试":
                        settings.cleanupAfterSettlement()?"昨天及更早结束的轮次":"保留完整日="+keep,
                settings.cleanupEnabled(),settings.directCleanup()?"核验后直接清理，不生成 ZIP":"归档和独立备份复核");
    }
    @PreDestroy void stop(){
        if(!settings.directCleanup())workers.unregister(ARCHIVE);
        workers.unregister(CLEANUP);
    }

    private boolean backupConfigured(){return settings.backupDirectory()!=null && !settings.backupDirectory().isBlank();}
    private static final class NotIdle extends IllegalStateException {
        NotIdle(String message){super(message);}
    }
    private void idle() {
        check(!Thread.currentThread().isInterrupted(),"维护中止");
        var plc=queue.getIfAvailable();
        if(plc==null||!plc.settledForEvidence())throw new NotIdle("采集队列未确认清空");
        var verified=EnumSet.noneOf(ArchiveSettlement.Stage.class);
        for(var s:settlements){
            if(!verified.add(s.archiveStage()) || !s.settledForArchive())throw new NotIdle("未确认完成 "+s.archiveStage());
        }
        if(verified.size()!=ArchiveSettlement.Stage.values().length || !db.idle())
            throw new NotIdle("结算检查缺失或存在活动轮次");
    }

    static final class Report {
        boolean retry;
        int archived,deleted,held,eligible;
        long released,archiveBytes;
        String reason="";
        void hold(String failure){held++;reason=failure;}
    }

    Report maintain(Instant now,boolean cleanup) {
        var report=new Report();
        if(!cleanup && settings.directCleanup())return report;
        if(!busy.compareAndSet(false,true)){
            report.hold("上次维护尚未结束");
            MaintenanceLog.SYSTEM.warn("本机证据维护跳过 {}",report.reason);
            return report;
        }
        try {
            Path source=spool.evidenceDirectory();
            check(settings.enabled() && Path.of(settings.sourceDirectory()).isAbsolute()
                    && source.equals(Path.of(settings.sourceDirectory()).normalize())
                    && source.equals(source.toRealPath()),"本机目录与授权路径不符");
            check(!source.startsWith(csv) && !csv.startsWith(source),"采集目录与 CSV 重叠");
            var today=now.atZone(ZONE).toLocalDate();
            boolean settled=settings.cleanupAfterSettlement();
            LocalDate first=firstKept(today);
            var paths=EvidenceLayout.maintenance(source);
            var dates=new TreeSet<LocalDate>();
            for(Path path:paths){
                var match=DATED.matcher(path.getFileName().toString());
                if(match.matches()){
                    LocalDate day=LocalDate.parse(match.group(2));
                    if(day.isBefore(first))dates.add(day);
                }
            }
            if(dates.isEmpty()){report.reason="没有到期的行程或明细文件，保留起日 "+first;return report;}
            idle();
            EvidenceSettlement plan=null;
            List<SortedSet<LocalDate>> groups=new ArrayList<>();
            if(settled) {
                var batch=settings.cleanupEnabled()?spool.sealCompletedBatch():null;
                var logs=Path.of(settings.logDirectory()).toAbsolutePath().normalize();
                check(!logs.startsWith(source) && !source.startsWith(logs),"日志和采集路径重叠");
                plan=new EvidenceSettlement(db.periods(dates.first().atStartOfDay(ZONE).toInstant(),now.plusMillis(1)),
                        logs,now,batch);
                groups=plan.groups(dates,paths,first);
                Collections.reverse(groups);
            } else {
                for(var day:dates)groups.add(new TreeSet<>(Set.of(day)));
            }
            Path archive=settings.directCleanup()?null:archiveDirectory(source,cleanup);
            int clearedDays=0;
            for(var days:groups){
                LocalDate day=days.first();
                if(Thread.currentThread().isInterrupted())break;
                if(clearedDays>0)idle();
                int deletedBefore=report.deleted;
                Path zip=settings.directCleanup()?null:archive.resolve("evidence-"+day+".zip");
                try {
                    check(days.last().isBefore(first),"跨日轮次包含当日或保留期，整组保留至后续核验");
                    // 旧归档策略仍然一次只处理一个完整日。
                    if(!cleanup && Files.exists(zip,NOFOLLOW_LINKS))continue;
                    if(cleanup && !settings.directCleanup() && !Files.isRegularFile(zip,NOFOLLOW_LINKS)){
                        report.hold("归档未完成 "+day);continue;
                    }
                    Path backup=null;
                    if(cleanup && settings.cleanupEnabled() && !settings.directCleanup()){
                        backup=Path.of(settings.backupDirectory()).resolve(zip.getFileName()).toAbsolutePath().normalize();
                        EvidenceArchive.stat(backup);
                        EvidenceArchive.independent(source,zip,backup);
                    }
                    for(var member:days)guard(source,member);
                    var group=new EvidenceDay(mapper,days,settled&&settings.retainCalendarDays()==0
                            ?now:first.atStartOfDay(ZONE).toInstant(),plan);
                    group.inspect(source,csv,settled && settings.retainCalendarDays()>=2?settings.removedPrefix():null);
                    validate(group);
                    if(group.removed!=null)MaintenanceLog.SYSTEM.info("已核验人工删除后的跨日行程 轮号={} 开轮日={} 剩余日={} 批次={}",
                            group.removed.runCode(),group.removed.firstDay(),group.removed.lastDay(),group.removed.batch());
                    long size=group.files.stream().mapToLong(f->f.identity().bytes()).sum();
                    var amounts=new TreeMap<String,Long>();
                    for(var f:group.files)amounts.merge(f.name().substring(0,f.name().indexOf('-')),f.identity().bytes(),Long::sum);
                    MaintenanceLog.SYSTEM.info("本机证据入库核对通过 日期={} 轮次={} 无引用旧模式帧={} 候选轴已入库={} 候选轴明确舍弃={} 分项字节={} 采集盘可用字节={}",
                            days,group.runs.size(),group.legacyModeRows,group.selectedAxes,group.candidates.size()-group.selectedAxes,
                            amounts,Files.getFileStore(source).getUsableSpace());
                    if(!cleanup){
                        check(Files.getFileStore(archive).getUsableSpace()-size>settings.reserveBytes(),"归档盘剩余空间不足");
                        EvidenceArchive.publish(zip,group.files);
                        report.archived=group.files.size();
                        report.archiveBytes=Files.size(zip);
                        MaintenanceLog.SYSTEM.info("本机证据归档成功 日期={} 包={} 原始字节={} 包字节={} SHA256={}",
                                day,zip.getFileName(),size,report.archiveBytes,EvidenceArchive.digest(zip));
                    }else{
                        if(!settings.directCleanup())EvidenceArchive.verify(zip,group.files);
                        if(settings.cleanupEnabled())release(group,zip,backup,report);
                    }
                    report.eligible+=group.files.size();
                    if(!settings.directCleanup() || !settings.cleanupEnabled())break;
                    if(++clearedDays>=DIRECT_GROUPS_PER_PASS){
                        report.retry=days!=groups.get(groups.size()-1);
                        break;
                    }
                }catch(IOException|RuntimeException failure){
                    report.hold(message(failure));
                    if(failure instanceof NotIdle){report.retry=true;break;}
                    MaintenanceLog.SYSTEM.warn("本机证据维护保留 日期={} 原因={}",days,report.reason);
                    if(report.deleted>deletedBefore || failure instanceof org.springframework.dao.DataAccessException
                            || !plcReady())break;
                }
            }
        }catch(IOException|RuntimeException failure){
            report.hold(message(failure));
            if(failure instanceof NotIdle)report.retry=true;
        }finally{
            busy.set(false);
            MaintenanceLog.SYSTEM.info("本机证据维护 阶段={} 核验文件={} 新归档文件={} 归档字节={} 保留项={} 删除文件={} 释放逻辑字节={} 原因={}",
                    cleanup?cleanupStage():"归档",report.eligible,
                    report.archived,report.archiveBytes,report.held,report.deleted,report.released,report.reason);
        }
        return report;
    }
    private String cleanupStage(){
        if(!settings.cleanupEnabled())return "复核预览";
        return settings.directCleanup()?"直接清理":"归档后清理";
    }

    private Path archiveDirectory(Path source,boolean cleanup)throws IOException {
        if(cleanup && settings.cleanupEnabled())
            check(backupConfigured() && Path.of(settings.backupDirectory()).isAbsolute(),"未配置独立备份绝对路径，保留全部原件");
        Path archive=Path.of(settings.archiveDirectory()).normalize();
        check(archive.isAbsolute() && !archive.startsWith(source) && !source.startsWith(archive)
                && !archive.startsWith(csv) && !csv.startsWith(archive),"归档路径与采集或 CSV 重叠");
        if(!cleanup)Files.createDirectories(archive);
        check(archive.equals(archive.toRealPath()) && Files.isDirectory(archive,NOFOLLOW_LINKS),"归档目录异常");
        return archive;
    }

    private boolean plcReady(){
        var plc=queue.getIfAvailable();
        return plc!=null && plc.settledForEvidence();
    }
    private static String message(Exception e) {
        if(e instanceof NoSuchFileException)return "文件缺失 "+((NoSuchFileException)e).getFile();
        if(e instanceof IllegalStateException || e.getClass()==IOException.class)return e.getMessage();
        return e.getClass().getSimpleName();
    }

    private void guard(Path source,LocalDate day)throws IOException {
        check((settings.retainCalendarDays()>0 || !day.equals(LocalDate.of(2026,12,8)) && !day.equals(LocalDate.of(2026,12,13)))
                && !held(source,day),"调查日或保留标记");
        var since=spool.recoveryFrom(settings.cleanupAfterSettlement());
        check(since==null || day.isBefore(since),"活动轮或跨日恢复依赖");
    }

    private static boolean held(Path source,LocalDate day) {
        return !Files.notExists(source.resolve("travel-"+day+".keep"),NOFOLLOW_LINKS)
                || !Files.notExists(source.resolve("detail-"+day+".keep"),NOFOLLOW_LINKS);
    }

    private void validate(EvidenceDay group)throws IOException {
        for(var date:group.dates)guard(spool.evidenceDirectory(),date);
        if(group.removed!=null)guard(spool.evidenceDirectory(),group.removed.firstDay());
        for(var f:group.files) {
            f.unchanged();
            check(!spool.referenced(f.path()) && Files.notExists(f.path().resolveSibling(f.name()+".keep"),NOFOLLOW_LINKS),
                    "文件在写、仍被引用或受保护");
        }
        idle();
        for(var run:group.runs.values()) {
            if(group.isTail(run.record())) {
                var prefix=group.removed;
                db.verifyAfterRemoval(run,prefix.runCode(),prefix.midnight(),prefix.components(),prefix.totals(),prefix.representatives());
            } else db.verify(run);
        }
        if(!group.unassigned.isEmpty())db.verifyUnused(group.unassigned);
        if(!group.candidates.isEmpty())db.verifyCandidates(group.candidates);
        if(group.settlement!=null) {
            var periods=db.periods(group.dates.first().atStartOfDay(ZONE).toInstant(),group.settlement.now().plusMillis(1));
            for(var key:group.runs.keySet())
                check(group.settlement.periods().get(key).equals(periods.get(key)),"轮次起止时间已变化");
            group.settlement.verifyLogs(group.runs,group.removed);
        }
    }

    private void release(EvidenceDay group,Path zip,Path backup,Report report)throws IOException {
        Path source=spool.evidenceDirectory();
        EvidenceArchive.Identity archiveIdentity=null,backupIdentity=null;
        String recovery="无（直接清理）";
        if(!settings.directCleanup()){
            archiveIdentity=EvidenceArchive.stat(zip);
            backupIdentity=EvidenceArchive.stat(backup);
            EvidenceArchive.verify(backup,group.files);
            check(EvidenceArchive.digest(zip).equals(EvidenceArchive.digest(backup)),"独立备份与归档不一致");
            recovery=zip.getFileName().toString();
        }
        for(var file:group.files)file.verify();
        validate(group);
        long revision=spool.checkpointRevision();
        for(var date:group.dates)guard(source,date);
        Set<String> names=new HashSet<>();
        var owners=new HashSet<String>();
        for(var file:group.files)names.add(file.name());
        for(var key:group.runs.keySet())owners.add("owned-"+ForceDetailSpool.key(key)+"-");
        var paths=EvidenceLayout.maintenance(source);
        if(group.removed!=null)group.removed.checkAbsent(paths);
        group.verifyWindows(paths);
        for(var path:paths) {
            String name=path.getFileName().toString();
            if(group.dates.stream().anyMatch(day->name.startsWith("detail-"+day+"-") || name.startsWith("travel-"+day+"-"))
                    || owners.stream().anyMatch(name::startsWith)) {
                if((name.endsWith(".jsonl") || name.endsWith(".jsonl.gz"))
                        && (group.settlement==null || !group.settlement.active(path) || name.startsWith("owned-")))
                    check(names.contains(name),"核验期间新增原件");
            }
            if(name.startsWith("auto-") || name.startsWith("tracking-") || name.startsWith("round-")) {
                check(!name.endsWith(".tmp"),"正在写检查点");
                if(!name.endsWith(".json") || name.startsWith("round-segment-"))continue;
                EvidenceArchive.stat(path);
                String checkpoint=Files.readString(path);
                for(String candidate:names)check(!checkpoint.contains(candidate),"恢复检查点引用原件");
                for(var key:group.unassigned)
                    check(!checkpoint.contains(key.sampleKey()),"恢复检查点引用旧模式帧");
                for(var key:group.candidateKeys.values())
                    check(!checkpoint.contains(key.sampleKey()),"恢复检查点引用候选帧");
            }
        }
        group.checkCsv();
        idle();
        if(!settings.directCleanup()){
            check(backupIdentity.equals(EvidenceArchive.stat(backup)) && archiveIdentity.equals(EvidenceArchive.stat(zip)),
                    "备份或归档在复核时变化");
            EvidenceArchive.independent(source,zip,backup);
        }
        // 长耗时读取、解压和数据库核对均已结束。只在最终身份核对与逐份移除期间排斥本机写入。
        synchronized(spool) {
            check(revision==spool.checkpointRevision(),"复核期间检查点已更新");
            check(group.settlement==null || spool.stillSealed(group.settlement.activeBatch()),"核验期间新增运行采样");
            check(source.equals(source.toRealPath()) && group.dates.stream().noneMatch(day->held(source,day))
                    && (group.removed==null || !held(source,group.removed.firstDay())),
                    "清理前路径或保护标记变化");
            for(var file:group.files) {
                file.unchanged();
                check(EvidenceLayout.authorized(source,file.path()) && names.contains(file.name())
                        && !spool.referenced(file.path())
                        && Files.notExists(file.path().resolveSibling(file.name()+".keep"),NOFOLLOW_LINKS),
                        "原件在写或保留标记变化");
            }
            for(var file:group.files) {
                check(!Thread.currentThread().isInterrupted(),"中止清理");
                check(group.dates.stream().noneMatch(day->held(source,day)) && Files.notExists(file.path().resolveSibling(file.name()+".keep"),NOFOLLOW_LINKS),
                        "清理中新增保护标记");
                file.unchanged();
                check(EvidenceLayout.authorized(source,file.path()),"清理中路径变化");
                Files.delete(file.path());
                report.deleted++;
                report.released+=file.identity().bytes();
                MaintenanceLog.SYSTEM.info("已移除核验原件 文件={} 字节={} SHA256={} 恢复包={}",
                        file.name(),file.identity().bytes(),file.sha(),recovery);
            }
        }
        MaintenanceLog.SYSTEM.info("本机证据原件已清理 日期={} 恢复包={} 文件={}",group.dates,recovery,names);
    }
}
