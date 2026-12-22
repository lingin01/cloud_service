package com.company.project.service.cleaning;

import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.*;
import java.util.*;
import java.util.zip.*;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** 按天封存原始字节，包括多成员 gzip。实际解压校验每个成员，不依赖外部成功标志。 */
final class EvidenceArchive {
    record Identity(Object key,long bytes,java.nio.file.attribute.FileTime created,
                    java.nio.file.attribute.FileTime modified) {}
    record File(Path path, Identity identity, String sha) {
        String name(){return path.getFileName().toString();}
        void unchanged() throws IOException {
            if(!identity.equals(stat(path))) throw new IOException("原件已变化 "+name());
        }
        void verify() throws IOException {
            unchanged();
            if(!sha.equals(digest(path))) throw new IOException("原件摘要已变化 "+name());
            unchanged();
        }
    }
    static Identity stat(Path path)throws IOException {
        var a=Files.readAttributes(path,BasicFileAttributes.class,NOFOLLOW_LINKS);
        if(!a.isRegularFile() || a.size()==0 || !path.toRealPath().equals(path.toAbsolutePath().normalize()))
            throw new IOException("路径非普通文件或为空 "+path.getFileName());
        return new Identity(a.fileKey(),a.size(),a.creationTime(),a.lastModifiedTime());
    }

    static MessageDigest sha() {
        try{return MessageDigest.getInstance("SHA-256");}
        catch(NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
    }
    static String digest(Path path)throws IOException {
        try(var in=Files.newInputStream(path,NOFOLLOW_LINKS)){
            return transfer(in,OutputStream.nullOutputStream(),Files.size(path));
        }
    }
    private static String transfer(InputStream in,OutputStream out,long length)throws IOException {
        MessageDigest hash=sha();
        byte[] block=new byte[128*1024];
        long total=0;
        for(int n;(n=in.read(block))!=-1;){
            if(Thread.currentThread().isInterrupted()) throw new InterruptedIOException("归档已中止");
            if((total+=n)>length) throw new IOException("文件超过预期长度");
            hash.update(block,0,n);
            out.write(block,0,n);
        }
        if(total!=length) throw new IOException("文件长度不符");
        return HexFormat.of().formatHex(hash.digest());
    }

    // 无覆盖发布。任何已有包均须重新解压核对，损坏时保留原件和旧包。
    static void publish(Path target,List<File> files)throws IOException {
        if(!Files.notExists(target,NOFOLLOW_LINKS)){ verify(target,files); return; }
        var temp=Files.createTempFile(target.getParent(),".evidence-",".part");
        try {
            try(var out=new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(temp,NOFOLLOW_LINKS)))) {
                for(var file:files) {
                    file.unchanged();
                    out.putNextEntry(new ZipEntry(file.name()));
                    try(var in=Files.newInputStream(file.path(),NOFOLLOW_LINKS)) {
                        if(!file.sha().equals(transfer(in,out,file.identity().bytes())))
                            throw new IOException("复制中原件内容已变化");
                    }
                    out.closeEntry();
                    file.unchanged();
                }
            }
            try(var channel=FileChannel.open(temp,StandardOpenOption.WRITE)){channel.force(true);}
            verify(temp,files);
            Files.move(temp,target);
        } finally { Files.deleteIfExists(temp); }
    }

    static void verify(Path zip,List<File> files)throws IOException {
        Identity before=stat(zip);
        try(var archive=new ZipFile(zip.toFile())) {
            if(archive.size()!=files.size() || files.isEmpty()) throw new IOException("归档文件数量不符");
            for(var item:files) {
                var entry=archive.getEntry(item.name());
                if(entry==null || entry.isDirectory() || entry.getSize()!=item.identity().bytes())
                    throw new IOException("缺少归档成员或长度不符 "+item.name());
                try(var stream=archive.getInputStream(entry)) {
                    if(!item.sha().equals(transfer(stream,OutputStream.nullOutputStream(),entry.getSize())))
                        throw new IOException("解压摘要不符 "+item.name());
                }
            }
        }
        if(!stat(zip).equals(before)) throw new IOException("校验期间归档被替换");
    }

    static void independent(Path source,Path primary,Path backup)throws IOException {
        var store=Files.getFileStore(backup);
        if(store.equals(Files.getFileStore(source)) || store.equals(Files.getFileStore(primary))
                || Files.isSameFile(primary,backup))
            throw new IOException("独立备份必须位于独立存储，不能使用同盘副本");
    }
}
