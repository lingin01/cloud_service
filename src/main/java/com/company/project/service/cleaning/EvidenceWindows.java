package com.company.project.service.cleaning;

import com.company.project.repository.cleaning.EvidenceCommitCheck.Acquisition;
import com.company.project.repository.cleaning.EvidenceCommitCheck.Axis;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import static com.company.project.service.cleaning.EvidenceDay.check;
import static com.company.project.service.cleaning.EvidenceDay.text;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** 按来源、会话、序号和轴匹配落盘的米段决定。窗口文件仅用于复核，不随原件清理。 */
final class EvidenceWindows {
    record Result(String segment,long mapping,Instant closed,boolean selected) {}
    private final Map<Path,EvidenceArchive.File> files=new HashMap<>();

    private static boolean window(Path path) {
        String name=path.getFileName().toString();
        return name.startsWith("window-") && name.endsWith(".json");
    }

    Map<Axis,Result> read(List<Path> paths,ObjectReader reader,Map<String,Acquisition> keys)throws IOException {
        var results=new HashMap<Axis,Result>();
        for(Path path:paths) {
            if(!window(path))continue;
            var before=EvidenceArchive.stat(path);
            byte[] bytes;
            try(var input=Files.newInputStream(path,NOFOLLOW_LINKS)){ bytes=input.readAllBytes(); }
            var file=new EvidenceArchive.File(path,before,HexFormat.of().formatHex(EvidenceArchive.sha().digest(bytes)));
            file.unchanged();
            files.put(path,file);
            JsonNode root=reader.readTree(bytes);
            String source=text(root,"source"),task=text(root,"task");
            check(UUID.fromString(task).toString().equals(task) && path.getFileName().toString().equals("window-"+task+".json")
                    && root.path("windows").isArray(),"米段决定文件身份异常");
            for(var entry:root.get("windows")) {
                for(String field:List.of("selected","declined")) {
                    check(entry.path(field).isArray(),"米段决定缺少入选或舍弃名单");
                    for(var value:entry.get(field)) {
                        check(value.isTextual(),"米段决定采集键异常");
                        var key=keys.get(source+"/"+value.textValue());
                        if(key==null)continue;
                        var slot=entry.path("slot");
                        var mapping=entry.path("mappingVersion");
                        check(slot.isIntegralNumber() && slot.canConvertToInt() && slot.intValue()>=1 && slot.intValue()<=4
                                && mapping.isIntegralNumber() && mapping.canConvertToLong()
                                && Set.of("COMPLETE","PARTIAL","INTERRUPTED").contains(text(entry,"reason")),
                                "米段决定轴号、映射或结束原因异常");
                        var result=new Result(text(entry,"segment"),mapping.longValue(),Instant.parse(text(root,"observedAt")),
                                field.equals("selected"));
                        check(results.putIfAbsent(new Axis(key,slot.intValue()),result)==null,"候选轴有重复或冲突的米段决定");
                    }
                }
            }
        }
        return results;
    }

    void verify(List<Path> paths)throws IOException {
        for(var path:paths)if(window(path))check(files.containsKey(path),"核验期间新增米段决定");
        for(var file:files.values())file.verify();
    }
}
