package com.company.project.service.cleaning;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.*;
import java.time.LocalDate;
import java.util.*;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** 仅遍历已知的采样子目录。旧版检查点和绝对文件指针仍使用其原有路径。 */
final class EvidenceLayout {
    private EvidenceLayout() {}
    private static final Set<String> DATED=Set.of("travel","detail","window","candidate","late");
    private static final Set<String> FLAT=Set.of("owned","round-segment");
    static Path destination(Path root,String group,LocalDate date,String file) {
        if (!(date==null?FLAT:DATED).contains(group) || !file.startsWith(group+"-")
                || file.contains("/") || file.contains("\\") || file.contains(".."))
            throw new IllegalArgumentException("采样类型或文件名无效");
        try {
            var dir=root.resolve(group);
            if(date!=null)dir=dir.resolve(date.toString());
            if(Files.notExists(root,NOFOLLOW_LINKS))Files.createDirectories(root);
            requireDirectory(root);
            for(var part:root.relativize(dir)) {
                root=root.resolve(part);
                if(Files.notExists(root,NOFOLLOW_LINKS)){
                    try{Files.createDirectory(root);}catch(FileAlreadyExistsException concurrent){/* 下方复核 */}
                }
                requireDirectory(root);
            }
            var path=dir.resolve(file);
            if(Files.isSymbolicLink(path))throw new IOException("拒绝写入采样链接");
            return path;
        }catch(IOException e){throw new UncheckedIOException("采样分目录不可用",e);}
    }
    private static void requireDirectory(Path path)throws IOException{
        if(!Files.isDirectory(path,NOFOLLOW_LINKS))throw new IOException("采样目录不是实际目录 "+path);
    }
    static boolean authorized(Path root,Path file)throws IOException {
        var dir=file.getParent();
        if(!dir.startsWith(root)||!dir.equals(dir.toRealPath()))return false;
        if(dir.equals(root))return true;
        var name=file.getFileName().toString();
        if(dir.equals(root.resolve("owned")))return name.startsWith("owned-");
        if(!root.equals(dir.getParent().getParent()))return false;
        String kind=dir.getParent().getFileName().toString();
        return ("travel".equals(kind)||"detail".equals(kind)) && name.startsWith(kind+"-"+dir.getFileName()+"-");
    }

    static List<Path> files(Path root,String... groups)throws IOException {
        var paths=new ArrayList<Path>();
        var seen=new HashSet<String>();
        try(var entries=Files.list(root)){
            for(var p:entries.toList()){
                paths.add(p);
                seen.add(p.getFileName().toString());
            }
        }
        for(String group:groups){
            Path dir=root.resolve(group);
            if(Files.notExists(dir,NOFOLLOW_LINKS))continue;
            requireDirectory(dir);
            if(FLAT.contains(group))collect(dir,group,paths,seen);
            else if(DATED.contains(group)){
                try(var days=Files.list(dir)){
                    for(var day:days.toList()){
                        if(!day.getFileName().toString().matches("\\d{4}-\\d{2}-\\d{2}"))throw new IOException("无法识别采样日期目录 "+day);
                        requireDirectory(day);
                        collect(day,group,paths,seen);
                    }
                }
            }else throw new IOException("未知采样目录");
        }
        paths.sort(Comparator.naturalOrder());
        return paths;
    }
    private static void collect(Path dir,String group,List<Path> paths,Set<String> seen)throws IOException{
        try(var entries=Files.newDirectoryStream(dir)){
            for(Path file:entries){
                String name=file.getFileName().toString();
                if(!Files.isRegularFile(file,NOFOLLOW_LINKS)||!name.startsWith(group+"-")
                        || (group.equals("travel")||group.equals("detail"))&&!name.startsWith(group+"-"+dir.getFileName()+"-")
                        || !seen.add(name))throw new IOException("采样文件重复、类型或位置异常 "+file);
                paths.add(file);
            }
        }
    }
    static List<Path> maintenance(Path root)throws IOException {
        return files(root,"travel","detail","owned","window");
    }
}
