package com.company.project.service.cleaning;

import com.company.project.info.thread.core.BackgroundWorkerRegistrar;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.EnumMap;
import java.util.regex.Pattern;

@Component
@ConditionalOnProperty(prefix = "cleaning.history", name = "runtime-enabled", havingValue = "true")
// 直接清理模式使用统一的三类文件核验结果，避免旧预览把无备份误报为不可清理。
@org.springframework.boot.autoconfigure.condition.ConditionalOnExpression(
        "!(${cleaning.history.evidence-retention.enabled:false} && ${cleaning.history.evidence-retention.direct-cleanup:false})")
final class TravelEvidenceRetention {
    private static final Logger log = LoggerFactory.getLogger(TravelEvidenceRetention.class);
    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    private static final String WORKER = "cleaning-travel-retention";
    private static final LinkOption NO_LINKS = LinkOption.NOFOLLOW_LINKS;
    private static final Pattern JOURNAL = Pattern.compile(
            "travel-([0-9]{4}-[0-9]{2}-[0-9]{2})-[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.jsonl(?:\\.gz)?");

    private final ForceDetailSpool spool;
    private final BackgroundWorkerRegistrar workers;
    private final Path modeFile;
    private final int keepDays;
    @Value("${cleaning.history.evidence-retention.enabled:false}")
    boolean maintenanceEnabled;

    TravelEvidenceRetention(ForceDetailSpool spool, BackgroundWorkerRegistrar workers,
            @Value("${cleaning.history.travel-retention-mode-file:/etc/smartwash/travel-retention.mode}") String modeFile,
            @Value("${cleaning.history.travel-keep-days:7}") int keepDays) {
        if (keepDays < 1) throw new IllegalArgumentException("行程预览须至少保留此前一个完整自然日");
        this.keepDays = keepDays;
        this.spool = spool;
        this.workers = workers;
        this.modeFile = Path.of(modeFile);
    }

    @PostConstruct
    void start() {
        com.company.project.infrastructure.logging.MaintenanceLog.SYSTEM.info(
                "03:15 行程采样预览已登记，预览只统计。{}",
                maintenanceEnabled?"独立证据维护另行登记，请核对清理开关。":"独立证据维护未启用，原件不会自动删除。");
        if (!workers.registerDedicatedDaily(WORKER, this::runDaily, LocalTime.of(3, 15), BEIJING)) {
            throw new IllegalStateException("行程采样保留任务重复");
        }
    }

    @PreDestroy
    void stop() {
        workers.unregister(WORKER);
    }

    @EventListener(ApplicationReadyEvent.class)
    void preview() {
        run();
    }

    void runDaily() {
        run();
    }

    private void run() {
        try {
            if (legacyDeleteRequested()) log.warn("旧行程清理配置为 delete，预览任务只统计，不控制独立证据维护任务");
            scan(Instant.now());
        } catch (IOException | DirectoryIteratorException e) {
            com.company.project.infrastructure.logging.MaintenanceLog.SYSTEM.warn("行程采样预览未完成，原件保留。原因 {}",e.getClass().getSimpleName());
            log.error("行程采样保留任务未完成，详见此前逐文件记录，下次重新核对", e);
        }
    }

    private boolean legacyDeleteRequested() throws IOException {
        if (Files.notExists(modeFile, NO_LINKS)) return false;
        if (!Files.isRegularFile(modeFile, NO_LINKS)) throw new IOException("无效的行程保留配置 " + modeFile);
        return switch (Files.readString(modeFile).strip()) {
            case "preview" -> false;
            case "delete" -> true;
            default -> throw new IOException("行程保留配置仅支持 preview 或 delete");
        };
    }

    enum Category { EXPIRED, PROTECTED, ACTIVE, UNVERIFIED }
    record Amount(long files, long bytes) {}
    record Preview(Amount expired, Amount held, Amount active, Amount unverified) {}

    long scan(Instant now) throws IOException { return previewAt(now).expired().files(); }

    Preview previewAt(Instant now) throws IOException {
        var directory=spool.evidenceDirectory().toAbsolutePath().normalize();
        var firstKept=LocalDate.ofInstant(now,BEIJING).minusDays(keepDays);
        var cutoff=firstKept.atStartOfDay(BEIJING).toInstant();
        var counts=new EnumMap<Category,Amount>(Category.class);
        for (var category:Category.values()) counts.put(category,new Amount(0,0));
        if (!Files.notExists(directory,NO_LINKS)) {
            if (!Files.isDirectory(directory,NO_LINKS)) throw new IOException("无效的行程采样目录 "+directory);
            LocalDate recovery=null;
            boolean verified=true;
            try { recovery=spool.recoveryFrom(); }
            catch (RuntimeException unreadable) {
                verified=false;
                log.warn("行程恢复依赖未核实，本次不列出到期文件",unreadable);
            }
            for (var path:EvidenceLayout.files(directory,"travel")) {
                var name=path.getFileName().toString();
                var match=JOURNAL.matcher(name);
                if (!match.matches()) continue;
                LocalDate day;
                try { day=LocalDate.parse(match.group(1)); }
                catch (DateTimeParseException invalid) { continue; }
                if (!day.isBefore(firstKept)) continue;
                long size=0;
                Category result;
                String reason;
                try {
                    var attrs=Files.readAttributes(path,BasicFileAttributes.class,NO_LINKS);
                    if (!attrs.isRegularFile() || !EvidenceLayout.authorized(directory,path)) continue;
                    size=attrs.size();
                    if (!Files.notExists(directory.resolve("travel-"+day+".keep"),NO_LINKS)
                            || day.equals(LocalDate.of(2026,12,8)) || day.equals(LocalDate.of(2026,12,13))
                            || recovery!=null && !day.isBefore(recovery)) {
                        result=Category.PROTECTED;
                        reason="保留标记、调查日或跨日恢复依赖";
                    } else if (spool.writingTravel(path) || !attrs.lastModifiedTime().toInstant().isBefore(cutoff)) {
                        result=Category.ACTIVE;
                        reason="当前进程或近期写入";
                    } else if (!verified || !reviewed(path,attrs)) {
                        result=Category.UNVERIFIED;
                        reason="归档、待写、逐轮 CSV 或独立副本未核验";
                    } else {
                        var latest=Files.readAttributes(path,BasicFileAttributes.class,NO_LINKS);
                        // Windows 可能没有 fileKey。预览可复核创建时间，不能据此授权删除。
                        boolean sameIdentity=attrs.fileKey()!=null ? attrs.fileKey().equals(latest.fileKey())
                                : latest.fileKey()==null && attrs.creationTime().equals(latest.creationTime());
                        boolean unchanged=sameIdentity
                                && latest.isRegularFile() && size==latest.size()
                                && attrs.lastModifiedTime().equals(latest.lastModifiedTime());
                        result=unchanged?Category.EXPIRED:Category.UNVERIFIED;
                        reason=unchanged?"符合到期条件，仅预览":"文件已变更或身份不明";
                    }
                } catch (IOException failure) {
                    result=Category.UNVERIFIED;
                    reason="核验失败 "+failure.getClass().getSimpleName();
                }
                var previous=counts.get(result);
                counts.put(result,new Amount(previous.files()+1,previous.bytes()+size));
                log.info("行程采样预览 文件={} 字节={} 原因={}",path,size,reason);
            }
        }
        var preview=new Preview(counts.get(Category.EXPIRED),counts.get(Category.PROTECTED),
                counts.get(Category.ACTIVE),counts.get(Category.UNVERIFIED));
        log.info("行程采样预览 保留起日={} 已核验={} 保护={} 活跃={} 未核验={} 删除=0",
                firstKept,preview.expired(),preview.held(),preview.active(),preview.unverified());
        com.company.project.infrastructure.logging.MaintenanceLog.SYSTEM.info(
                "行程采样预览 保留起日={} 已核验={} 保护={} 活跃={} 未核验={} 删除=0，预览不删除原件",
                firstKept,preview.expired(),preview.held(),preview.active(),preview.unverified());
        return preview;
    }

    // 预览不推断文件已归档。人工复核凭据须对应这个文件、大小和修改时间，不提供删除入口。
    private static boolean reviewed(Path path,BasicFileAttributes attrs) throws IOException {
        var review=path.resolveSibling(path.getFileName()+".reviewed");
        if (!Files.isRegularFile(review,NO_LINKS) || Files.size(review)>2048 || attrs.size()==0) return false;
        var expected="archived csv backup restored queue-clear "+attrs.size()+" "+attrs.lastModifiedTime().toMillis();
        return expected.equals(Files.readString(review).strip());
    }
}
