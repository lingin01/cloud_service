package com.company.project.service.cleaning;
import com.company.project.infrastructure.logging.MaintenanceLog;

import com.company.project.domain.bo.plc.FieldPointLog;
import com.company.project.domain.bo.plc.FieldFaultSignals;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;

import static java.nio.file.StandardOpenOption.*;

/** 分发线程暂存事件。新旧队列都以每日文件刷盘为交付凭据。 */
@Component
@ConditionalOnProperty(prefix="cleaning.history",name="runtime-enabled",havingValue="true")
final class FieldEventJournal {
    private static final ZoneId ZONE=ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter TIME=DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSS").withZone(ZONE);
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(FieldEventJournal.class);
    private static final org.slf4j.Logger outputs=org.slf4j.LoggerFactory.getLogger("smartwash.cutover.outputs");
    private final ObjectMapper mapper;
    private final Path inbox, logs;
    private final FieldReading reading=new FieldReading();
    private Path indexed;
    // 损坏文件保留原位。轮转扫描游标，避免排在前面的坏文件长期遮住后续记录。
    private Path resumeAfter;
    private long length;
    private Instant nextBacklogNotice=Instant.MIN, nextFailureNotice=Instant.MIN, nextMalformedNotice=Instant.MIN;
    private final Set<String> written=new HashSet<>();

    FieldEventJournal(ObjectMapper mapper,
            @Value("${cleaning.history.spool-directory:var/history-inbox}") String root,
            @Value("${SMARTWASH_LOG_DIR:./logs}") String logRoot) {
        this.mapper=mapper;
        inbox=Path.of(root,"plc-events");
        logs=Path.of(logRoot,"plc-events");
    }

    private static String key(FieldPointLog e) {
        try {
            String id=String.join("\0",e.sourceCode(),e.session(),Long.toString(e.sequence()),e.kind());
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(id.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    void enqueue(FieldPointLog event) {
        try {
            Files.createDirectories(inbox);
            Path target=inbox.resolve(String.format(Locale.ROOT,"%019d-%019d-%s-text.json",
                    event.observedAt().toEpochMilli(),event.sequence(),key(event)));
            if (Files.isRegularFile(target)) return;
            Path tmp=Files.createTempFile(inbox,"pending-",".tmp");
            try {
                try (FileChannel out=FileChannel.open(tmp,WRITE)) {
                    writeFully(out,mapper.writeValueAsBytes(event));
                }
                Files.move(tmp,target,StandardCopyOption.ATOMIC_MOVE);
            } finally { Files.deleteIfExists(tmp); }
        } catch (IOException ex) { throw new UncheckedIOException("PLC 事件暂存失败，待重试 "+event.sourceCode(),ex); }
    }

    private static void writeFully(FileChannel out,byte[] bytes) throws IOException {
        var data=ByteBuffer.wrap(bytes);
        while (data.hasRemaining()) out.write(data);
        out.force(true);
    }

    boolean settledForArchive(){
        if(Files.notExists(inbox,LinkOption.NOFOLLOW_LINKS))return true;
        if(!Files.isDirectory(inbox,LinkOption.NOFOLLOW_LINKS))return false;
        try(var files=Files.newDirectoryStream(inbox)){
            return !files.iterator().hasNext();
        }catch(IOException failure){return false;}
    }

    void drain() {
        if (!Files.isDirectory(inbox)) return;
        try (var files=Files.list(inbox)) {
            var window=new PriorityQueue<Path>(32,Comparator.reverseOrder());
            long count=0;
            for (var it=files.iterator();it.hasNext();) {
                var file=it.next();
                if (!file.getFileName().toString().endsWith(".json")) continue;
                count++;
                if (resumeAfter!=null && file.compareTo(resumeAfter)<=0) continue;
                window.add(file);
                if (window.size()>32) window.remove();
            }
            var pending=window.stream().sorted().toList();
            resumeAfter=null;
            if (count>32 && !pending.isEmpty() && Instant.now().isAfter(nextBacklogNotice)) {
                log.warn("PLC 事件待写 {} 条，本批首文件 {}",count,pending.get(0).getFileName());
                nextBacklogNotice=Instant.now().plusSeconds(60);
            }
            boolean damaged=false;
            for (Path file:pending) {

                FieldPointLog event;
                try {
                    event=mapper.readValue(file.toFile(),FieldPointLog.class);
                } catch (com.fasterxml.jackson.core.JsonProcessingException malformed) {
                    damaged=true;
                    // 保留原件供维护人员核对，单个损坏文件不能阻塞其后的正常事件。
                    if (Instant.now().isAfter(nextMalformedNotice)) {
                        log.error("PLC 事件文件无法解析，原件保留，请核对 {}",file);
                        nextMalformedNotice=Instant.now().plusSeconds(60);
                    }
                    continue;
                }
                // 旧队列不带 -text 后缀，也必须完整落盘后才能确认。
                append(event);
                Files.delete(file);
            }
            if (damaged && pending.size()==32) resumeAfter=pending.get(31);
        } catch (IOException|RuntimeException ex) {
            if (Instant.now().isAfter(nextFailureNotice)) {
                log.error("PLC 事件待写文件已保留，下次重试 {}",inbox,ex);
                nextFailureNotice=Instant.now().plusSeconds(60);
            }
        }
    }

    private void append(FieldPointLog event) throws IOException {
        Files.createDirectories(logs);
        Path file=logs.resolve(event.observedAt().atZone(ZONE).toLocalDate()+".log");
        String id=key(event);
        long size=Files.exists(file)?Files.size(file):0;
        if (!file.equals(indexed) || size!=length) {
            indexed=null;
            written.clear();
            if (size>0) {
                // 以完整行尾的事件键识别已刷盘记录。中途断电的半行原位保留。
                try (var in=new RandomAccessFile(file.toFile(),"r")) {
                    in.seek(size-1);
                    if (in.read()!='\n') {
                        try (var out=FileChannel.open(file,APPEND)) {
                            writeFully(out," [尾行待核]\n".getBytes(StandardCharsets.UTF_8));
                        }
                    }
                }
                try (var reader=new BufferedReader(new InputStreamReader(Files.newInputStream(file),StandardCharsets.UTF_8))) {
                    reader.lines().filter(line->line.length()>=66 && line.charAt(line.length()-65)=='#')
                            .forEach(line->written.add(line.substring(line.length()-64)));
                }
            }
            length=Files.exists(file)?Files.size(file):0;
            indexed=file;
        }
        if (written.contains(id)) return;
        String line=describe(event,null).replaceAll("[\\p{Cntrl}]"," ");
        // 定期快照可能包含未进入变化摘要的分组原值、质量和换算依据。
        if ("POINT_SNAPSHOT".equals(event.kind())) line+=" POINT_SNAPSHOT "+mapper.writer()
                .without(com.fasterxml.jackson.databind.SerializationFeature.INDENT_OUTPUT).writeValueAsString(event);
        String text=line+" #"+id+"\n";
        try (var out=FileChannel.open(file,CREATE,APPEND)) {
            writeFully(out,text.getBytes(StandardCharsets.UTF_8));
            length=out.size();
            written.add(id);
        }
        // 仅在原始日志已写入且首次读到该点时，为本次进程提供接管证据。
        for (String y : firstOutputs(event))
            outputs.info("Y点初值已落盘 来源={} 版本={} 点位={} 时刻={}",event.sourceCode(),
                    event.mappingVersion(),y,event.observedAt().toEpochMilli());
        // 原始文件先确认。阅读副本故障不触发重复落盘。
        try {
            if(event.schedule()!=null)MaintenanceLog.schedule(event.sourceCode(),event.observedAt(),event.schedule());
            for(String message:reading.lines(event,null)){
                MaintenanceLog.FIELD_DETAIL.info("{} 事件键={}",message,id);
                if(event.schedule()!=null)continue;
                String daily=message.replace(event.sourceCode()+" 轮号未关联 ","");
                if("LINK".equals(event.kind()))MaintenanceLog.SYSTEM.info("{}",daily);
                else if(!daily.contains("首次读取") && !daily.contains("恢复后首次读取")
                        && (daily.contains("→") || daily.contains("故障") || daily.contains("参数回读"))){
                    MaintenanceLog.point(event.sourceCode(),daily);
                }
            }
        } catch(RuntimeException failure) {
            log.warn("现场阅读副本生成失败，原始记录已保留 {}",id,failure);
        }
    }

    static Set<String> firstOutputs(FieldPointLog e) {
        if (!"POINT_BASELINE".equals(e.kind()) && !"POINT_CHANGE".equals(e.kind())) return Set.of();
        Set<String> result=new TreeSet<>();
        for (var group:e.groups().values()) for (var p:group.points()) {
            String y=p.symbol();
            if (y==null || y.length()!=2 || y.charAt(0)!='Y' || y.charAt(1)<'0' || y.charAt(1)>'4') continue;
            var first=e.afterState().get(p.pointId());
            if (first!=null && !e.beforeState().containsKey(p.pointId())
                    && ("0".equals(first.rawValue()) || "1".equals(first.rawValue()))) result.add(y);
        }
        return result;
    }

    static String describe(FieldPointLog e,String run) {
        if (e.schedule()!=null) return TIME.format(e.observedAt())+" 来源 "+e.sourceCode()+" 轮号 "
                +Objects.toString(run,"未关联")+" 序号 "+e.sequence()+" "+e.schedule().description()+" 会话 "+e.session();
        var symbols=new HashMap<String,String>();
        e.groups().values().forEach(g->g.points().forEach(p->symbols.put(p.pointId(),p.symbol())));
        var changes=new StringJoiner("，");
        new TreeMap<>(e.afterState()).forEach((id,now)->{
            String symbol=Objects.requireNonNullElse(symbols.get(id),id);
            var old=e.beforeState().get(id);
            String value=now.rawValue();
            String text=symbol+" "+(FieldFaultSignals.monitored(symbol)?FieldFaultSignals.label(symbol):FieldEventNames.label(symbol))+" ";
            if ("LINK".equals(e.kind())) {
                text="通信"+value;
                if (old!=null) text+="，最后有效观测 "+TIME.format(old.observedAt())
                        +"，距上次观测 "+Duration.between(old.observedAt(),now.observedAt()).toMillis()+" 毫秒";
            } else if (e.parameterPoint(id)) text+="参数回读 "+Objects.toString(value,"未读到");
            else {
                text+=old==null?"首次发现 "+value:old.rawValue()+" → "+value;
                if (("D20".equals(symbol)||"D21".equals(symbol)) && old!=null
                        && now.since()!=null && now.since().isBefore(now.observedAt()))
                    text+="（"+TIME.format(now.since())+" 首次读到，已稳定）";
                if ("D201".equals(symbol) && "7".equals(value)) text+=" 顶部等待（首页待机）";
                if (!FieldFaultSignals.monitored(symbol)) text+=FieldReading.previousState(symbol,old,now,true);
            }
            changes.add(text);
        });
        String diagnostic=FieldFaultSignals.report(e).text();
        if(!diagnostic.isEmpty())changes.add(diagnostic);
        return TIME.format(e.observedAt())+" 来源 "+e.sourceCode()+" 轮号 "+Objects.toString(run,"未关联")
                +" 序号 "+e.sequence()+" "+changes+" 会话 "+e.session()+" 点表 "+e.mappingVersion()
                +(e.requestId()==null?"":" 请求 "+e.requestId());
    }
}
