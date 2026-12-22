package com.company.project.info.buffer.plc;

import com.company.project.domain.bo.plc.ArchiveSettlement;
import com.company.project.infrastructure.logging.MaintenanceLog;
import com.company.project.domain.bo.plc.ArchiveSettlement.Commit;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import static com.company.project.info.buffer.plc.PlcSegmentArchive.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** A dispatch acknowledgement alone can never authorize destruction. Only the maintenance worker calls this class. */
final class PlcArchiveClearance {
    record Business(int version,String sha256,String checkedBy,String evidence,long checkedMs,
                    boolean allHandled,boolean noPendingReplay,boolean noUnresolved,List<Commit> commits) {}
    private static final String AUTO="PLC历史分发与持久化核对";
    private record Candidate(String digest,Set<String> sources) {}
    private static ArchiveSettlement database(List<ArchiveSettlement> checks){
        return checks.stream().filter(c->c.archiveStage()==ArchiveSettlement.Stage.DATABASE).findFirst().orElseThrow();
    }
    private static Set<String> sources(Manifest m){
        var sources=new HashSet<String>();
        for(var span:m.sources())sources.add(span.source());
        return sources;
    }
    private static boolean covers(Set<String> sources,List<Commit> commits,ArchiveSettlement db){
        if(commits==null || commits.isEmpty())return false;
        var verified=new HashSet<String>();
        for(var c:commits){
            if(!db.stillCommitted(c))return false;
            verified.add(c.source());
        }
        return verified.containsAll(sources);
    }
    record Decision(boolean deleted,String reason) {}
    private final Map<Path,Candidate> awaiting=new LinkedHashMap<>();
    private final PlcHistorySpool spool;
    private final ObjectMapper mapper;
    private final PlcSegmentArchive archive;
    private final BooleanSupplier active;

    PlcArchiveClearance(PlcHistorySpool spool,ObjectMapper mapper,PlcSegmentArchive archive,BooleanSupplier active){
        this.spool=spool;this.mapper=mapper;this.archive=archive;this.active=active;
    }
    static Path side(Path file,String suffix){return file.resolveSibling(file.getFileName()+suffix);}
    private static boolean absent(Path file){return Files.notExists(file,NOFOLLOW_LINKS);}
    private <T> T read(Path file,Class<T> type)throws IOException{
        if(!Files.isRegularFile(file,NOFOLLOW_LINKS) || Files.size(file)>65536)throw new IOException("凭据缺失或异常 "+file);
        if(type==Business.class){
            var node=mapper.readTree(file.toFile());
            for(String field:List.of("allHandled","noPendingReplay","noUnresolved"))
                if(!node.path(field).isBoolean())throw new IOException("业务凭据缺少明确结论 "+field);
        }
        return mapper.readerFor(type).with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION).readValue(file.toFile());
    }
    Receipt receipt(Path file)throws IOException{
        var r=read(side(file,".verified.json"),Receipt.class);
        if(!file.getParent().getFileName().toString().equals(r.day()) || !file.getFileName().toString().equals(r.name())
                || !r.name().matches("[0-9_-]+_PLC原始队列_[a-zA-Z0-9_-]+[.]tar[.]gz")
                || r.completedMs()<=0 || r.sha256()==null || !r.sha256().matches("[a-f0-9]{64}"))
            throw new IOException("归档校验凭据与文件不符");
        return r;
    }
    void packed(Result result){
        var entries=result.manifest().entries();
        if(entries.stream().allMatch(spool.handled::matches)){
            awaiting.put(result.file(),new Candidate(result.sha256(),sources(result.manifest())));
            if(awaiting.size()>4096)awaiting.remove(awaiting.keySet().iterator().next());
        }
    }
    private String blocker(List<ArchiveSettlement> checks){
        if(!active.getAsBoolean() || !spool.maintenanceReady())return "队列繁忙或待恢复";
        var stages=new EnumMap<ArchiveSettlement.Stage,ArchiveSettlement>(ArchiveSettlement.Stage.class);
        for(var check:checks)if(stages.put(check.archiveStage(),check)!=null)return "重复核对来源";
        // Check producers before consumers. Consumers acknowledge only after successful persistence.
        for(var stage:List.of(ArchiveSettlement.Stage.RUNS,ArchiveSettlement.Stage.FIELD_EVENTS,
                ArchiveSettlement.Stage.CSV,ArchiveSettlement.Stage.WRITES,ArchiveSettlement.Stage.DATABASE)){
            var check=stages.get(stage);
            if(check==null || !check.settledForArchive())return switch(stage){
                case RUNS -> "运行、明细窗口或异常尚待核对";
                case FIELD_EVENTS -> "现场事件尚待核对";
                case CSV -> "诊断 CSV 尚待核对";
                case WRITES -> "业务待写、补录或丢弃记录尚待核对";
                case DATABASE -> "数据库提交或导入状态尚待核对";
            };
        }
        return null;
    }
    // Only whole, byte-identical segments observed by this process qualify. Never infer gaps from a high watermark.
    String certify(Instant now,List<ArchiveSettlement> checks)throws IOException{
        if(awaiting.isEmpty())return null;
        String reason=blocker(checks);
        if(reason!=null)return reason;
        String evidence=checks.stream().filter(c->c.archiveStage()==ArchiveSettlement.Stage.WRITES)
                .map(ArchiveSettlement::archiveEvidence).filter(Objects::nonNull).findFirst().orElse("");
        var db=database(checks);
        var commits=db.checkpoints();
        boolean missing=false;
        for(var it=awaiting.entrySet().iterator();it.hasNext();){
            var candidate=it.next();
            Path file=candidate.getKey(),proof=side(file,".business.json");
            if(!active.getAsBoolean())break;
            if(absent(proof) && !protectedPack(file) && Files.isRegularFile(file,NOFOLLOW_LINKS)
                    && candidate.getValue().digest().equals(receipt(file).sha256())){
                var relevant=commits.stream().filter(c->candidate.getValue().sources().contains(c.source())).toList();
                if(!covers(candidate.getValue().sources(),relevant,db)){missing=true;continue;}
                var result=new Business(1,candidate.getValue().digest(),AUTO,
                        "包内每段原文摘要与顺序处理输入一致，每批业务调用均完成。运行和明细已结算，现场事件与写库任务已确认，无已知丢弃或待恢复。"+evidence,
                        now.toEpochMilli(),true,true,true,relevant);
                publish(proof,mapper.writeValueAsBytes(result));
                MaintenanceLog.PIPE.info("PLC 分段业务核对通过 {}",file);
            }
            if(!absent(proof) || absent(file))it.remove();
        }
        return missing?"缺少对应来源的已提交数据库检查点":null;
    }
    private boolean verified(Business b,Receipt r,Instant now){
        return b.version()==1 && r.sha256().equals(b.sha256()) && b.checkedBy()!=null && !b.checkedBy().isBlank()
                && b.evidence()!=null && !b.evidence().isBlank() && b.checkedMs()>=r.completedMs()
                && b.checkedMs()<=now.toEpochMilli() && b.allHandled() && b.noPendingReplay() && b.noUnresolved();
    }
    private boolean protectedNow(Path file){
        return protectedPack(file) || !Files.isDirectory(spool.directory(),NOFOLLOW_LINKS)
                || !absent(spool.directory().resolve(".keep"))
                || !absent(file.getParent().getParent().resolve("pending.json"));
    }
    Path travelDirectory=Path.of("var/history-inbox/force-detail-evidence");
    private boolean safeEntries(Manifest manifest,long through){
        for(String day:manifest.sampledDays()){
            if(!LocalDate.parse(day).toString().equals(day)
                    || !absent(travelDirectory.resolve("travel-"+day+".keep")))return false;
        }
        for(var entry:manifest.entries()){
            var raw=spool.directory().resolve(entry.name());
            var part=part(raw,entry.size());
            if(part==null || part.last()>=through || !absent(raw) || held(raw))return false;
        }
        return true;
    }
    Decision review(Path file,Instant now,long cutoff,List<ArchiveSettlement> checks)throws IOException{
        Path proof=side(file,".business.json"),verified=side(file,".verified.json");
        if(protectedNow(file))return new Decision(false,"保留标记或归档待恢复");
        if(absent(proof))return new Decision(false,"缺整包业务完成凭据");
        var original=attributes(file);
        var completion=attributes(verified);
        var business=attributes(proof);
        var r=receipt(file);
        var b=read(proof,Business.class);
        if(Math.max(r.completedMs(),completion.lastModifiedTime().toMillis())>cutoff || !verified(b,r,now))
            return new Decision(false,"未到期或业务凭据不匹配");
        String reason=blocker(checks);
        if(reason!=null)return new Decision(false,reason);
        var manifest=archive.verify(file,r.sha256());
        if((AUTO.equals(b.checkedBy()) || b.commits()!=null) && !covers(sources(manifest),b.commits(),database(checks)))
            return new Decision(false,"数据库提交凭据缺失或已回退");
        if(!safeEntries(manifest,spool.confirmedThrough()))return new Decision(false,"分段仍在使用、待核对或标记保留");
        // Durable intent survives a crash between unlink and the final audit. Never follow a path from a receipt.
        Path audit=side(file,".purge.json");
        var record=new LinkedHashMap<String,Object>();
        record.put("archive",r);record.put("business",b);record.put("bytes",original.size());
        record.put("entries",manifest.entries().size());record.put("reviewMs",now.toEpochMilli());
        record.put("result","待执行或中断，须核对文件是否仍在");
        publish(audit,mapper.writeValueAsBytes(record));
        reason=blocker(checks);
        if(reason!=null)return new Decision(false,reason);
        if(b.commits()!=null && !covers(sources(manifest),b.commits(),database(checks)))
            return new Decision(false,"数据库提交凭据已变化");
        if(!safeEntries(manifest,spool.confirmedThrough()) || !unchanged(file,original)
                || !unchanged(verified,completion) || !unchanged(proof,business)
                || !r.equals(receipt(file)) || !b.equals(read(proof,Business.class))
                || !active.getAsBoolean() || !spool.maintenanceReady() || protectedNow(file))
            return new Decision(false,"核对期间状态改变，保留");
        Files.delete(file);
        syncDirectory(file.getParent());
        record.put("result","已清除");
        publish(audit,mapper.writeValueAsBytes(record));
        MaintenanceLog.PIPE.info("PLC 到期包已清除 {}，{} 段，{} 字节，SHA-256 {}",file,manifest.entries().size(),original.size(),r.sha256());
        return new Decision(true,"已清除");
    }
}
