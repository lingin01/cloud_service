package com.company.project.service.diagnostics;

import com.company.project.info.thread.core.BackgroundWorkerRegistrar;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.util.HtmlUtils;
import java.io.IOException;
import java.nio.file.*;
import java.time.*;
import java.util.*;

/** 本机只读入口。仅列当天和前一天的文件，不复制采样、不改变备份和恢复路径。 */
@Component
@ConditionalOnProperty(prefix="cleaning.history",name="runtime-enabled",havingValue="true")
final class FieldMaintenanceIndex {
    private static final String WORKER="field-maintenance-index";
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(FieldMaintenanceIndex.class);
    private final Path logs,csv;
    private final BackgroundWorkerRegistrar workers;
    private Instant retryNotice=Instant.MIN;
    FieldMaintenanceIndex(@Value("${SMARTWASH_LOG_DIR:./logs}") String logs,
                          @Value("${cleaning.diagnostics.csv-directory:var/round-diagnostics}") String csv,
                          BackgroundWorkerRegistrar workers) {
        this.logs=Path.of(logs).toAbsolutePath().normalize();
        this.csv=Path.of(csv).toAbsolutePath().normalize();
        this.workers=workers;
    }
    @PostConstruct void start(){workers.registerDedicatedPeriodic(WORKER,this::refresh,Duration.ofSeconds(30));}
    @PreDestroy void stop(){workers.unregister(WORKER);}
    void refresh(){
        LocalDate day=LocalDate.now(ZoneId.of("Asia/Shanghai"));
        for (var date:List.of(day,day.minusDays(1))) {
            try { index(date); }
            catch (IOException|RuntimeException e) {
                if (Instant.now().isAfter(retryNotice)) {
                    LOG.warn("维护索引更新失败，保留原文件 {}",date,e);
                    retryNotice=Instant.now().plusSeconds(300);
                }
            }
        }
    }
    private static List<Path> files(Path dir,String glob) throws IOException {
        if (!Files.isDirectory(dir)) return List.of();
        var result=new ArrayList<Path>();
        try(var list=Files.newDirectoryStream(dir,glob)){list.forEach(result::add);}
        Collections.sort(result);
        return result;
    }
    private static void link(StringBuilder html,Path root,Path path,String title) {
        if (!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)) return;
        var uri=path.toUri();
        String href=uri.toASCIIString();
        if (Objects.equals(root.getRoot(),path.getRoot())) {
            try {href=new java.net.URI(null,null,root.relativize(path).toString().replace('\\','/'),null).toASCIIString();}
            catch(java.net.URISyntaxException ignored){ /* 保留绝对文件链接 */ }
        }
        html.append("<li><a href='").append(HtmlUtils.htmlEscape(href)).append("'>")
                .append(HtmlUtils.htmlEscape(title)).append("</a></li>");
    }
    void index(LocalDate date) throws IOException {
        var root=logs.resolve("运行资料").resolve(date.toString());
        var out=root.resolve(date+"_现场记录.html");
        var html=new StringBuilder("<!doctype html><meta charset=utf-8><title>现场记录</title>"
                +"<style>body{max-width:860px;margin:3em auto;font:17px/1.8 sans-serif;color:#163750}a{color:#065c88}</style><h1>")
                .append(date).append(" 现场记录</h1><p>北京时间。链接打开原文件。跨日运行请同时查看开轮日。"
                        +"未列出文件时，请核对服务目录、记录开关和写入状态。</p><h2>运维阅读</h2><ul>");
        for(var file:files(root,date+"_*.log"))link(html,root,file,file.getFileName().toString());
        html.append("</ul><p>现场行为记录每轮启动、异常、恢复与小结。通信和入库状态见系统运行。日志按写入日分卷，正文保留观测时间。</p><h2>原始追溯与技术日志</h2><ul>");
        for(var file:files(logs.resolve("技术资料").resolve(date.toString()),date+"_*明细.*.log"))link(html,root,file,file.getFileName().toString());
        link(html,root,logs.resolve("plc-events").resolve(date+".log"),date+" PLC 点位变化与通信");
        for (var file:files(logs,"*"+date+"*.log")) {
            var name=file.getFileName().toString();
            String kind=name.startsWith("page-activity-")?"页面操作":name.startsWith("iot-platform-error-")?"系统错误":
                    name.startsWith("iot-platform-")?"运行与入库":null;
            if (kind!=null) link(html,root,file,kind+" · "+name);
        }
        for (var file:files(root,"*.log")) if(!file.getFileName().toString().startsWith(date+"_")) link(html,root,file,file.getFileName().toString());
        html.append("</ul><h2>逐轮采样</h2><ul>");
        for (var source:files(csv,"source-*")) {
            if (Files.isSymbolicLink(source)) continue;
            var dir=source.resolve(date.toString());
            var index=dir.resolve("round-index.tsv");
            var names=new HashMap<String,String>();
            if (Files.isRegularFile(index)) {
                for (String line:Files.readAllLines(index)) {
                    var pair=line.split("\t",2);
                    if (pair.length==2) names.put(pair[1],pair[0]);
                }
            }
            for (var file:files(dir,"*.csv")) {
                String name=file.getFileName().toString();
                link(html,root,file,name+" · 逐轮采样 · "+source.getFileName()+" · "+names.getOrDefault(name,"待核对轮号"));
            }
        }
        String content=html.append("</ul>").toString();
        if (Files.isRegularFile(out) && Files.readString(out).equals(content)) return;
        Files.createDirectories(root);
        Path tmp=Files.createTempFile(root,"index-",".tmp");
        try {
            Files.writeString(tmp,content);
            try { Files.move(tmp,out,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING); }
            catch(AtomicMoveNotSupportedException ex){Files.move(tmp,out,StandardCopyOption.REPLACE_EXISTING);}
        } finally { Files.deleteIfExists(tmp); }
    }
}
