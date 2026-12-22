package com.company.project.info.buffer.plc;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.commons.compress.archivers.tar.*;
import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.zip.*;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.*;

/** Publish a portable archive before retiring any original. A pending receipt makes interruption resumable. */
final class PlcSegmentArchive {
    static final ZoneId BJ=ZoneId.of("Asia/Shanghai");
    static final int MAX_FILES=2048;
    static final long MAX_BYTES=32L*1024*1024;
    static final String MANIFEST="manifest.json";
    record Part(Path path,long first,long last,long size) {}
    record Entry(String name,long size,String sha256) {}
    record Span(String source,String session,long firstSequence,long lastSequence,String firstTime,String lastTime) {}
    record Manifest(int version,List<Entry> entries,List<Span> sources,List<String> sampledDays) {}
    record Receipt(String day,String name,String sha256,long completedMs) {}
    record Result(Path file,int removed,long bytes,Manifest manifest,String sha256) {}
    private final PlcHistorySpool spool;
    private final ObjectMapper mapper;
    private final Path root,pending;
    private final BooleanSupplier active;

    PlcSegmentArchive(PlcHistorySpool spool,ObjectMapper mapper,Path root,BooleanSupplier active){
        this.spool=spool;this.mapper=mapper;this.root=root;this.active=active;
        pending=root.resolve("pending.json");
    }

    static void directory(Path path) throws IOException {
        Files.createDirectories(path);
        if(!Files.isDirectory(path,NOFOLLOW_LINKS))throw new IOException("归档路径不是普通目录 "+path);
    }
    static void force(Path file) throws IOException {
        try(var channel=FileChannel.open(file,WRITE)){channel.force(true);}
    }
    static void syncDirectory(Path dir) throws IOException {
        // Windows does not expose directory handles via FileChannel.
        if(File.separatorChar!='/')return;
        try(var channel=FileChannel.open(dir,READ)){channel.force(true);}
    }
    static void publish(Path file,byte[] bytes) throws IOException {
        var tmp=Files.createTempFile(file.getParent(),"write-",".tmp");
        Files.write(tmp,bytes,WRITE);
        force(tmp);
        Files.move(tmp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        syncDirectory(file.getParent());
    }
    static Part part(Path path,long size){
        var m=PlcHistorySpool.FILE.matcher(path.getFileName().toString());
        if(!m.matches())return null;
        try {
            long first=Long.parseLong(m.group(1)),last=Long.parseLong(m.group(2));
            return first>0 && last>=first && last-first<PlcHistorySpool.SEGMENT ? new Part(path,first,last,size):null;
        } catch(NumberFormatException invalid){return null;}
    }
    static boolean held(Path file){
        return !Files.notExists(file.resolveSibling(file.getFileName()+".keep"),NOFOLLOW_LINKS);
    }
    static boolean protectedPack(Path file){
        Path day=file.getParent();
        if(!Files.isDirectory(day,NOFOLLOW_LINKS) || !Files.isDirectory(day.getParent(),NOFOLLOW_LINKS))return true;
        return held(file) || !Files.notExists(day.resolve(".keep"),NOFOLLOW_LINKS)
                || !Files.notExists(day.getParent().resolve(".keep"),NOFOLLOW_LINKS);
    }
    static BasicFileAttributes attributes(Path file)throws IOException{
        return Files.readAttributes(file,BasicFileAttributes.class,NOFOLLOW_LINKS);
    }
    static boolean unchanged(Path file,BasicFileAttributes before)throws IOException{
        var after=attributes(file);
        return before.isRegularFile() && after.isRegularFile() && Objects.equals(before.fileKey(),after.fileKey())
                && before.size()==after.size() && before.lastModifiedTime().equals(after.lastModifiedTime());
    }
    private void checkActive() throws IOException {
        if(!active.getAsBoolean() || !spool.maintenanceReady())throw new IOException("队列繁忙或正在停止，保留未处理文件");
    }
    private static MessageDigest digest(){
        try{return MessageDigest.getInstance("SHA-256");}
        catch(NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
    }
    static String hash(Path file) throws IOException {
        if(!Files.isRegularFile(file,NOFOLLOW_LINKS))throw new IOException("拒绝非普通文件 "+file);
        var digest=digest();
        try(var in=new DigestInputStream(Files.newInputStream(file,NOFOLLOW_LINKS),digest)){
            in.transferTo(OutputStream.nullOutputStream());
        }
        return HexFormat.of().formatHex(digest.digest());
    }
    static String hash(byte[] data){return HexFormat.of().formatHex(digest().digest(data));}
    private static void append(TarArchiveOutputStream out,String name,byte[] bytes) throws IOException {
        var entry=new TarArchiveEntry(name);
        entry.setSize(bytes.length);
        out.putArchiveEntry(entry);out.write(bytes);out.closeArchiveEntry();
    }

    Result pack(List<Part> batch,Instant now,long through) throws IOException {
        checkActive();
        long bytes=batch.stream().mapToLong(Part::size).sum();
        if(batch.isEmpty() || batch.size()>MAX_FILES || bytes>MAX_BYTES || !Files.notExists(pending,NOFOLLOW_LINKS))
            throw new IOException("归档批次超限或上次归档尚未核对");
        if(Files.getFileStore(root).getUsableSpace()-bytes-8L*1024*1024<spool.reserveBytes())
            throw new IOException("归档空间不足，优先保留采集空间");
        batch.sort(Comparator.comparingLong(Part::first));
        var local=now.atZone(BJ);
        Path dir=root.resolve(local.toLocalDate().toString());
        directory(dir);
        Path tmp=Files.createTempFile(dir,"packing-",".tmp");
        var entries=new ArrayList<Entry>();
        var spans=new LinkedHashMap<List<String>,Span>();
        var days=new TreeSet<String>();
        try(var gzip=new GZIPOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp)));
                var out=new TarArchiveOutputStream(gzip)){
            long previous=0;
            for(var part:batch){
                checkActive();
                var file=part.path();
                if(part.first()<=previous || part.last()>through || held(file) || !Files.isRegularFile(file,NOFOLLOW_LINKS))
                    throw new IOException("分段范围或保留状态变化 "+file);
                previous=part.last();
                byte[] data=Files.readAllBytes(file);
                if(data.length!=part.size())throw new IOException("分段长度变化 "+file);
                var block=spool.archiveBlock(data,part.first(),part.last());
                for(var message:block.rows()){
                    var id=PlcHistorySpool.Identity.of(message);
                    days.add(id.sampledAt().atZone(BJ).toLocalDate().toString());
                    var key=List.of(id.source(),id.session());
                    var first=spans.get(key);
                    spans.put(key,new Span(id.source(),id.session(),first==null?id.sequence():first.firstSequence(),
                            id.sequence(),first==null?id.sampledAt().toString():first.firstTime(),id.sampledAt().toString()));
                }
                var name=file.getFileName().toString();
                append(out,name,data);
                entries.add(new Entry(name,data.length,hash(data)));
            }
            append(out,MANIFEST,mapper.writeValueAsBytes(new Manifest(1,entries,List.copyOf(spans.values()),List.copyOf(days))));
        } catch(IOException|RuntimeException failure){
            Files.deleteIfExists(tmp); // Only our unpublished temporary file. All originals still exist.
            throw failure;
        }
        force(tmp);
        String source=spans.size()==1?spans.values().iterator().next().source():"mixed";
        source=source.replaceAll("[^a-zA-Z0-9_-]","_");
        String name=local.format(DateTimeFormatter.ofPattern("uuuu-MM-dd_HHmmss"))+"_PLC原始队列_"
                +source.substring(0,Math.min(40,source.length()))+"_"+batch.get(0).first()+"-"+batch.get(batch.size()-1).last()
                +"_"+UUID.randomUUID().toString().substring(0,8)+".tar.gz";
        Path file=dir.resolve(name);
        if(!Files.notExists(file,NOFOLLOW_LINKS))throw new FileAlreadyExistsException(file.toString());
        Files.move(tmp,file,StandardCopyOption.ATOMIC_MOVE);
        syncDirectory(dir);
        var receipt=new Receipt(dir.getFileName().toString(),name,hash(file),now.toEpochMilli());
        publish(pending,mapper.writeValueAsBytes(receipt));
        return resume(through,now);
    }

    // Read every byte, including the gzip checksum. Never extract an archive pathname directly.
    Manifest verify(Path file,String expected) throws IOException {
        if(!hash(file).equals(expected))throw new IOException("压缩包摘要不符 "+file);
        var actual=new ArrayList<Entry>();
        Manifest manifest=null;
        long bytes=0,previous=0;
        try(var gzip=new GZIPInputStream(new BufferedInputStream(Files.newInputStream(file,NOFOLLOW_LINKS)));
                var in=new TarArchiveInputStream(gzip)){
            TarArchiveEntry item;
            while((item=in.getNextEntry())!=null){
                if(!item.isFile() || item.isLink() || item.isSymbolicLink() || !item.isCheckSumOK() || manifest!=null)
                    throw new IOException("归档条目异常");
                String name=item.getName();
                if(MANIFEST.equals(name)){
                    if(item.getSize()>8*1024*1024)throw new IOException("清单过大");
                    manifest=mapper.readValue(in.readAllBytes(),Manifest.class);
                    continue;
                }
                var part=part(Path.of(name),item.getSize());
                if(part==null || !name.equals(part.path().getFileName().toString()) || part.first()<=previous
                        || actual.size()>=MAX_FILES || item.getSize()<1 || item.getSize()>MAX_BYTES-bytes)
                    throw new IOException("分段名称、大小或顺序异常");
                previous=part.last();bytes+=item.getSize();
                byte[] data=in.readAllBytes();
                if(data.length!=item.getSize())throw new EOFException(name);
                actual.add(new Entry(name,data.length,hash(data)));
            }
            if(gzip.read()!=-1)throw new IOException("压缩包尾部存在额外内容");
        }
        if(manifest==null || manifest.version()!=1 || actual.isEmpty() || !actual.equals(manifest.entries())
                || manifest.sources()==null || manifest.sources().isEmpty() || manifest.sampledDays()==null || manifest.sampledDays().isEmpty())throw new IOException("解压结果与清单不一致");
        return manifest;
    }

    Result resume(long through,Instant now) throws IOException {
        if(Files.notExists(pending,NOFOLLOW_LINKS))return null;
        if(!Files.isRegularFile(pending,NOFOLLOW_LINKS))throw new IOException("待核对标记异常");
        var receipt=mapper.readValue(pending.toFile(),Receipt.class);
        Path dir=root.resolve(LocalDate.parse(receipt.day()).toString());
        if(!Files.isDirectory(dir,NOFOLLOW_LINKS) || !receipt.name().matches("[a-zA-Z0-9_原始队列-]+[.]tar[.]gz"))
            throw new IOException("待核对归档路径异常");
        Path file=dir.resolve(receipt.name());
        var originalArchive=attributes(file);
        var manifest=verify(file,receipt.sha256());
        int removed=0;
        long confirmed=spool.confirmedThrough();
        for(var entry:manifest.entries()){
            checkActive();
            var original=spool.directory().resolve(entry.name());
            Part p=part(original,entry.size());
            if(p==null || p.last()>through || p.last()>=confirmed || protectedPack(file))
                throw new IOException("分发或归档状态待核对 "+file);
            if(Files.notExists(original,NOFOLLOW_LINKS))continue; // Already retired before an interruption.
            if(held(original))continue;
            var before=Files.readAttributes(original,BasicFileAttributes.class,NOFOLLOW_LINKS);
            if(!before.isRegularFile() || before.size()!=entry.size() || !hash(original).equals(entry.sha256()))
                throw new IOException("原件与归档不符 "+original);
            var after=Files.readAttributes(original,BasicFileAttributes.class,NOFOLLOW_LINKS);
            if(!after.isRegularFile() || !Objects.equals(before.fileKey(),after.fileKey())
                    || !before.lastModifiedTime().equals(after.lastModifiedTime()) || after.size()!=before.size()
                    || !unchanged(file,originalArchive) || held(original) || protectedPack(file)
                    || !Files.notExists(spool.directory().resolve(".keep"),NOFOLLOW_LINKS))
                throw new IOException("核验期间文件状态变化 "+original);
            Files.delete(original);
            removed++;
        }
        syncDirectory(spool.directory());
        checkActive();
        if(!unchanged(file,originalArchive))throw new IOException("归档已变化");
        receipt=new Receipt(receipt.day(),receipt.name(),receipt.sha256(),Math.max(now.toEpochMilli(),receipt.completedMs()));
        publish(dir.resolve(receipt.name()+".verified.json"),mapper.writeValueAsBytes(receipt));
        Files.delete(pending);
        syncDirectory(root);
        return new Result(file,removed,Files.size(file),manifest,receipt.sha256());
    }
}
