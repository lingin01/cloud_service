package com.company.project.service.diagnostics;
import com.company.project.infrastructure.logging.MaintenanceLog;

import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.telemetry.RoundFrameEvidence;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.RoundDiagnosticPoints;
import com.company.project.dto.plc.PlcReadSnapshotDto;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.*;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class RoundCsvRecorder implements com.company.project.domain.bo.plc.ArchiveSettlement,
        com.company.project.domain.bo.plc.DiagnosticCapture {
    @Override public Stage archiveStage(){return Stage.CSV;}
    @Override public boolean settledForArchive(){
        for(var source:sources.values())synchronized(source) {
            if(source.error!=null || source.stops.hasPending() || source.needsReview || !source.unconfirmed.isEmpty())return false;
        }
        return true;
    }
    private static final org.slf4j.Logger log = LoggerFactory.getLogger(RoundCsvRecorder.class);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
            .withZone(ZoneId.of("Asia/Shanghai"));
    private static final List<String> AXIS_FIELDS = List.of("方向","高度(m)","编码器原值","绳1拉力(kg)","绳1原值",
            "绳2拉力(kg)","绳2原值","转矩等效力(kg)","转矩原值");
    private static final String LEGACY_HEADER = buildHeader();
    private static final String V2_HEADER = LEGACY_HEADER + ",格式版本,映射版本,采集组,D200,D201,运行模式,代表高度(m),参考动力"
            + java.util.stream.IntStream.rangeClosed(1,4).mapToObj(i -> ",轴"+i+"_编码器读数有效,轴"+i+"_编码器读取时间,轴"+i+"_方向有效,轴"+i+"_速度(m/min),轴"+i+"_速度有效")
            .collect(java.util.stream.Collectors.joining());
    private static final String HEADER = V2_HEADER + ",轴1_原始转速_D85,轴2_原始转速_D86,轴3_原始转速_D87,轴4_原始转速_D88";
    private static final String V4_HEADER = HEADER + ",策略版本,计时规则,区间判定,共同轴,区间毫秒,旧规则运动,设定速度(m/min),准备段"
            + java.util.stream.IntStream.rangeClosed(1,4).mapToObj(i -> ",轴"+i+"_有效本机高度,轴"+i+"_高度来源轴,轴"+i+"_有效高度"
            +",轴"+i+"_有效速度,轴"+i+"_速度来源,轴"+i+"_速度参考轴,轴"+i+"_缺速原因").collect(java.util.stream.Collectors.joining());
    // 字段顺序与 V4 一致。只给真实来源加点位，参考高度、推算速度等计算结果不冒充寄存器读数。
    private static final int CURRENT_FORMAT = 6;
    private static final String V5_HEADER = pointHeader();
    private static final String V6_HEADER = V5_HEADER + RoundDiagnosticPoints.SIGNALS.stream()
            .map(signal->","+signal.label()+"（"+signal.symbol()+"）").collect(java.util.stream.Collectors.joining());

    private static String pointHeader() {
        String header=V4_HEADER.replace(",运行模式,",",运行模式（M10）,");
        for (int axis=1;axis<=4;axis++) {
            int direction=400+axis*2, encoder=51+axis*2, rope=28+axis*2;
            String prefix="轴"+axis+"_";
            String count="D"+encoder+"-D"+(encoder+1);
            var points=List.of("M"+direction+"/M"+(direction+1),count,count,
                    "D"+rope,"D"+rope,"D"+(rope+1),"D"+(rope+1),"D"+(69+axis),"D"+(69+axis));
            for (int i=0;i<AXIS_FIELDS.size();i++) {
                String field=prefix+AXIS_FIELDS.get(i);
                header=header.replace(field+",",field+"（"+points.get(i)+"）,");
            }
        }
        return header;
    }

    private final Path root;
    private final String defaultSource;
    private final boolean lowWordFirst;
    private final Instant launchedAt = Instant.now();
    private final Map<String,Source> sources = new ConcurrentHashMap<>();

    public RoundCsvRecorder(@Value("${cleaning.diagnostics.csv-directory:var/round-diagnostics}") String root,
                            @Value("${cleaning.diagnostics.csv-default-source:plc-001}") String defaultSource,
                            @Value("${cleaning.diagnostics.dint-low-word-first:true}") boolean lowWordFirst) {
        this.root = Path.of(root).toAbsolutePath().normalize();
        this.defaultSource = defaultSource;
        this.lowWordFirst = lowWordFirst;
    }

    private record DriveBatch(Instant at, Instant firstRead, String session, Long mapping, Map<String,Integer> values) {}
    private record FailedRow(String run,String session,long sequence) {}
    private static final String STOP_ERROR="诊断文件停稳末帧写入失败，请检查目录和磁盘空间";
    private static final class Source {
        final Set<FailedRow> unconfirmed=new HashSet<>();
        boolean needsReview;
        void failed(FailedRow row) {
            // 持续磁盘故障时限制内存占用。无法再逐条确认的缺口必须保留原件。
            if(unconfirmed.size()<1024)unconfirmed.add(row);
            else if(!unconfirmed.contains(row))needsReview=true;
        }
        final Path directory;
        final DiagnosticRoundCapture capture;
        final BottomCsvBuffer bottom=new BottomCsvBuffer();
        final EndpointCsvSampler stops=new EndpointCsvSampler();
        final Deque<DriveBatch> recent = new ArrayDeque<>();
        volatile boolean enabled;
        Instant enabledSince=Instant.MIN;
        int format;
        String lastRun, lastRowRun, lastSession, excludedRun, error;
        Frame latest;
        Path lastFile;
        RoundCsvView view;
        long lastSequence;
        Source(Path directory, boolean enabled) {
            this.directory = directory; this.enabled = enabled; this.capture=new DiagnosticRoundCapture(directory);
        }
    }

    private Source source(String name) {
        return sources.computeIfAbsent(name, id -> {
            String key = Base64.getUrlEncoder().withoutPadding().encodeToString(id.getBytes(StandardCharsets.UTF_8));
            Path dir = root.resolve("source-" + key);
            Path setting = dir.resolve("enabled");
            try {
                if (!Files.exists(setting)) return new Source(dir,id.equals(defaultSource));
                Source s=new Source(dir,"true".equals(Files.readString(setting)));
                s.enabledSince=Files.getLastModifiedTime(setting).toInstant();
                return s;
            } catch (IOException e) {
                Source s=new Source(dir,false);
                s.error="读取诊断开关失败，请检查诊断目录";
                log.warn("读取诊断开关失败，来源 {}",id,e);
                return s;
            }
        });
    }
    public boolean enabled(String id) { return source(id).enabled; }
    public record Frame(String session, long sequence, Instant sampledAt, String run, List<BigDecimal> encoderCounts,
                        RoundFrameEvidence evidence) {}
    public record Status(boolean enabled, String error, String directory, Frame latest) {}
    public Status status(String id) {
        Source s = source(id);
        synchronized (s) { return new Status(s.enabled,s.error,s.directory.toString(),s.latest); }
    }
    public Status setEnabled(String id, boolean enabled) throws IOException {
        Source s = source(id);
        synchronized (s) {
            if (s.enabled==enabled && s.error==null) return status(id);
            s.stops.finish();
            Files.createDirectories(s.directory);
            Path temp = Files.createTempFile(s.directory,"switch-",".tmp");
            try {
                Files.writeString(temp,Boolean.toString(enabled));
                Files.move(temp,s.directory.resolve("enabled"),StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);
            } finally { Files.deleteIfExists(temp); }
            s.bottom.clear();
            s.latest=null;
            s.enabled = enabled;
            if (enabled) s.capture.checkpointOnEnable();
            s.enabledSince=Files.getLastModifiedTime(s.directory.resolve("enabled")).toInstant();
            s.excludedRun=null;
            synchronized (s.recent) {
                s.recent.clear();
            }
            s.error=null;
            return status(id);
        }
    }

    public void observe(PlcReadSnapshotDto raw) {
        Source s = source(raw.deviceId());
        synchronized (s.recent) {
            if (!s.enabled) return;
            Map<String,Integer> values = new HashMap<>();
            Instant first = raw.sampledAt();
            for (var point : raw.points()) {
                if (point.observedAt() != null && point.observedAt().isBefore(first)) first = point.observedAt();
                if (raw.online() && point.valid() && point.rawValue() != null)
                    values.put(point.pointId(),point.rawValue().intValueExact());
            }
            s.recent.addLast(new DriveBatch(raw.sampledAt(),first,raw.acquisition().sessionId(),
                    raw.acquisition().mappingVersion(),values));
            while (s.recent.size() > 32) s.recent.removeFirst();
        }
    }

    public void record(String run, Instant runStarted, PlcDeviceSnapshotBo raw, TelemetrySample sample) {
        record(run,runStarted,raw,sample,run,null,null,null,null);
    }

    public void recordFrame(String businessRun, Instant started, PlcDeviceSnapshotBo raw, TelemetrySample sample,
                            boolean historyEnabled) {
        recordFrame(businessRun,started,raw,sample,historyEnabled,null,null);
    }

    public void recordFrame(String businessRun, Instant started, PlcDeviceSnapshotBo raw, TelemetrySample sample,
                            boolean historyEnabled, Integer reference, BigDecimal representativeHeight) {
        recordFrame(businessRun,started,raw,sample,historyEnabled,reference,representativeHeight,null,false);
    }

    public void recordFrame(String businessRun, Instant started, PlcDeviceSnapshotBo raw, TelemetrySample sample,
                            boolean historyEnabled, Integer reference, BigDecimal representativeHeight,
                            RoundFrameEvidence evidence, boolean bottomSteady) {
        recordFrame(businessRun,started,raw,sample,historyEnabled,reference,representativeHeight,evidence,
                bottomSteady ? Parked.PREPARING : null);
    }

    public enum Parked { PREPARING, TOP, RETURNED }

    public void recordFrame(String businessRun, Instant started, PlcDeviceSnapshotBo raw, TelemetrySample sample,
                            boolean historyEnabled, Integer reference, BigDecimal representativeHeight,
                            RoundFrameEvidence evidence, Parked parked) {
        if (raw.sampledAt().isBefore(launchedAt)) return;
        Source s=source(raw.deviceId());
        synchronized (s) {
            try {
                if (!raw.online()) {
                    s.latest=null;
                    s.stops.finish();
                    s.bottom.clear();
                    return;
                }
                if (s.enabled && evidence!=null && (s.latest==null || raw.sampledAt().isAfter(s.latest.sampledAt()))) {
                    var counts=java.util.stream.IntStream.rangeClosed(1,4)
                            .mapToObj(i->rawValue(rawPoint(raw,"encoderCount",i))).toList();
                    s.latest=new Frame(raw.acquisition().sessionId(),raw.sequence(),raw.sampledAt(),businessRun,counts,evidence);
                }
                var target=s.capture.observe(raw,sample,businessRun,started,s.enabled,historyEnabled);
                if (target!=null) {
                    record(target.fileKey(),target.started(),raw,sample,target.rowRun(),reference,representativeHeight,evidence,parked);
                } else if (s.enabled && sample!=null && evidence!=null && parked==Parked.PREPARING
                        && !raw.sampledAt().isBefore(s.enabledSince)) {
                    if (!s.bottom.observe(raw,s.stops)) return;
                    var batch=matchingBatch(s,raw);
                    s.stops.accept(EndpointCsvSampler.state(parked.name(),raw,sample,evidence),raw,
                            ()->s.bottom.append(s.directory,row(BottomCsvBuffer.PLACEHOLDER,raw,sample,batch,
                                    CURRENT_FORMAT,reference,representativeHeight,evidence,"开轮前底部")));
                } else if (sample!=null) {
                    s.stops.finish();
                    s.bottom.clear();
                }
            } catch (IOException e) {
                s.failed(new FailedRow(businessRun,Objects.toString(raw.acquisition().sessionId(),""),raw.sequence()));
                if (s.error==null) log.warn("无法更新逐轮诊断归属，来源 {}",raw.deviceId(),e);
                s.error="诊断文件状态更新失败，请检查目录和磁盘空间";
            }
        }
    }

    public void finishStop(String id) {
        var s=sources.get(id);
        if (s==null) return;
        synchronized (s) {
            try {
                s.stops.finish();
                if(STOP_ERROR.equals(s.error))s.error=null;
            }
            catch (IOException e) {
                if(s.error==null)s.error=STOP_ERROR;
                log.warn("逐轮诊断停稳末帧写入失败，来源 {}",id,e);
            }
        }
    }

    @jakarta.annotation.PreDestroy
    void finishStops() { sources.keySet().forEach(this::finishStop); }

    private void record(String run, Instant runStarted, PlcDeviceSnapshotBo raw, TelemetrySample sample,String rowRun,
                        Integer reference,BigDecimal representativeHeight,RoundFrameEvidence evidence,Parked parked) {
        Source s = source(raw.deviceId());
        if (!s.enabled || !raw.online() || raw.sampledAt().isBefore(launchedAt)) return;
        synchronized (s) {
            if (!s.enabled || runStarted.isBefore(s.enabledSince) || run.equals(s.excludedRun)) return;
            try {
                String preparation="";
                if (!run.equals(s.lastRun)) {
                    s.stops.finish();
                    Path main = RoundCsvFiles.resolve(s.directory,run,runStarted,!runStarted.isBefore(launchedAt));
                    if (main==null) {
                        s.excludedRun=run;
                        return;
                    }
                    Path file=RoundCsvView.selectDetails(main);
                    if (evidence!=null && !Files.exists(file)) {
                        boolean attached=raw.sampledAt().equals(runStarted) && s.bottom.bind(file,V6_HEADER,rowRun,raw);
                        preparation=attached?"已绑定连续底部段，起点待核":"底部起点缺失";
                    }
                    s.bottom.clear();
                    restoreTail(file,s);
                    s.view=RoundCsvView.open(main,file);
                    s.lastFile = file;
                    s.lastRun = run;
                    s.lastRowRun = run;
                    MaintenanceLog.SYSTEM.info("{} 开始记录诊断 CSV，文件 {}",raw.deviceId(),file.getFileName());
                    log.info("逐轮诊断 CSV 已打开，来源 {}，开轮时间（北京时间）{}，文件 {}，轮次标识 {}",
                            raw.deviceId(),TIME.format(runStarted),file.getFileName(),run);
                }
                String session = Objects.toString(raw.acquisition().sessionId(),"");
                if (session.equals(s.lastSession) && raw.sequence() <= s.lastSequence) {
                    if(raw.sequence()==s.lastSequence && s.unconfirmed.remove(new FailedRow(rowRun,session,raw.sequence())))
                        s.error=null;
                    return;
                }
                var batch=matchingBatch(s,raw);
                var file=s.lastFile;
                var view=s.view;
                int format=s.format;
                String note=preparation;
                var state=EndpointCsvSampler.state((parked==null ? "STOP" : parked.name())+"/"+rowRun,raw,sample,evidence);
                s.stops.accept(state,raw,RoundCsvView.append(file,view,
                        ()->row(rowRun,raw,sample,batch,format,reference,representativeHeight,evidence,note)));
                if (!Objects.equals(rowRun,s.lastRowRun)) {
                    log.info("逐轮诊断 CSV 已关联业务轮次，来源 {}，文件 {}，诊断标识 {}，业务轮次标识 {}",
                            raw.deviceId(),s.lastFile.getFileName(),run,rowRun);
                    s.lastRowRun = rowRun;
                }
                s.lastSequence = raw.sequence();
                s.lastSession = session;
                if(!s.unconfirmed.isEmpty())s.unconfirmed.remove(new FailedRow(rowRun,session,raw.sequence()));
                if(s.error!=null) MaintenanceLog.SYSTEM.info("{} 诊断 CSV 已恢复写入",raw.deviceId());
                s.error = null;
            } catch (IOException e) {
                s.failed(new FailedRow(rowRun,Objects.toString(raw.acquisition().sessionId(),""),raw.sequence()));
                s.lastRun = null;
                if(s.error==null) MaintenanceLog.SYSTEM.warn("{} 诊断 CSV 写入失败，原因 {}",raw.deviceId(),e.getClass().getSimpleName());
                if (s.error == null) log.warn("逐轮诊断 CSV 写入失败，来源 {}，开轮时间（北京时间）{}，轮次标识 {}",
                        raw.deviceId(),TIME.format(runStarted),run,e);
                s.error = "诊断文件写入失败，请检查目录和磁盘空间";
            }
        }
    }
    private static void restoreTail(Path file, Source s) throws IOException {
        s.lastSession = null;
        try (var out = new RandomAccessFile(file.toFile(),"rw")) {
            long end = out.length();
            // 先识别表头，再处理未写完的尾行。禁止将新列混入历史文件。
            s.format=CURRENT_FORMAT;
            if (end>0) {
                String header;
                try (var reader=Files.newBufferedReader(file,StandardCharsets.UTF_8)) {
                    header=reader.readLine();
                }
                if (header!=null && header.startsWith("\ufeff")) header=header.substring(1);
                if (LEGACY_HEADER.equals(header)) s.format=1;
                else if (V2_HEADER.equals(header)) s.format=2;
                else if (HEADER.equals(header)) s.format=3;
                else if (V4_HEADER.equals(header)) s.format=4;
                else if (V5_HEADER.equals(header)) s.format=5;
                else if (V6_HEADER.equals(header)) s.format=CURRENT_FORMAT;
                else throw new IOException("无法识别逐轮 CSV 表头，保留原文件");
                if (end<=header.getBytes(StandardCharsets.UTF_8).length+3) {
                    out.seek(end-1);
                    if(out.read()!='\n') throw new IOException("逐轮 CSV 表头不完整，保留原文件");
                }
            }
            while (end > 0) {
                out.seek(end-1);
                if (out.read() == '\n') break;
                end--;
            }
            if (end < out.length()) {
                // 原有续写逻辑会截去半行。先逐字节保全原文件，复制失败则不改动。
                Files.copy(file,file.resolveSibling(file.getFileName()+".partial-"+UUID.randomUUID()+".bak"));
                out.setLength(end);
            }
            if (end == 0) {
                out.write(("\ufeff"+V6_HEADER+"\r\n").getBytes(StandardCharsets.UTF_8));
                return;
            }
            long pos = end-1;
            while (pos>0) {
                out.seek(pos-1);
                if (out.read() == '\n') break;
                pos--;
            }
            if (pos==0) return;
            out.seek(pos);
            String[] keys=out.readLine().split(",",3);
            if(keys.length<3) throw new IOException("诊断 CSV 最后一行异常");
            try { s.lastSequence=Long.parseLong(keys[0]); }
            catch(NumberFormatException e) { throw new IOException("诊断 CSV 序号异常",e); }
            s.lastSession=keys[1];
        }
    }
    private static DriveBatch matchingBatch(Source s, PlcDeviceSnapshotBo raw) {
        synchronized (s.recent) {
            var it=s.recent.descendingIterator();
            while(it.hasNext()) {
                var b=it.next();
                if(!b.at().isAfter(raw.sampledAt()) && Objects.equals(b.session(),raw.acquisition().sessionId())
                        && Objects.equals(b.mapping(),raw.acquisition().mappingVersion())
                        && !b.firstRead().isBefore(raw.sampledAt().minusSeconds(3))) return b;
            }
        }
        return null;
    }
    private static String buildHeader() {
        var cols=new ArrayList<>(List.of("采集序号","采集会话","采集时间（北京时间）","来源","轮次标识","诊断首点读取时间","诊断批次完成时间","DINT字序"));
        for(int axis=1;axis<=4;axis++) {
            String label="轴"+axis+"_";
            for(String field : AXIS_FIELDS)
                cols.add(label+field);
            for(int i=0;i<14;i++) cols.add(label+RoundDiagnosticPoints.AXIS.get(i)+"_M"+(610+(axis-1)*14+i));
            cols.add(label+"轴错误编号_D"+(499+axis));
            int base=120+(axis-1)*20;
            for(var field:RoundDiagnosticPoints.DRIVE)
                cols.add(label+field.name()+"_D"+(base+field.offset())+(field.words()==2?"-D"+(base+field.offset()+1):""));
            for (var field : RoundDiagnosticPoints.DRIVE) {
                for (int word = 0; word < field.words(); word++) {
                    cols.add(label + field.name() + "原字_D" + (base + field.offset() + word));
                }
            }
        }
        return String.join(",",cols);
    }
    private String row(String run, PlcDeviceSnapshotBo raw, TelemetrySample sample, DriveBatch b, int format, Integer reference, BigDecimal representativeHeight, RoundFrameEvidence evidence, String preparation) {
        var cols=new ArrayList<String>();
        String sampled=TIME.format(raw.sampledAt())+(format>=5?" 北京时间":"");
        add(cols,raw.sequence(),raw.acquisition().sessionId(),sampled,raw.deviceId(),run,
                b==null?null:TIME.format(b.firstRead()),b==null?null:TIME.format(b.at()),lowWordFirst?"低字在前":"高字在前");
        Map<String,Integer> v=b==null?Map.of():b.values();
        for(int i=0;i<4;i++) {
            final int axis=i+1;
            var enc=rawPoint(raw,"encoderCount",axis);
            var torque=rawPoint(raw,"winchTorque",axis);
            // 工程量按转换器的固定四轴槽位排列，编码器、转矩点均缺读时仍可找到本轴绳索。
            var motor=sample.winches().size()>=axis?sample.winches().get(axis-1):null;
            add(cols,motor==null?null:motor.direction(),motor!=null && motor.heightValid()?motor.heightMeters():null,rawValue(enc));
            for(int rope=1;rope<=2;rope++) {
                var rp=rawPoint(raw,"ropeTension",i*2+rope);
                var processed=rp==null?null:sample.ropes().stream().filter(r->Objects.equals(rp.winchId(),r.winchId())
                        && rp.sensorId()!=null && rp.sensorId().equals(r.sensorId())).findFirst().orElse(null);
                add(cols,processed!=null && processed.valid()?processed.tension():null,rawValue(rp));
            }
            add(cols,motor!=null && motor.torqueValid()?motor.torqueKg():null,rawValue(torque));
            for(int bit=0;bit<14;bit++) add(cols,v.get("M"+(610+i*14+bit)));
            add(cols,v.get("D"+(500+i)));
            int base=120+i*20;
            for(var field:RoundDiagnosticPoints.DRIVE) {
                Integer a=v.get("D"+(base+field.offset()));
                Integer z=v.get("D"+(base+field.offset()+1));
                Integer value=null;
                if(a!=null && field.words()==1) value=(int)a.shortValue();
                if(a!=null && z!=null && field.words()==2) value=lowWordFirst?(z<<16)|a:(a<<16)|z;
                add(cols,value);
            }
            for(int n=0;n<20;n++) add(cols,v.get("D"+(base+n)));
        }
        if (format>=2) {
            var groups=raw.acquisition().readGroups();
            String group=groups.isEmpty()?Objects.toString(raw.acquisition().group(),""):
                    groups.stream().map(Enum::name).sorted().collect(java.util.stream.Collectors.joining("+"));
            add(cols,format,raw.acquisition().mappingVersion(),group,
                    validValue(raw,"automaticRunState"),validValue(raw,"systemState"),validValue(raw,"operationMode"),
                    representativeHeight,reference);
            for(int i=1;i<=4;i++) {
                var enc=rawPoint(raw,"encoderCount",i);
                var motor=sample.winches().size()>=i?sample.winches().get(i-1):null;
                boolean speed=motor!=null && motor.speedValid() && motor.speed()!=null;
                add(cols,enc!=null && enc.valid() && enc.value()!=null?1:0,
                        enc==null?null:enc.observedAt(),
                        motor!=null && ("STOP".equals(motor.direction()) || "UP".equals(motor.direction()) || "DOWN".equals(motor.direction()))?1:0,
                        speed?motor.speed():null,speed?1:0);
            }
        }
        if (format>=3) for (int i=1;i<=4;i++) add(cols,rawValue(rawPoint(raw,"winchSpeed",i)));
        if (format>=4) {
            add(cols,raw.acquisition().policyVersion(),evidence==null?null:evidence.rule(),
                    evidence==null?null:evidence.interval(),evidence==null?null:evidence.commonAxis(),
                    evidence==null?null:evidence.millis(),evidence==null?null:evidence.legacyMovement(),
                    evidence==null?null:evidence.setting(),preparation);
            for (int i=0;i<4;i++) {
                var axis=evidence==null || i>=evidence.axes().size()?null:evidence.axes().get(i);
                if (axis==null) add(cols,null,null,null,null,null,null,null);
                else add(cols,axis.ownHeight(),axis.heightSource(),axis.effectiveHeight(),axis.speed(),
                        axis.speedSource(),axis.speedAxes(),axis.missingReason());
            }
        }
        if (format>=6) for (var signal:RoundDiagnosticPoints.SIGNALS) add(cols,v.get(signal.symbol()));
        return String.join(",",cols)+"\r\n";
    }
    private static BigDecimal validValue(PlcDeviceSnapshotBo raw,String field) {
        var point=rawPoint(raw,field,1);
        return point!=null && point.valid()?point.value():null;
    }
    private static PlcDeviceSnapshotBo.Point rawPoint(PlcDeviceSnapshotBo raw,String field,int index) {
        return raw.points().stream().filter(p->p.index()==index && field.equals(p.field())).findFirst().orElse(null);
    }
    private static BigDecimal rawValue(PlcDeviceSnapshotBo.Point point) { return point==null?null:point.rawValue(); }
    private static void add(List<String> cols,Object... values) {
        for(Object value:values) {
            String cell=value instanceof BigDecimal d?d.toPlainString():Objects.toString(value,"");
            if(cell.contains(",") || cell.contains("\"") || cell.contains("\n") || cell.contains("\r"))
                cell="\""+cell.replace("\"","\"\"")+"\"";
            cols.add(cell);
        }
    }
}
