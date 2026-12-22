package com.company.project.service.cleaning;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Objects;
import java.util.zip.GZIPOutputStream;

/** 仅由历史写入线程调用。一次只保留一个打开的文件，跨日和迟到补写均切换文件。
 * 每帧仍独立持久化。可选 gzip 每帧一个完整成员，解压后逐字节还原 JSONL。
 */
final class TravelJournal implements AutoCloseable {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(TravelJournal.class);
    private Path path;
    private Object identity;
    private FileChannel file;
    private long offset;
    private long lastReport = System.nanoTime(), frames, rawBytes, writtenBytes, slowest;

    void append(Path target, byte[] json, boolean gzip) throws IOException {
        long start = System.nanoTime();
        byte[] bytes;
        if (gzip) {
            var buffer = new ByteArrayOutputStream(1024);
            try (var member = new GZIPOutputStream(buffer)) {
                member.write(json);
                member.write('\n');
            }
            bytes = buffer.toByteArray();
        } else {
            bytes = java.util.Arrays.copyOf(json, json.length+1);
            bytes[json.length]='\n';
        }
        try {
            open(target);
            try {
                var data = ByteBuffer.wrap(bytes);
                while (data.hasRemaining()) file.write(data);
                file.force(true);
                offset += bytes.length;
            } catch (IOException failure) {
                // 只撤销本次未确认的追加，前面已确认的字节始终保留。
                try { file.truncate(offset); file.force(true); }
                catch (IOException rollback) { failure.addSuppressed(rollback); }
                throw failure;
            }
        } catch (IOException failure) {
            try { close(); } catch (IOException closing) { failure.addSuppressed(closing); }
            throw failure;
        }
        frames++;
        rawBytes += json.length + 1L;
        writtenBytes += bytes.length;
        long now = System.nanoTime();
        slowest = Math.max(slowest, now-start);
        if (now-lastReport >= 60_000_000_000L) {
            log.info("行程写盘 批次={} 原文字节={} 写入字节={} 最慢毫秒={} 文件={}",
                    frames,rawBytes,writtenBytes,slowest/1_000_000L,path.getFileName());
            lastReport=now;
            frames=rawBytes=writtenBytes=slowest=0;
        }
    }

    private void open(Path target) throws IOException {
        if (target.equals(path) && file != null && file.isOpen()) {
            var current = Files.readAttributes(target,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
            if (!current.isRegularFile() || !Objects.equals(identity,current.fileKey()) || file.size()!=offset)
                throw new IOException("行程文件被外部替换或修改，需核对 "+target);
            return;
        }
        close();
        Files.createDirectories(target.getParent());
        file=FileChannel.open(target,StandardOpenOption.CREATE,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS);
        var attr=Files.readAttributes(target,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
        identity=attr.fileKey();
        offset=file.size();
        file.position(offset);
        path=target;
    }

    boolean writing(Path target) { return target.equals(path) && file!=null && file.isOpen(); }

    @Override public void close() throws IOException {
        if (file!=null) {
            var previous=file;
            file=null;
            previous.close();
        }
    }
}
