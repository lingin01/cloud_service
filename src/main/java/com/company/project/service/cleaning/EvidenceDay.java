package com.company.project.service.cleaning;

import com.company.project.domain.bo.ForceReadingPrecision;
import com.company.project.repository.cleaning.EvidenceCommitCheck.*;
import com.fasterxml.jackson.databind.*;
import java.io.*;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.DigestInputStream;
import java.time.*;
import java.util.*;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;
import static com.company.project.service.cleaning.EvidenceArchive.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** 按北京时间自然日核验，共享跨日轮的日期一起核验。任一轮或任一类证据不完整，整组留存。 */
final class EvidenceDay {
    static final ZoneId ZONE=ZoneId.of("Asia/Shanghai");
    private static final String UUID_RX="[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}";
    static final Pattern DATED=Pattern.compile("(travel|detail)-(\\d{4}-\\d{2}-\\d{2})-"+UUID_RX+"\\.jsonl(\\.gz)?");
    static final Pattern OWNED=Pattern.compile("owned-("+UUID_RX+")-"+UUID_RX+"\\.jsonl");
    static final Pattern RUN=Pattern.compile("RUN-"+UUID_RX);
    private static final Pattern LEGACY_SESSION=Pattern.compile(UUID_RX);
    private static final Set<String> DECISIONS=Set.of("CANDIDATE","MODE_UNCONFIRMED","OWN_HEIGHT_UNCONFIRMED",
            "AXIS_NOT_ASCENDING","DIRECTION_UNCONFIRMED","HEIGHT_UNCONFIRMED","NO_VALID_FORCE","SPEED_UNCONFIRMED");
    private final ObjectReader json;
    final LocalDate date;
    final SortedSet<LocalDate> dates;
    final EvidenceSettlement settlement;
    RemovedPrefix removed;
    private boolean receiptBatch;
    boolean isTail(String run) {return removed!=null && removed.recordKey().equals(run);}
    private LocalDate fileDay;
    private final Map<String,Set<LocalDate>> travelDates=new HashMap<>();
    private record Link(String source,String run) {}
    private final Map<Link,Instant> disconnected=new HashMap<>();
    private final Instant cutoff;
    final List<EvidenceArchive.File> files=new ArrayList<>();
    final Map<String,Run> runs=new TreeMap<>();
    private record Selection(String run,Instant at,Long candidateMapping) {}
    private record CsvRow(String run,long[] counts,Instant tailTime) {}
    private final Map<String,Selection> selected=new HashMap<>();
    private final Set<String> travelRuns=new HashSet<>();
    private final Map<String,CsvRow> csv=new HashMap<>();
    // 旧版未确认模式帧的 sampleKey 前缀可能与原始会话不同。两种身份都要排除选点引用。
    final Set<Acquisition> unassigned=new HashSet<>();
    private final Set<String> unassignedKeys=new HashSet<>(), attributedDetails=new HashSet<>();
    int legacyModeRows;
    private String previousDetail;
    private JsonNode previousFrame;
    private final EvidenceWindows windows=new EvidenceWindows();
    final Map<String,Acquisition> candidateKeys=new HashMap<>();
    final Map<Axis,Candidate> candidates=new HashMap<>();
    private final Map<String,long[]> candidateEncoders=new HashMap<>();
    int selectedAxes;
    void verifyWindows(List<Path> paths)throws IOException {
        if(!candidates.isEmpty())windows.verify(paths);
    }
    private final Map<String,Instant> last=new HashMap<>();
    private final Set<String> csvRuns=new HashSet<>();
    private final Map<Path,Identity> csvFiles=new HashMap<>();
    void checkCsv() throws IOException {
        for(var item:csvFiles.entrySet())
            check(item.getValue().equals(stat(item.getKey())),"CSV 已更新");
    }

    EvidenceDay(ObjectMapper mapper,LocalDate date,Instant cutoff) {
        this(mapper,new TreeSet<>(Set.of(date)),cutoff,null);
    }
    EvidenceDay(ObjectMapper mapper,SortedSet<LocalDate> dates,Instant cutoff,EvidenceSettlement settlement) {
        this.dates=dates;
        this.date=dates.first();
        this.settlement=settlement;
        this.cutoff=cutoff;
        json=mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    }
    static List<Path> list(Path root)throws IOException {
        try(var stream=Files.list(root)) {return stream.sorted().toList();}
    }
    static void check(boolean ok,String reason) {
        if(!ok) throw new IllegalStateException(reason);
    }
    static String text(JsonNode object,String key) {
        String v=object.path(key).textValue();
        check(v!=null && !v.isBlank(),"证据缺少字段 "+key);
        return v;
    }
    private Instant timestamp(JsonNode node) {
        var at=Instant.parse(text(node,"sampledAt"));
        LocalDate day=LocalDate.ofInstant(at,ZONE);
        check(dates.contains(day) && (fileDay==null || fileDay.equals(day)),"采样日期与核验组不符");
        check(settlement==null || !at.isAfter(settlement.now()),"采样时间尚未到达");
        return at;
    }
    private static String sessionKey(JsonNode sample) {
        check(sample.path("sequence").isIntegralNumber() && sample.path("sequence").canConvertToLong(),"缺失采集序号");
        return text(sample.path("acquisition"),"sessionId")+":"+sample.get("sequence").longValue();
    }

    void inspect(Path source,Path diagnostics) throws IOException {
        inspect(source,diagnostics,null);
    }
    void inspect(Path source,Path diagnostics,RemovedPrefix receipt) throws IOException {
        var paths=EvidenceLayout.maintenance(source);
        // 选点可能全部发生在午夜前，次日只有行程，不能依赖次日明细来枚举这一轮。
        if(receipt!=null && receipt.applies(dates,paths,settlement)) {
            receipt.checkAbsent(paths);
            removed=receipt;
            runs.put(receipt.recordKey(),new Run(receipt.source(),receipt.recordKey(),Map.of()));
        }
        var travel=new ArrayList<Path>();
        var travelDays=new HashMap<Path,LocalDate>();
        for(var path:paths) {
            var m=DATED.matcher(path.getFileName().toString());
            if(!m.matches() || !dates.contains(LocalDate.parse(m.group(2)))
                    || settlement!=null && settlement.active(path))continue;
            if(m.group(1).equals("travel")) {
                travel.add(path);
                travelDays.put(path,LocalDate.parse(m.group(2)));
            }
            else {
                check(m.group(3)==null,"未知明细格式");
                previousDetail=null;
                fileDay=LocalDate.parse(m.group(2));
                receiptBatch=removed!=null && path.getFileName().toString()
                        .equals("detail-"+removed.lastDay()+"-"+removed.batch()+".jsonl");
                scan(path,this::detail);
                fileDay=null;
                previousFrame=null;
            }
        }
        check(!runs.isEmpty() && !travel.isEmpty(),"缺少对应的明细轮次或行程");
        check(Collections.disjoint(unassignedKeys,attributedDetails),"未确认模式帧与有归属明细冲突");
        check(Collections.disjoint(candidateKeys.keySet(),attributedDetails)
                && Collections.disjoint(candidateKeys.keySet(),unassignedKeys),"未归属候选与其他明细身份冲突");
        if(settlement==null)attributedDetails.clear();
        var owners=new HashMap<String,Run>();
        for(var run:runs.values()) owners.put(ForceDetailSpool.key(run.record()).toString(),run);
        for(var path:paths) {
            var m=OWNED.matcher(path.getFileName().toString());
            if(!m.matches())continue;
            Run run=owners.get(m.group(1));
            if(run!=null)scan(path,frame->owned(frame,run));
        }
        for(var run:runs.values()) check(isTail(run.record()) || !run.points().isEmpty(),"缺少已归轮的选点明细");
        var sources=new HashSet<String>();
        for(var run:runs.values())sources.add(run.source());
        for(var key:unassigned)check(sources.contains(key.source()),"未确认模式帧来源无对应正式轮");
        for(String device:sources)readCsv(diagnostics,device);
        check(csvRuns.equals(runs.keySet()),"缺少逐轮 CSV 或轮次关联不完整");
        check(Collections.disjoint(unassignedKeys,selected.keySet()),"未确认模式帧已用于归轮选点");
        check(Collections.disjoint(unassignedKeys,csv.keySet()),"未确认模式帧已有逐轮 CSV 记录");
        if(!candidates.isEmpty())resolveCandidates(paths);
        if(settlement!=null) {
            var modified=new HashMap<Path,java.nio.file.attribute.FileTime>();
            for(var path:travel)modified.put(path,stat(path).modified());
            travel.sort(Comparator.comparing((Path p)->travelDays.get(p))
                    .thenComparing(modified::get));
        }
        for(Path path:travel) {
            fileDay=travelDays.get(path);
            receiptBatch=removed!=null && removed.tail(path);
            scan(path,this::travel);
        }
        check(disconnected.isEmpty(),"通信中断后未确认同来源恢复");
        check(csv.isEmpty() && selected.isEmpty(),"CSV 或入库选点未在行程中找到");
        check(travelRuns.equals(runs.keySet()),"行程轮次不完整");
        if(settlement!=null)for(String key:runs.keySet())settlement.checkCoverage(key,travelDates.get(key),removed);
    }

    private void scan(Path path, Consumer<JsonNode> line)throws IOException {
        var id=stat(path);
        check(id.modified().toInstant().isBefore(cutoff),"文件近期仍有写入");
        var hash=sha();
        long rows=0;
        try(var raw=new DigestInputStream(Files.newInputStream(path,NOFOLLOW_LINKS),hash);
            // 每帧都是单独的 gzip 成员，完整帧后的半个成员或无效尾部也必须拒绝。
            var stream=path.toString().endsWith(".gz")?new GzipCompressorInputStream(raw,true):raw;
            var input=new BufferedInputStream(stream,65536)) {
            var buffer=new ByteArrayOutputStream(4096);
            byte[] block=new byte[65536];
            for(int n;(n=input.read(block))!=-1;){
                if(Thread.currentThread().isInterrupted())throw new InterruptedIOException("维护中止");
                int offset=0;
                for(int i=0;i<n;i++)if(block[i]=='\n'){
                    buffer.write(block,offset,i-offset);
                    line.accept(json.readTree(buffer.toByteArray()));
                    rows++;buffer.reset();offset=i+1;
                }
                buffer.write(block,offset,n-offset);
                check(buffer.size()<16*1024*1024,"异常超长行");
            }
            check(rows>0 && buffer.size()==0,"证据为空或尾行截断");
        }
        var file=new EvidenceArchive.File(path,id,HexFormat.of().formatHex(hash.digest()));
        file.unchanged();
        files.add(file);
    }

    private void detail(JsonNode row) {
        String full=text(row,"key"),decision=text(row,"decision");
        check(DECISIONS.contains(decision),"未知明细决定或点位映射未确认");
        if("CANDIDATE".equals(decision)){
            int slot=row.path("slot").asInt();
            check(slot>=1 && slot<=4 && row.path("detail").isObject() && !row.get("detail").isEmpty(),
                    "选点明细缺少轴号或测量数据");
        }
        String[] key=full.split("/",-1);
        check(key.length==3 && !key[0].isBlank() && !key[1].isBlank(),"明细采集键异常");
        if(row.hasNonNull("frame")) {
            JsonNode frame=row.path("frame"),raw=frame.path("raw");
            boolean modeUnknown="MODE_UNCONFIRMED".equals(decision);
            boolean deviceKey=modeUnknown && key[1].equals(key[0]+":"+raw.path("sequence").asLong());
            check(key[0].equals(text(raw,"deviceId")) && key[1].equals(text(frame,"sampleKey"))
                    && key[2].equals(frame.path("recordCode").asText("null"))
                    && frame.path("sequence").asLong(-1)==raw.path("sequence").asLong()
                    && timestamp(frame).equals(timestamp(raw)),"明细原始帧与键不一致");
            if(modeUnknown && !deviceKey) {
                legacyMode(row,frame,raw,key);
                // 此类记录必须自带完整原始帧，不能作为下一条缺帧记录的依据。
                previousDetail=null;
                return;
            }
            if(!modeUnknown)check(key[1].equals(sessionKey(raw)),"明细原始帧与键不一致");
            if(deviceKey && !key[2].equals("null"))
                attributedDetails.add(key[0]+"/"+sessionKey(raw));
            previousDetail=full;
            previousFrame=frame;
        }else check(full.equals(previousDetail),"明细缺少依赖的原始帧");
        if(key[2].equals("null")) {
            if("CANDIDATE".equals(decision)) {
                candidate(row,previousFrame);
                return;
            }
            check(Set.of("OWN_HEIGHT_UNCONFIRMED","MODE_UNCONFIRMED").contains(decision),
                    "存在未归属的候选明细");
            return;
        }
        check(RUN.matcher(key[2]).matches(),"未知轮次标识");
        if(isTail(key[2]))check(receiptBatch,"跨日明细批次不符");
        attributedDetails.add(key[0]+"/"+key[1]);
        Run run=runs.computeIfAbsent(key[2],r->new Run(key[0],r,new HashMap<>()));
        check(run.source().equals(key[0]),"轮次混入多个来源");
    }

    private void candidate(JsonNode row,JsonNode frame) {
        var raw=frame.path("raw");
        var sample=frame.path("sample");
        var d=row.path("detail");
        var mapping=d.path("mappingVersion");
        int slot=row.path("slot").asInt();
        check(row.path("slot").isIntegralNumber() && row.get("slot").canConvertToInt()
                && !frame.hasNonNull("recordCode") && emptyMap(frame,"selections")
                && raw.path("online").isBoolean() && raw.get("online").booleanValue()
                && frame.path("sequence").isIntegralNumber() && frame.get("sequence").canConvertToLong()
                && raw.path("sequence").asLong()>=0
                && mapping.isIntegralNumber() && mapping.canConvertToLong()
                && mapping.equals(raw.path("acquisition").path("mappingVersion"))
                && sample.path("winches").size()==4 && "AUTO".equals(sample.path("operationMode").textValue()),
                "未归属候选缺少有效轴号、自动模式或映射依据");
        String source=text(raw,"deviceId"),session=text(raw.path("acquisition"),"sessionId");
        var key=new Acquisition(source,session,raw.get("sequence").longValue());
        String full=source+"/"+key.sampleKey();
        check(!session.contains("/") && !session.contains(":") && key.sampleKey().equals(text(frame,"sampleKey"))
                && (!sample.hasNonNull("deviceId") || source.equals(text(sample,"deviceId"))),"未归属候选来源或会话异常");
        var axis=new Axis(key,slot);
        var points=new HashMap<Key,Reading>();
        String winch=readSlot(points,raw,sample,slot,d);
        var item=new Candidate(winch,text(d,"segment"),mapping.longValue(),timestamp(raw),null,points);
        check(candidates.putIfAbsent(axis,item)==null,"未归属候选轴重复");
        candidateKeys.put(full,key);
        long[] counts=new long[4];
        int seen=0;
        for(var p:raw.path("points"))if("encoderCount".equals(p.path("field").textValue())) {
            int i=p.path("index").asInt()-1;
            check(i>=0 && i<4 && (seen&(1<<i))==0 && p.path("rawValue").isNumber(),"未归属候选编码器异常");
            counts[i]=p.get("rawValue").decimalValue().longValueExact();
            seen|=1<<i;
        }
        var previous=candidateEncoders.putIfAbsent(full,counts);
        check(seen==15 && (previous==null || Arrays.equals(previous,counts)),"未归属候选四台编码器不一致");
    }

    private void resolveCandidates(List<Path> paths)throws IOException {
        check(Collections.disjoint(candidateKeys.keySet(),selected.keySet()),"未归属候选与已归轮选点冲突");
        var results=windows.read(paths,json,candidateKeys);
        check(results.keySet().equals(candidates.keySet()),"未归属候选缺少唯一对应的逐轴米段决定");
        for(var entry:candidates.entrySet()) {
            var axis=entry.getKey();
            var c=entry.getValue();
            var result=results.get(axis);
            check(c.segment().equals(result.segment()) && c.mapping()==result.mapping()
                    && !c.at().isAfter(result.closed()),"候选与米段、映射或关闭时间不符");
            String full=axis.key().source()+"/"+axis.key().sampleKey();
            var row=csv.get(full);
            check(row!=null && Arrays.equals(row.counts(),candidateEncoders.get(full)),"候选与逐轮 CSV 不符");
            var selection=new Selection(row.run(),c.at(),c.mapping());
            var prev=selected.putIfAbsent(full,selection);
            check(prev==null || prev.equals(selection),"候选各轴采样时间或轮次不一致");
            if(!result.selected())continue;
            // 仅构造数据库核对用的期望值。维护任务不补写轮次或已归轮文件。
            check(c.points().size()==3 && c.points().keySet().stream().anyMatch(k->k.point().equals("MOTOR")),
                    "入选候选轴缺少两路绳力或电机拉力");
            var run=runs.get(row.run());
            c.points().forEach((k,v)->check(run.points().putIfAbsent(k,v)==null,"候选与已有选点冲突"));
            entry.setValue(new Candidate(c.winch(),c.segment(),c.mapping(),c.at(),row.run(),c.points()));
            selectedAxes++;
        }
        candidateEncoders.clear();
    }

    private void legacyMode(JsonNode row,JsonNode frame,JsonNode raw,String[] key) {
        check(key[2].equals("null") && !frame.hasNonNull("recordCode")
                && row.path("slot").isIntegralNumber() && row.get("slot").canConvertToInt() && row.get("slot").intValue()==0
                && !row.hasNonNull("detail") && emptyMap(frame,"selections") && emptyMap(frame,"detailPoints"),
                "旧模式帧已有归属、选点或缺少空选点凭据");
        check(raw.path("online").isBoolean() && raw.get("online").booleanValue()
                && frame.path("sequence").isIntegralNumber() && frame.get("sequence").canConvertToLong(),
                "旧模式帧离线或序号异常");
        String actual=sessionKey(raw);
        long sequence=raw.get("sequence").longValue();
        int separator=key[1].indexOf(':');
        check(sequence>=0 && separator>0 && LEGACY_SESSION.matcher(key[1].substring(0,separator)).matches()
                && key[1].substring(separator).equals(":"+sequence),"旧模式帧采集键格式或序号不符");
        String source=key[0],session=text(raw.path("acquisition"),"sessionId");
        check(!session.contains(":") && !session.contains("/") && !source.contains("\\")
                && (!frame.path("sample").hasNonNull("deviceId") || source.equals(text(frame.get("sample"),"deviceId"))),
                "旧模式帧来源或会话异常");
        unassigned.add(new Acquisition(source,session,sequence));
        unassigned.add(new Acquisition(source,key[1].substring(0,separator),sequence));
        unassignedKeys.add(source+"/"+actual);
        unassignedKeys.add(source+"/"+key[1]);
        legacyModeRows++;
    }
    private static boolean emptyMap(JsonNode frame,String field) {
        return frame.path(field).isObject() && frame.get(field).isEmpty();
    }

    private void owned(JsonNode frame,Run run) {
        var raw=frame.path("raw");
        String key=sessionKey(raw);
        check(run.record().equals(text(frame,"recordCode")) && run.source().equals(text(raw,"deviceId"))
                && text(frame,"sampleKey").equals(key) && raw.path("online").asBoolean(false)
                && frame.path("sequence").asLong(-1)==raw.path("sequence").asLong()
                && timestamp(frame).equals(timestamp(raw)),"归轮身份或时间不符");
        var selection=new Selection(run.record(),timestamp(frame),null);
        var prev=selected.putIfAbsent(run.source()+"/"+key,selection);
        check(prev==null || prev.equals(selection),"同一采集键归属冲突");
        var sample=frame.path("sample");
        var details=frame.path("detailPoints");
        check(details.isObject() && !details.isEmpty() && sample.path("winches").size()==4,"缺少四台测量证据");
        details.fields().forEachRemaining(e->readSlot(run.points(),raw,sample,Integer.parseInt(e.getKey()),e.getValue()));
    }
    private String readSlot(Map<Key,Reading> points,JsonNode raw,JsonNode sample,int slot,JsonNode d) {
        var w=sample.path("winches").path(slot-1);
        String id=text(w,"winchId");
        for(var sensor:d.path("sensors")) {
            var rope=find(sample.path("ropes"),id,sensor.asText(),null);
            check(rope.path("valid").asBoolean(false),"绳力缺失");
            point(points,raw,id,sensor.asText(),rope.path("tension"),d);
        }
        if(d.path("servo").asBoolean(false)) {
            check(w.path("torqueValid").asBoolean(false),"电机拉力缺失");
            point(points,raw,id,null,w.path("torqueKg"),d);
        }
        return id;
    }
    private static JsonNode find(JsonNode values,String winch,String sensor,String field) {
        for(var p:values)
            if(winch.equals(p.path("winchId").textValue()) && (sensor==null||sensor.equals(p.path("sensorId").textValue()))
                    && (field==null || field.equals(p.path("field").textValue())))return p;
        throw new IllegalStateException("缺少测点原值");
    }
    private void point(Map<Key,Reading> points,JsonNode raw,String winch,String sensor,JsonNode value,JsonNode d) {
        var reading=find(raw.path("points"),winch,sensor,sensor==null?"winchTorque":"ropeTension");
        check(reading.path("rawValue").isNumber() && value.isNumber() && d.path("height").isNumber()
                && (!d.hasNonNull("speed")||d.get("speed").isNumber()),"测量值不完整");
        var k=new Key(text(raw.path("acquisition"),"sessionId"),raw.get("sequence").longValue(),
                winch,sensor==null?"MOTOR":sensor);
        var v=new Reading(reading.get("rawValue").decimalValue(),
                ForceReadingPrecision.kilograms(value.decimalValue().abs()),d.get("height").decimalValue(),
                d.hasNonNull("speed")?d.get("speed").decimalValue():null,text(d,"motion"),timestamp(raw));
        var previous=points.putIfAbsent(k,v);
        check(previous==null || previous.equals(v),"重复选点值冲突");
    }
    private void readCsv(Path root,String source)throws IOException {
        var folder=root.resolve("source-"+Base64.getUrlEncoder().withoutPadding()
                .encodeToString(source.getBytes(StandardCharsets.UTF_8)));
        var candidates=new ArrayList<Path>();
        Path prior=removed!=null && removed.source().equals(source)?removed.csv(folder):null;
        if(prior!=null) {
            check(Files.isDirectory(prior.getParent(),NOFOLLOW_LINKS),"跨日开轮日 CSV 目录缺失");
            candidates.add(prior);
        }
        for(var day:dates) {
            var dir=folder.resolve(day.toString());
            if(Files.isDirectory(dir,NOFOLLOW_LINKS)) {
                for(var file:list(dir))if(file.getFileName().toString().endsWith(".csv"))candidates.add(file);
            }
        }
        for(String run:runs.keySet()) {
            Path legacy=folder.resolve(run+".csv");
            if(Files.exists(legacy,NOFOLLOW_LINKS))candidates.add(legacy);
        }
        for(var main:candidates) {
            boolean crossDay=main.equals(prior);
            boolean sawPrefix=false;
            var detail=main.getParent().resolve("诊断明细").resolve(main.getFileName());
            var file=Files.notExists(detail,NOFOLLOW_LINKS)?main:detail;
            if(!file.equals(main))csvFiles.put(main,stat(main));
            var before=stat(file);
            check(before.modified().toInstant().isBefore(cutoff),"CSV 仍在写入");
            if(settlement!=null)try(var ch=java.nio.channels.FileChannel.open(file,StandardOpenOption.READ,NOFOLLOW_LINKS)) {
                var tail=java.nio.ByteBuffer.allocate(1);
                check(ch.read(tail,before.bytes()-1)==1 && tail.get(0)=='\n',"CSV 尾行未写完");
            }
            try(var reader=Files.newBufferedReader(file,StandardCharsets.UTF_8)) {
                String header=reader.readLine();
                check(header!=null,"空 CSV");
                var columns=List.of(header.replace("\uFEFF","").split(",",-1));
                int session=columns.indexOf("采集会话"),seq=columns.indexOf("采集序号");
                int owner=columns.indexOf("轮次标识"),src=columns.indexOf("来源");
                int time=columns.indexOf("采集时间（北京时间）");
                check(session>=0 && seq>=0 && owner>=0 && src>=0,"CSV 无法追溯采集键");
                int[] axes=new int[4];
                for(int i=0;i<4;i++){
                    String label="轴"+(i+1)+"_编码器原值";
                    axes[i]=-1;
                    for(int j=0;j<columns.size();j++)
                        if(columns.get(j).equals(label)||columns.get(j).startsWith(label+"（"))axes[i]=j;
                    check(axes[i]>=0,"CSV 缺少编码器列");
                }
                for(String line;(line=reader.readLine())!=null;) {
                    String[] row=line.split(",",-1);
                    check(row.length>=columns.size() && source.equals(row[src]),"CSV 缺行或来源不符");
                    check(crossDay==isTail(row[owner]),"跨日 CSV 路径或轮次不符");
                    // 当天早先已清理的轮次仍保留 CSV。不得把其他轮的记录当成本组的证据。
                    if(settlement!=null && !runs.containsKey(row[owner])) {
                        String key=source+"/"+row[session]+":"+Long.parseLong(row[seq]);
                        check(RUN.matcher(row[owner]).matches() && !unassignedKeys.contains(key)
                                && !candidateKeys.containsKey(key) && !selected.containsKey(key)
                                && !attributedDetails.contains(key),"CSV 存在未核实的轮次或跨轮采集键");
                        continue;
                    }
                    check(runs.containsKey(row[owner]) && runs.get(row[owner]).source().equals(source),"CSV 轮次缺少明细");
                    long[] counts=new long[4];
                    for(int i=0;i<4;i++)counts[i]=new BigDecimal(row[axes[i]]).longValueExact();
                    Instant tailTime=null;
                    if(crossDay) {
                        check(time>=0 && !row[session].isBlank() && Long.parseLong(row[seq])>=0,"跨日 CSV 缺少采集时间或采集键");
                        // 同一 CSV 包含两天。只排除已人工删除的日期，午夜以后仍逐行与行程比对。
                        tailTime=removed.csvTime(row[time]);
                        if(tailTime.isBefore(removed.midnight())) {sawPrefix=true;continue;}
                    }
                    csvRuns.add(row[owner]);
                    check(csv.putIfAbsent(source+"/"+row[session]+":"+Long.parseLong(row[seq]),new CsvRow(row[owner],counts,tailTime))==null,
                            "CSV 重复采集键");
                }
            }
            if(crossDay)check(sawPrefix && csvRuns.contains(removed.recordKey()),"跨日 CSV 缺少开轮日或次日记录");
            check(before.equals(stat(file)),"CSV 核验时变化");
            csvFiles.put(file,before);
        }
    }
    private void travel(JsonNode row) {
        var sample=row.path("sample");
        String source=text(sample,"deviceId"),key=source+"/"+sessionKey(sample);
        Instant at=timestamp(sample);
        var acq=sample.path("acquisition");
        String batch=source+"/"+text(acq,"sessionId")+"/"+sample.get("sequence").longValue()+"/"+at+"/"+text(acq,"group");
        check(batch.equals(text(row,"key")),"行程采集键与原始帧不一致");
        String run=row.hasNonNull("run")?text(row,"run"):null;
        if(isTail(run))check(receiptBatch && fileDay.equals(removed.lastDay()),"跨日行程批次不符");
        var link=new Link(source,run);
        if(!sample.path("online").asBoolean(false)) {
            check(settlement!=null && sample.path("online").isBoolean() && run!=null && runs.containsKey(run)
                    && source.equals(runs.get(run).source()) && !csv.containsKey(key) && !selected.containsKey(key)
                    && !candidateKeys.containsKey(key) && !attributedDetails.contains(key)
                    && sample.path("points").isArray() && sample.path("points").isEmpty(),"行程存在未核实通信中断");
            var previous=last.put(run,at);
            check(previous==null || !at.isBefore(previous),"通信中断帧乱序");
            disconnected.put(link,at);
            return;
        }
        if(run!=null) {
            check(!unassignedKeys.contains(key),"未确认模式帧已有关联行程");
            check(runs.containsKey(run) && runs.get(run).source().equals(source),"行程轮次未核实");
            travelRuns.add(run);
            var prev=last.put(run,at);
            check(prev==null || !at.isBefore(prev) && (settlement!=null || !at.isAfter(prev.plusSeconds(2))),"轮内断点或乱序");
            if(settlement!=null) {
                var offline=disconnected.get(link);
                if(offline!=null && at.isAfter(offline) && sample.path("points").isArray()
                        && !sample.path("points").isEmpty())disconnected.remove(link);
                travelDates.computeIfAbsent(run,k->new HashSet<>()).add(fileDay);
            }
        }
        var selection=selected.remove(key);
        var expected=csv.remove(key);
        if(expected!=null && expected.tailTime()!=null)
            check(receiptBatch && expected.run().equals(run) && expected.tailTime().toEpochMilli()==at.toEpochMilli(),
                    "跨日 CSV 与行程归属或时间不符");
        if(candidateKeys.containsKey(key))
            check(run!=null && expected!=null && selection!=null && acq.path("mappingVersion").isIntegralNumber()
                    && acq.get("mappingVersion").canConvertToLong()
                    && selection.candidateMapping()==acq.get("mappingVersion").longValue()
                    && expected.run().equals(run),"未归属候选的行程、映射或 CSV 轮次不符");
        // 开轮首帧可能先于业务轮次建立，若行程已有归属则必须严格一致。
        if(selection!=null)check(at.equals(selection.at()) && (run==null || run.equals(selection.run())),"归轮明细与行程不符");
        if(expected!=null)check((run==null || run.equals(expected.run()))
                && (selection==null || expected.run().equals(selection.run())),"CSV 与采样轮次不符");
        int seen=0;
        for(var point:sample.path("points")) {
            String field=text(point,"field");
            if(run==null && expected==null && selection==null && ("winchUp".equals(field)
                    || "winchDown".equals(field) || "winchRunning".equals(field) || "automaticCycleActive".equals(field)))
                check(point.path("value").isNumber() && point.get("value").decimalValue().signum()==0,
                        "未归属的行程包含运动信号");
            if("fault".equals(field) || "emergency".equals(field) || "cycleAbnormalEnd".equals(field))
                check(point.path("value").isNumber() && point.get("value").decimalValue().signum()==0
                        && point.path("valid").asBoolean(false),"行程中含未复核故障或信号未知");
            if(expected!=null && field.equals("encoderCount")) {
                int i=point.path("index").asInt()-1;
                check(i>=0 && i<4 && (seen&(1<<i))==0 && point.path("rawValue").isNumber()
                        && point.get("rawValue").decimalValue().longValueExact()==expected.counts()[i],"CSV 编码器原值不符");
                seen|=1<<i;
            }
        }
        check(expected==null || seen==15,"行程缺少对应的四台编码器读数");
    }
}
