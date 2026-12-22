package com.company.project.info.buffer.plc;
import com.company.project.infrastructure.logging.MaintenanceLog;

import com.company.project.domain.message.Message;
import com.company.project.dto.plc.PlcReadSnapshotDto;
import com.company.project.info.thread.core.BackgroundWorkerRegistrar;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.regex.Pattern;
import static java.nio.file.StandardOpenOption.*;

/** Single producer lane, one disk writer, one ordered dispatcher. All disk I/O is outside the ingestion monitor. */
@Component
@ConditionalOnProperty(prefix="cleaning.plc",name={"enabled","history-spool-enabled"},havingValue="true")
public final class PlcHistorySpool implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(PlcHistorySpool.class);
    private static final int MEMORY_LIMIT=4096;
    static final int SEGMENT=128;
    static final Pattern FILE=Pattern.compile("(\\d{19})-(\\d{19})\\.json");
    private static final String WORKER="plc-history-spool";
    record Identity(String source,String session,long sequence,Instant sampledAt) {
        static Identity of(Message<PlcReadSnapshotDto> message) {
            var raw=message.payload();
            return new Identity(raw.deviceId(),raw.acquisition().sessionId(),raw.sequence(),raw.sampledAt());
        }
    }
    record Block(int version,long first,List<Message<PlcReadSnapshotDto>> rows) { }
    record Position(int version,long delivered,Identity lastDelivered,Long started,Identity inFlight) { }
    record Segment(long first,long last,Path file,Identity head,Instant enqueuedAt) { }
    private final Path dir, checkpoint;
    private final ObjectMapper mapper;
    private final BackgroundWorkerRegistrar workers;
    private final long minimumFree;
    private final FileChannel lockChannel;
    private final FileLock owner;
    private final Object writer=new Object(),reader=new Object();
    private final ArrayDeque<Message<PlcReadSnapshotDto>> intake=new ArrayDeque<>();
    private final NavigableMap<Long,Segment> segments=new TreeMap<>();
    private final Map<String,Long> bySource=new HashMap<>();
    private volatile Position position;
    private long diskTail,received,acknowledged;
    private volatile Identity lastDurable;
    private boolean diskBlocked,unknownInFlight;
    private volatile boolean closed;
    private Block cached;
    // Only the ordered history reader records these digests. No extra disk read and no acquisition lock.
    final PlcHandledSegments handled=new PlcHandledSegments();
    volatile boolean trackBusiness;
    private String cachedDigest;
    private boolean blockHandled;
    // Writer lock only. A disk retry keeps the same end number even if new offline edges arrive.
    private List<Message<PlcReadSnapshotDto>> writing;
    private long peakPending;
    private long reportAt=System.nanoTime(), previousReceived,previousAcknowledged;
    private long refused;
    private Identity firstRefused,lastRefused;

    public PlcHistorySpool(@Value("${cleaning.plc.history-directory:${cleaning.history.spool-directory:var/history-inbox}/plc-ordered}") String directory,
            @Value("${cleaning.plc.history-reserve-bytes:536870912}") long minimumFree,
            ObjectMapper mapper,BackgroundWorkerRegistrar workers) throws IOException {
        if(minimumFree<0) throw new IllegalArgumentException("history-reserve-bytes must be nonnegative");
        dir=Path.of(directory).toAbsolutePath().normalize(); checkpoint=dir.resolve("dispatch.json");
        this.mapper=mapper; this.minimumFree=minimumFree; this.workers=workers;
        Files.createDirectories(dir);
        lockChannel=FileChannel.open(dir.resolve("owner.lock"),CREATE,WRITE);
        try {
            owner=lockChannel.tryLock();
            if(owner==null) throw new IOException("PLC history directory is in use: "+dir);
            recover();
        } catch(IOException|RuntimeException failure) {
            lockChannel.close();
            throw failure;
        }
    }
    Path directory() { return dir; }
    long reserveBytes() { return minimumFree; }

    // This lock never protects maintenance I/O. A stalled archive must not slow ingestion.
    synchronized boolean maintenanceReady() {
        return !closed && owner.isValid() && !unknownInFlight && !diskBlocked
                && intake.size()<128 && diskTail-position.delivered()<128;
    }
    /** 证据原件移除前要求没有待落盘、待分发、在途或曾拒收的批次。 */
    public synchronized boolean settledForEvidence() {
        return maintenanceReady() && refused==0 && intake.isEmpty() && (writing==null || writing.isEmpty())
                && diskTail==position.delivered() && position.inFlight()==null && position.started()==null;
    }
    long confirmedThrough() throws IOException {
        var before=position;
        if(!maintenanceReady() || before.delivered()==0 || before.lastDelivered()==null
                || !Files.isRegularFile(checkpoint,LinkOption.NOFOLLOW_LINKS))return 0;
        Position saved=mapper.readValue(checkpoint.toFile(),Position.class);
        if(saved.version()!=1 || saved.lastDelivered()==null || saved.delivered()<before.delivered()
                || saved.delivered()>position.delivered()
                || (saved.started()==null)!=(saved.inFlight()==null)
                || saved.started()!=null && saved.started()!=saved.delivered()+1
                || saved.delivered()==before.delivered() && !saved.lastDelivered().equals(before.lastDelivered()))
            throw new IOException("分发进度不一致，暂停归档");
        return before.delivered();
    }
    Block archiveBlock(byte[] data,long first,long last) throws IOException {
        return validate(mapper.readValue(data,Block.class),first,last,Long.toString(first));
    }
    private void recover() throws IOException {
        position=Files.exists(checkpoint)?mapper.readValue(checkpoint.toFile(),Position.class):new Position(1,0,null,null,null);
        if(position.version()!=1 || position.delivered()<0 || position.started()!=null && position.started()!=position.delivered()+1
                || (position.started()==null)!=(position.inFlight()==null)) throw new IOException("Invalid history position "+checkpoint);
        diskTail=position.delivered(); lastDurable=position.lastDelivered();
        // Only pending segments need ordering or deserialization on restart.
        var pendingFiles=new TreeMap<Long,Segment>();
        try(var files=Files.newDirectoryStream(dir)) {
            for(var file:files) {
                if(file.getFileName().toString().endsWith(".part"))
                    throw new IOException("PLC history interrupted file write; retain originals and reconcile .part in "+dir);
                var name=FILE.matcher(file.getFileName().toString());
                if(!name.matches()) continue;
                long first=Long.parseLong(name.group(1)),last=Long.parseLong(name.group(2));
                if(last<=position.delivered()) continue;
                if(pendingFiles.put(first,new Segment(first,last,file,null,null))!=null)
                    throw new IOException("Overlapping history segment "+file);
            }
        }
        for(var segment:pendingFiles.values()) {
            var file=segment.file();
            long first=segment.first(),last=segment.last();
            if(first<1 || first>diskTail+1 || last<first || segments.size()>0 && first!=diskTail+1)
                throw new IOException("Missing or overlapping history segment "+file);
            var block=read(segment);
            for(int i=(int)Math.max(0,position.delivered()+1-first);i<block.rows().size();i++)
                bySource.merge(block.rows().get(i).deviceId(),1L,Long::sum);
            var firstPending=block.rows().get((int)Math.max(0,position.delivered()+1-first));
            segments.put(first,new Segment(first,last,file,Identity.of(firstPending),firstPending.createdAt()));
            if(segments.size()==1) { diskHead=Identity.of(firstPending); diskHeadTime=firstPending.createdAt(); }
            diskTail=last; lastDurable=Identity.of(block.rows().get(block.rows().size()-1));
        }
        if(position.started()!=null && position.started()>diskTail) throw new IOException("Missing in-flight raw history segment");
        unknownInFlight=position.started()!=null;
        if(unknownInFlight) log.error("PLC 历史队首的上次分发结果未确认，后续分发停等核对；原始批次仍可继续保全。队首 {}",position.inFlight());
    }
    @PostConstruct void start() {
        if(!workers.registerDedicatedPeriodic(WORKER,this::writeCycle,Duration.ofMillis(20)))
            throw new IllegalStateException("Duplicate "+WORKER);
    }

    /** May hold memory-only input until the writer publishes its segment. Never overwrite an older item. */
    synchronized boolean offer(Message<PlcReadSnapshotDto> message) {
        if(closed || intake.size()>=MEMORY_LIMIT) {
            lastRefused=Identity.of(message);
            if(refused++==0) {
                firstRefused=lastRefused;
                log.error("PLC 历史暂存已满，已读批次未保全；首批 {}，最近落盘 {}",firstRefused,lastDurable);
            }
            return false;
        }
        intake.add(message); peakPending=Math.max(peakPending,intake.size()+diskCount()); received++; bySource.merge(message.deviceId(),1L,Long::sum);
        return true;
    }
    synchronized boolean capacity() { return !closed && !diskBlocked && intake.size()<MEMORY_LIMIT; }
    synchronized boolean pending() { return !bySource.isEmpty(); }
    synchronized boolean pending(String source) { return bySource.containsKey(source); }
    synchronized Set<String> pendingSources() { return Set.copyOf(bySource.keySet()); }
    synchronized int stagingCount() { return intake.size(); }
    synchronized long diskCount() { return diskTail-position.delivered(); }

    void writeCycle() {
        try { persist(); } finally { report(); }
    }
    private synchronized void report() {
        long now=System.nanoTime(),elapsed=now-reportAt;
        if(elapsed<Duration.ofMinutes(5).toNanos()) return;
        double seconds=elapsed/1_000_000_000d;
        if(seconds>375) MaintenanceLog.PIPE.warn("队列监测记录相隔 {} 秒，期间水位未知",(long)seconds);
        MaintenanceLog.PIPE.info("历史队列，内存 {}/{}，在盘待分发 {} 批，本段入队 {} 批，确认分发 {} 批，最老等待 {} 毫秒，累计未保全 {} 批，积压峰值 {} 批",
                intake.size(),MEMORY_LIMIT,diskCount(),received-previousReceived,acknowledged-previousAcknowledged,headAgeMillis(),refused,peakPending);
        peakPending=intake.size()+diskCount();
        log.info("PLC历史队列 内存 {}/{} 在盘待分发 {} 入队/秒 {} 确认分发/秒 {} 最近落盘 {} 最近分发 {} " +
                "队首 {} 当前分发 {} 最老批次等待毫秒 {} 未保全批数 {} 首 {} 末 {}",
                intake.size(),MEMORY_LIMIT,diskCount(),(received-previousReceived)/seconds,(acknowledged-previousAcknowledged)/seconds,
                lastDurable,position.lastDelivered(),diskHead,position.inFlight(),headAgeMillis(),refused,firstRefused,lastRefused);
        previousReceived=received; previousAcknowledged=acknowledged; reportAt=now;
    }
    private volatile Identity diskHead;
    private volatile Instant diskHeadTime;
    private String handledNotSaved;
    private long headAgeMillis() {
        var at=diskHeadTime;
        if(at==null && !intake.isEmpty()) at=intake.getFirst().createdAt();
        return at==null?0:Math.max(0,Duration.between(at,Instant.now()).toMillis());
    }
    private void persist() {
        synchronized(writer) {
            List<Message<PlcReadSnapshotDto>> batch;
            long first;
            synchronized(this) {
                if(intake.isEmpty()) return;
                if(writing==null) writing=intake.stream().limit(SEGMENT).toList();
                batch=writing; first=diskTail+1;
            }
            long end=first+batch.size()-1;
            Path target=dir.resolve(String.format(Locale.ROOT,"%019d-%019d.json",first,end));
            try {
                byte[] bytes=mapper.writeValueAsBytes(new Block(1,first,batch));
                if(Files.getFileStore(dir).getUsableSpace()-bytes.length<minimumFree)
                    throw new IOException("PLC history free-space reserve reached");
                writeAtomic(target,bytes,false);
            } catch(IOException failure) {
                synchronized(this) {
                    if(!diskBlocked) log.error("PLC 历史落盘失败，实时继续，保留内存队首 {}。最近落盘 {}",Identity.of(batch.get(0)), lastDurable,failure);
                    if(!diskBlocked){
                        MaintenanceLog.PIPE.error("历史落盘失败，保留队首等待重试，原因 {}",failure.getClass().getSimpleName());
                        MaintenanceLog.SYSTEM.error("历史落盘失败，待重试");
                    }
                    diskBlocked=true;
                }
                throw new IllegalStateException("PLC raw history pending write",failure);
            }
            synchronized(this) {
                if(segments.isEmpty()) { diskHead=Identity.of(batch.get(0)); diskHeadTime=batch.get(0).createdAt(); }
                segments.put(first,new Segment(first,end,target,Identity.of(batch.get(0)),batch.get(0).createdAt())); diskTail=end;
                lastDurable=Identity.of(batch.get(batch.size()-1));
                for(int i=0;i<batch.size();i++) intake.removeFirst();
                writing=null;
                if(diskBlocked) log.info("PLC 历史落盘恢复，最近保全 {}",lastDurable);
                if(diskBlocked){
                    MaintenanceLog.PIPE.info("历史落盘恢复，已保存队列段 {} 至 {}，仍须核对分发与入库",first,end);
                    MaintenanceLog.SYSTEM.info("历史落盘恢复");
                }
                diskBlocked=false;
            }
        }
    }
    private Block read(Segment seg) throws IOException {
        return validate(mapper.readValue(seg.file().toFile(),Block.class),seg.first(),seg.last(),seg.file().toString());
    }
    private Block validate(Block b,long first,long last,String label) throws IOException {
        if(b==null||b.version()!=1||b.first()!=first||b.rows()==null||b.rows().isEmpty()||b.rows().size()>SEGMENT
                || first+b.rows().size()-1!=last) throw new IOException("Invalid PLC history segment "+label);
        return b;
    }
    Message<PlcReadSnapshotDto> peek() {
        synchronized(reader) {
            if(handledNotSaved!=null) complete(handledNotSaved);
            if(unknownInFlight) throw new IllegalStateException("PLC历史队首待核对 "+position.inFlight());
            Segment segment;
            synchronized(this) { segment=segments.isEmpty()?null:segments.firstEntry().getValue(); }
            if(segment==null) return null;
            long number=position.delivered()+1;
            try {
                if(cached==null || cached.first()!=segment.first()) {
                    if(!trackBusiness || Files.size(segment.file())>PlcSegmentArchive.MAX_BYTES){
                        cached=read(segment);cachedDigest=null;
                    }else{
                        byte[] data=Files.readAllBytes(segment.file());
                        cached=archiveBlock(data,segment.first(),segment.last());
                        cachedDigest=PlcSegmentArchive.hash(data);
                    }
                    blockHandled=cachedDigest!=null && number==segment.first(); // a restart in the middle cannot attest earlier rows
                }
                var msg=cached.rows().get(Math.toIntExact(number-segment.first()));
                diskHeadTime=msg.createdAt();
                return msg;
            } catch(IOException failure) { throw new IllegalStateException("PLC history dispatch head retained",failure); }
        }
    }
    /** Persist an in-flight marker only after the dispatcher has resolved prerequisites. */
    void begin(String id) {
        synchronized (reader) {
            if (unknownInFlight || cached == null) throw new IllegalStateException("No available history dispatch");
            long number = position.delivered() + 1;
            var message = cached.rows().get(Math.toIntExact(number - cached.first()));
            if (!message.messageId().equals(id)) throw new IllegalStateException("PLC history dispatch is out of order");
            if (position.started() != null) return;
            try {
                save(new Position(1, position.delivered(), position.lastDelivered(), number, Identity.of(message)));
            } catch (IOException failure) {
                throw new IllegalStateException("PLC history dispatch start not saved", failure);
            }
        }
    }
    void complete(String id) { complete(id,false); }
    void complete(String id,boolean businessReturned) {
        synchronized(reader) {
            if(unknownInFlight || position.started()==null || cached==null) throw new IllegalStateException("No active history dispatch");
            long index=position.started();
            var msg=cached.rows().get(Math.toIntExact(index-cached.first()));
            if(!msg.messageId().equals(id)) throw new IllegalStateException("PLC history acknowledgement is out of order");
            blockHandled &= businessReturned;
            handledNotSaved=id;
            try { save(new Position(1,index,Identity.of(msg),null,null)); }
            catch(IOException failure) { throw new IllegalStateException("PLC history dispatch position not saved",failure); }
            Segment finished=null;
            synchronized(this) {
                handledNotSaved=null; acknowledged++; bySource.compute(msg.deviceId(),(key,count)->count==1?null:count-1);
                int next=Math.toIntExact(index-cached.first()+1);
                if(next==cached.rows().size()) {
                    var done=segments.remove(cached.first());
                    if(blockHandled)finished=done;
                    cached=null;
                    var head=segments.firstEntry(); diskHeadTime=head==null?null:head.getValue().enqueuedAt();
                    diskHead=head==null?null:head.getValue().head(); }
                else { diskHeadTime=cached.rows().get(next).createdAt(); diskHead=Identity.of(cached.rows().get(next)); }
            }
            if(finished!=null)handled.record(finished.first(),finished.last(),cachedDigest);
        }
    }
    private void save(Position next) throws IOException {
        writeAtomic(checkpoint,mapper.writeValueAsBytes(next),true);
        position=next;
    }
    private void writeAtomic(Path target,byte[] bytes,boolean replace) throws IOException {
        var tmp=dir.resolve(target.getFileName()+".part");
        if(!replace && Files.exists(target)) throw new FileAlreadyExistsException(target.toString());
        // A failed attempt from this process is retried from the original memory head.
        retrySharing(()->{
            try(var file=FileChannel.open(tmp,CREATE,WRITE,TRUNCATE_EXISTING)) {
                var buffer=ByteBuffer.wrap(bytes);
                while(buffer.hasRemaining()) file.write(buffer);
                file.force(true);
            }
        });
        // Retry only the rename; the original bytes have already been forced to this .part file.
        retrySharing(()->{
            if(replace) Files.move(tmp,target,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            else Files.move(tmp,target,StandardCopyOption.ATOMIC_MOVE);
        });
    }
    private static final int[] SHARE_WAIT_MS={20,50,100,200,400,800};
    @FunctionalInterface interface FileOperation { void run() throws IOException; }
    static boolean windowsSharing(IOException failure) {
        if(java.io.File.separatorChar!='\\' || !(failure instanceof FileSystemException fs)) return false;
        if(fs instanceof AccessDeniedException) return true;
        // Windows ERROR_SHARING_VIOLATION may be reported as a generic, localized FileSystemException.
        String reason=Objects.toString(fs.getReason(),"").toLowerCase(Locale.ROOT);
        return reason.contains("being used by another process") || reason.contains("sharing violation")
                || reason.contains("另一个程序正在使用") || reason.contains("另一个进程正在使用") || reason.contains("共享冲突");
    }
    static void retrySharing(FileOperation op) throws IOException {
        for(int attempt=0;;attempt++) {
            try { op.run(); return; }
            catch(IOException denied) {
                if(!windowsSharing(denied) || attempt>=SHARE_WAIT_MS.length) throw denied;
                try { Thread.sleep(SHARE_WAIT_MS[attempt]); }
                catch(InterruptedException interrupted) {
                    Thread.currentThread().interrupt(); denied.addSuppressed(interrupted); throw denied;
                }
            }
        }
    }
    @PreDestroy @Override public void close() throws IOException {
        synchronized(this) { closed=true; }
        workers.unregister(WORKER);
        try {
            while(stagingCount()>0) persist();
        } catch (RuntimeException failure) {
            synchronized (this) {
                log.error("PLC 历史队列关闭时仍有 {} 批已读数据未保全，首批 {}，末批 {}，最近落盘 {}",
                        intake.size(), Identity.of(intake.getFirst()), Identity.of(intake.getLast()), lastDurable, failure);
            }
            throw failure;
        } finally {
            synchronized(writer) { synchronized(reader) { owner.release(); lockChannel.close(); } }
        }
    }
}
