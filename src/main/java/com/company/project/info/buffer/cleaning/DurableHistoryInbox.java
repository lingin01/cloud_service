package com.company.project.info.buffer.cleaning;

import com.company.project.domain.bo.telemetry.RunHistoryBo.Write;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.*;
import java.nio.file.*;
import java.util.*;
import static java.nio.file.StandardOpenOption.*;

/** 顺序持久待写队列。只有数据库提交成功才能确认删除；损坏文件不跳过。 */
@Component
@ConditionalOnProperty(prefix="cleaning.history", name="runtime-enabled", havingValue="true")
public class DurableHistoryInbox implements AutoCloseable {
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(DurableHistoryInbox.class);
    public record Pending(Path path, Write value) { }
    public static final class DirectoryInUseException extends IOException {
        private DirectoryInUseException(Path directory, Throwable cause) {
            super("历史待写目录已被另一个后端占用，目录 " + directory, cause);
        }
    }
    private final Path directory;
    private final ObjectMapper mapper;
    private final FileChannel lockChannel;
    // 启动时未知内容的旧文件先按待结算处理，回放解码后可排除按钮审计和实时显示检查点。
    private final Set<Path> unrelatedToReports=new HashSet<>();
    private final FileLock lock;
    private final NavigableSet<Path> pendingFiles = new TreeSet<>();
    private long next;
    private long submitted,committed;
    public boolean settledForArchive(){
        synchronized(this){
            if(!lock.isValid() || !pendingFiles.isEmpty() || submitted!=committed)return false;
        }
        // Include torn temporary files and unindexed tasks. Never scan while holding the producer lock.
        try(var files=Files.newDirectoryStream(directory)){
            for(var file:files)if(!file.getFileName().toString().equals(".lock"))return false;
            return true;
        }catch(IOException failure){return false;}
    }
    public synchronized String archiveCounts(){return "磁盘待写提交 "+committed+"/"+submitted;}
    public DurableHistoryInbox(@Value("${cleaning.history.operation-audit-directory:${cleaning.history.spool-directory:var/history-inbox}/operation-audit}") String directory,
                               ObjectMapper mapper) throws IOException {
        this.directory = Path.of(directory).toAbsolutePath().normalize();
        this.mapper = mapper;
        Files.createDirectories(this.directory);
        // 目录级文件锁限制同一时刻只有一个后端能够维护此队列。
        lockChannel = FileChannel.open(this.directory.resolve(".lock"), CREATE, WRITE);
        try {
            try { lock = lockChannel.tryLock(); }
            catch (OverlappingFileLockException occupied) { throw new DirectoryInUseException(this.directory, occupied); }
            if (lock == null) throw new DirectoryInUseException(this.directory, null);
        } catch (IOException | RuntimeException failure) {
            try { lockChannel.close(); } catch (IOException closeFailure) { failure.addSuppressed(closeFailure); }
            throw failure;
        }
        try {
            try (var files = Files.list(this.directory)) {
                // 未写完的临时文件也占用编号，不能重启后反复撞到同一个CREATE_NEW路径。
                for (var entries = files.iterator(); entries.hasNext();) {
                    Path file = entries.next();
                    String name = file.getFileName().toString();
                    if (!name.matches("[0-9]{20}\\.json(?:\\.tmp)?")) continue;
                    next = Math.max(next, Long.parseLong(name.substring(0, 20)));
                    if (name.endsWith(".json")) pendingFiles.add(file);
                }
            }
            recoverTemporaryWrites();
            submitted=pendingFiles.size();
        } catch (IOException | RuntimeException failure) {
            try { lock.release(); } catch (IOException closeFailure) { failure.addSuppressed(closeFailure); }
            try { lockChannel.close(); } catch (IOException closeFailure) { failure.addSuppressed(closeFailure); }
            throw failure;
        }
    }
    /** 恢复上次已写全但未改名的临时文件，保留不完整文件供排查。 */
    private void recoverTemporaryWrites() throws IOException {
        List<Path> staged;
        try (var files = Files.list(directory)) {
            staged=files.filter(p->p.getFileName().toString().matches("[0-9]{20}\\.json\\.tmp"))
                    .sorted(Comparator.comparing(p->p.getFileName().toString())).toList();
        }
        for(Path temporary:staged) {
            Write value;
            try {
                value=mapper.readerFor(Write.class).with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                        com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                        .readValue(temporary.toFile());
            } catch (com.fasterxml.jackson.core.JsonProcessingException | IllegalArgumentException unfinished) {
                log.warn("上次历史暂存未写完整，保留原文件供核查，不补造数据: {}",temporary);
                continue;
            }
            if(value==null||(value.captureId()==null && (value.command()==null || value.command().requestId()==null))||value.deviceId()==null||value.observedAt()==null) {
                log.warn("上次历史暂存缺少批次身份，保留原文件供核查: {}",temporary);
                continue;
            }
            Path target=temporary.resolveSibling(temporary.getFileName().toString().replaceFirst("\\.tmp$",""));
            if(Files.exists(target))throw new IOException("历史暂存编号冲突，保留两个文件: "+temporary);
            finalizeWrite(temporary,target);
            pendingFiles.add(target);
            log.info("已恢复上次写全但未完成改名的历史暂存: {}",target);
        }
    }
    /** 将写完的临时文件发布为队列项，优先使用原子移动。 */
    private static void finalizeWrite(Path temporary,Path target) throws IOException {
        try { Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE); }
        catch (AtomicMoveNotSupportedException unavailable) { Files.move(temporary, target); }
    }
    /** 完整写入并刷盘后才发布队列项，失败由上游保留原采集批次。 */
    public synchronized void append(Write value) {
        try {
            Path target = directory.resolve(String.format(Locale.ROOT, "%020d.json", ++next));
            Path temporary = directory.resolve(target.getFileName() + ".tmp");
            byte[] data = mapper.writeValueAsBytes(value);
            try (var channel = FileChannel.open(temporary, CREATE_NEW, WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(data);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            finalizeWrite(temporary,target);
            pendingFiles.add(target);submitted++;
            classifyForReports(target,value);
        } catch (IOException failure) { throw new IllegalStateException("历史数据暂存失败，采集消息未确认", failure); }
    }

    public synchronized void appendBounded(Write value,int maximumPending) {
        if (pendingFiles.size()>=maximumPending) throw new IllegalStateException("自动拉力待写队列已满，采集批次未确认");
        append(value);
    }
    /** 按编号读取队首文件。读取失败会停止本轮，避免后续批次越过它。 */
    public synchronized Optional<Pending> peek() {
        if (pendingFiles.isEmpty()) return Optional.empty();
        return Optional.of(read(pendingFiles.first()));
    }

    /** 回放线程按文件序号移动游标，失败文件留在原位置。 */
    public synchronized Optional<Path> nextAfter(Path cursor) {
        return Optional.ofNullable(cursor == null ? (pendingFiles.isEmpty() ? null : pendingFiles.first())
                : pendingFiles.higher(cursor));
    }

    public Pending read(Path path) {
        if (!path.getParent().equals(directory)) throw new IllegalArgumentException("待写文件不属于当前队列");
        try {
            var pending=new Pending(path, mapper.readerFor(Write.class)
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .readValue(path.toFile()));
            classifyForReports(path,pending.value());
            return pending;
        } catch (IOException failure) {
            throw new IllegalStateException("历史待写文件无法读取，保留原文件 " + path.getFileName(), failure);
        }
    }
    /** 数据库提交后删除队列项。删除失败时保留文件，交给数据库幂等重放。 */
    public synchronized void acknowledge(Pending pending) {
        if (!pending.path().getParent().equals(directory)) throw new IllegalArgumentException("待写文件不属于当前队列");
        try {
            Files.delete(pending.path());
            if (pendingFiles.remove(pending.path())) committed++;
            unrelatedToReports.remove(pending.path());
        }
        catch (IOException failure) { throw new IllegalStateException("历史已提交，待写文件稍后幂等重试", failure); }
    }
    private synchronized void classifyForReports(Path path,Write value) {
        if (value!=null && value.run()==null && !value.detailWork() && value.roundEvidence()==null
                && value.manualWork()==null && pendingFiles.contains(path)) unrelatedToReports.add(path);
    }

    public synchronized boolean hasPendingReportWrites() {
        return pendingFiles.size()!=unrelatedToReports.size();
    }

    public synchronized long pendingCount() {
        return pendingFiles.size();
    }
    @Override @PreDestroy public void close() throws IOException { if(lock.isValid())lock.release(); lockChannel.close(); }
}
