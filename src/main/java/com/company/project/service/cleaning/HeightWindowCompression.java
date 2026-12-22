package com.company.project.service.cleaning;

import com.company.project.domain.bo.TelemetrySample.RopeSample;
import com.company.project.domain.bo.telemetry.RunHistoryBo;
import com.company.project.domain.bo.telemetry.RunHistoryBo.*;
import java.math.*;
import java.util.*;

/**
 * 为每台绞机在每轮的每个 0.5 米高度区间选择一笔实测作为曲线代表点。
 * 各指标共用同一批代表点，区间汇总仍累计区间内的有效读数。
 */
public final class HeightWindowCompression {
    private static final BigDecimal STEP=new BigDecimal("0.5");
    private static final Set<String> SOURCES=Set.of("ROPE1","ROPE2","SERVO","ROPE_TOTAL","SPEED");
    // 按槽位跟踪当前区间，按采集序号汇总等待写出的已封口采样。
    private final Map<Integer,Window> active=new TreeMap<>();
    private final Map<String,SavedFrame> completed=new LinkedHashMap<>();
    // 同一轮再次进入同一高度区间时保留原代表点，延续该区间的统计。
    private final Map<Integer,Map<BigDecimal,SavedFrame>> selectedHeights=new HashMap<>();
    // 同一连续上行段内，上一已封口区间代表点的双绳总力可作为波动基准。
    private final Map<Integer,BigDecimal> previousTotal=new HashMap<>();
    private final BigDecimal absoluteKg,relative;
    private final BigDecimal minimumHeight,maximumHeight;
    private final boolean useReferenceHeight;
    /** 默认波动阈值为 5 kg 和 5%，选点时取两者换算后的较大值。 */
    HeightWindowCompression(){this(new BigDecimal("5"),new BigDecimal("0.05"));}
    /** 使用本轮固化的绝对和相对阈值，比例以 0 到 1 表示。 */
    HeightWindowCompression(BigDecimal absoluteKg,BigDecimal relative){this(absoluteKg,relative,null,null);}
    HeightWindowCompression(BigDecimal absoluteKg,BigDecimal relative,BigDecimal minimumHeight,BigDecimal maximumHeight){
        this(absoluteKg,relative,minimumHeight,maximumHeight,false);
    }
    HeightWindowCompression(BigDecimal absoluteKg,BigDecimal relative,BigDecimal minimumHeight,BigDecimal maximumHeight,
                            boolean useReferenceHeight){
        if(absoluteKg==null||absoluteKg.signum()<0||relative==null||relative.signum()<0||relative.compareTo(BigDecimal.ONE)>0)
            throw new IllegalArgumentException("历史区间波动阈值无效");
        this.absoluteKg=absoluteKg;this.relative=relative;
        this.minimumHeight=minimumHeight;this.maximumHeight=maximumHeight;
        this.useReferenceHeight=useReferenceHeight;
    }
    /** 在历史回算时复用保存该轮代表点的区间规则。调用方先核实上行批次和连续段。 */
    public static List<SavedFrame> replay(List<SavedFrame> frames, Map<Long,Map<Integer,String>> segments,
                                          BigDecimal absoluteKg, BigDecimal relative,
                                          BigDecimal minimumHeight, BigDecimal maximumHeight) {
        return replay(frames,frame->segments.get(frame.sequence()),absoluteKg,relative,minimumHeight,maximumHeight);
    }

    static List<SavedFrame> replayBySample(List<SavedFrame> frames, Map<String,Map<Integer,String>> segments,
                                          BigDecimal absoluteKg, BigDecimal relative,
                                          BigDecimal minimumHeight, BigDecimal maximumHeight) {
        return replay(frames,frame->segments.get(frame.sampleKey()),absoluteKg,relative,minimumHeight,maximumHeight);
    }

    private static List<SavedFrame> replay(List<SavedFrame> frames,java.util.function.Function<SavedFrame,Map<Integer,String>> segments,
                                           BigDecimal absoluteKg,BigDecimal relative,BigDecimal minimumHeight,BigDecimal maximumHeight) {
        var compression = new HeightWindowCompression(absoluteKg, relative, minimumHeight, maximumHeight);
        for (var frame : frames) {
            var current = segments.apply(frame);
            for (int slot = 1; slot <= frame.sample().winches().size(); slot++) {
                var segment = current==null?null:current.get(slot);
                if (segment == null) compression.finish(slot);
                else compression.observe(slot, segment, frame);
            }
        }
        compression.finishAll();
        return compression.drain();
    }
    private static RopeSample rope(SavedFrame frame,int slot,int channel) {
        var ropes=frame.sample().ropes();
        int index=(slot-1)*2+channel;
        if (index>=ropes.size()) return null;
        var rope=ropes.get(index);
        var detail=frame.detailPoints().get(slot);
        return detail==null || rope.sensorId()!=null && detail.sensors().contains(rope.sensorId())?rope:null;
    }
    private static BigDecimal totalForce(SavedFrame frame,int slot) {
        if (!frame.detailPoints().containsKey(slot)) return frame.sample().winches().get(slot-1).totalTension();
        var first=rope(frame,slot,0);
        var second=rope(frame,slot,1);
        return first!=null && second!=null && first.tension()!=null && second.tension()!=null
                ?first.tension().add(second.tension()):null;
    }
    /** 将候选的双绳总力和完整采样绑定，避免曲线把不同批次的指标拼在一起。 */
    private record Candidate(BigDecimal value,SavedFrame frame) { }
    /** 单台绞机当前高度区间的统计、代表点候选和波动基准。 */
    private final class Window {
        final int slot;final BigDecimal height;final String segment;
        final Map<String,Measure> measures=new TreeMap<>(),speeds=new TreeMap<>();
        final BigDecimal absoluteKg,relative;
        final SavedFrame alreadySelected;
        private int bestCoverage;
        private BigDecimal reference;
        private Candidate minimum,maximum;
        private SavedFrame nearest;
        Window(int slot,BigDecimal height,String segment,BigDecimal absoluteKg,BigDecimal relative,
               BigDecimal reference,SavedFrame alreadySelected){
            this.slot=slot;this.height=height;this.segment=segment;this.absoluteKg=absoluteKg;this.relative=relative;
            this.reference=reference;this.alreadySelected=alreadySelected;
            // 再次进入同一区间时，从已有代表点恢复累计值。
            if(alreadySelected!=null) {
                var selection=alreadySelected.selections().get(slot);
                measures.putAll(selection.intervalMeasures());
                speeds.putAll(selection.intervalSpeeds());
            }
        }
        /** 累计本批有效测量，并在首次进入区间时更新代表点候选。 */
        void observe(SavedFrame frame,BigDecimal observedHeight) {
            var w=frame.sample().winches().get(slot-1);
            var first=rope(frame,slot,0);var second=rope(frame,slot,1);
            var detail=frame.detailPoints().get(slot);
            var speed=com.company.project.domain.bo.ForceReadingPrecision.nonnegativeSpeed(detail==null?w.speed():detail.speed());
            var display=frame.sample().speedDisplay()==null?null:frame.sample().speedDisplay().devices().get(w.winchId());
            var measuredSpeed=(detail!=null && (detail.speedReferenceSlot()!=null || detail.speedBasis()==DetailSpeedBasis.APPLIED_SETTING)
                    || display!=null && "APPLIED_SETTING".equals(display.source()))?null:speed;
            var total=totalForce(frame,slot);
            boolean servo=detail==null||detail.servo();
            Map<String,BigDecimal> values=new LinkedHashMap<>();
            values.put("ROPE1",first==null?null:first.tension());
            values.put("ROPE2",second==null?null:second.tension());
            values.put("SERVO",servo?w.torqueKg():null);values.put("ROPE_TOTAL",total);values.put("SPEED",speed);
            values.put("DISPLAY_ROPE1",first!=null&&first.valid()?first.displayTensionKg():null);
            values.put("DISPLAY_ROPE2",second!=null&&second.valid()?second.displayTensionKg():null);
            values.put("DISPLAY_SERVO",servo&&w.torqueValid()?w.displayTorqueKg():null);
            if (values.get("DISPLAY_ROPE1") != null && values.get("DISPLAY_ROPE2") != null)
                values.put("DISPLAY_ROPE_TOTAL", values.get("DISPLAY_ROPE1").add(values.get("DISPLAY_ROPE2")));
            // 按指标分别统计，只在该指标有效时累计对应的同批速度。
            values.forEach((source,value)->{
                if(value==null || "SPEED".equals(source) && measuredSpeed==null)return;
                RunHistoryTracker.add(measures,source,value,frame.sampledAt(),observedHeight);
                if(measuredSpeed!=null)RunHistoryTracker.add(speeds,source,measuredSpeed,frame.sampledAt(),observedHeight);
            });
            // 已选定的代表点继续沿用，本批只补充统计。
            if(alreadySelected!=null)return;
            if(reference==null)reference=total;
            // 优先选择有效指标最多的一批，双绳总力由两根绳的拉力推导，不重复计入完整度。
            int coverage=0;
            for(String source:List.of("ROPE1","ROPE2","SERVO","SPEED"))if(values.get(source)!=null)coverage++;
            if(coverage==0||coverage<bestCoverage)return;
            if(coverage>bestCoverage) {
                bestCoverage=coverage;
                nearest=null;minimum=null;maximum=null;
            }
            // 在相同完整度中，分别跟踪最靠近区间终点的一批和双绳总力的极值。
            nearest=nearest==null?frame:nearer(nearest,frame);
            if(total!=null) {
                var candidate=new Candidate(total,frame);
                if(minimum==null||total.compareTo(minimum.value())<0
                        ||total.compareTo(minimum.value())==0&&nearer(minimum.frame(),frame)==frame)minimum=candidate;
                if(maximum==null||total.compareTo(maximum.value())>0
                        ||total.compareTo(maximum.value())==0&&nearer(maximum.frame(),frame)==frame)maximum=candidate;
            }
        }
        /** 比较距区间终点的距离，相同距离优先取采集序号较新的一笔。 */
        private SavedFrame nearer(SavedFrame a,SavedFrame b) {
            BigDecimal da=sampleHeight(a,slot).subtract(height).abs();
            BigDecimal db=sampleHeight(b,slot).subtract(height).abs();
            int order=da.compareTo(db);
            return order<0?a:order>0?b:a.sampledAt().isAfter(b.sampledAt())
                    || a.sampledAt().equals(b.sampledAt()) && a.sequence()>b.sequence()?a:b;
        }
        /** 波动达到阈值时优先保留变化最大的一批，其余情况取最靠近区间终点的一批。 */
        private SavedFrame representative() {
            if(alreadySelected!=null)return alreadySelected;
            if(minimum==null)return nearest;
            BigDecimal lowChange=minimum.value().subtract(reference).abs(),highChange=maximum.value().subtract(reference).abs();
            int order=lowChange.compareTo(highChange);
            SavedFrame changed=order>0?minimum.frame():order<0?maximum.frame():nearer(minimum.frame(),maximum.frame());
            BigDecimal delta=lowChange.max(highChange),threshold=absoluteKg.max(reference.abs().multiply(relative));
            return delta.signum()>0&&delta.compareTo(threshold)>=0?changed:nearest;
        }
        /** 封口时把区间统计附到代表点上，保留该笔原始快照、实测值和所属上行段。 */
        SavedFrame close() {
            var frame=representative();
            if(frame==null)return null;
            String savedSegment=alreadySelected==null?segment:alreadySelected.selections().get(slot).segmentCode();
            // 选点标记供历史读取区分共享代表点、区间终点坐标和速度来源。
            var selection=new Selection(height,true,savedSegment,64|128|32,SOURCES,measures,speeds);
            return new SavedFrame(frame.sampleKey(),frame.recordCode(),frame.sequence(),frame.sampledAt(),
                    Map.of(slot,selection),frame.raw(),frame.sample(),frame.detailPoints());
        }
    }
    /** 只接收有有效高度的上行批次，跨高度区间或上行段时先封口当前区间。 */
    void observe(int slot,String segment,SavedFrame frame) {
        observe(slot,segment,frame,sampleHeight(frame,slot));
    }

    void observe(int slot,String segment,SavedFrame frame,BigDecimal height) {
        var winch=frame.sample().winches().get(slot-1);
        var detail=frame.detailPoints().get(slot);
        if ((detail==null?!"UP".equals(winch.direction()):detail.motion()!=DetailMotion.UP)||height==null){finish(slot);return;}
        // 先按厘米取整，再向上归入 0.5 米区间终点，吸收编码器在边界附近的量化误差。
        BigDecimal bucket=height.setScale(2,RoundingMode.HALF_UP).divide(STEP,0,RoundingMode.CEILING).multiply(STEP);
        if(minimumHeight!=null)bucket=bucket.max(minimumHeight);
        if(maximumHeight!=null)bucket=bucket.min(maximumHeight);
        Window window=active.get(slot);
        if(window!=null&&!window.segment.equals(segment)){finish(slot);window=null;}
        if(window!=null&&window.height.compareTo(bucket)!=0){closeWindow(slot);window=null;}
        if(window==null){
            var earlier=selectedHeights.getOrDefault(slot,Map.of()).get(bucket);
            window=new Window(slot,bucket,segment,absoluteKg,relative,previousTotal.get(slot),earlier);
            active.put(slot,window);
        }
        window.observe(frame,height);
    }
    private BigDecimal sampleHeight(SavedFrame frame,int slot) {
        var detail=frame.detailPoints().get(slot);
        if (detail!=null && detail.heightReferenceSlot()!=null) return detail.height();
        return useReferenceHeight?ForceDetailRetention.effectiveHeight(frame,slot):frame.sample().winches().get(slot-1).heightMeters();
    }
    /** 记录区间代表点，并为同一上行段的下一区间更新双绳总力基准。 */
    private void closeWindow(int slot){
        Window window=active.remove(slot);
        if(window==null)return;
        var frame=window.close();
        if(frame==null)return;
        selectedHeights.computeIfAbsent(slot,k->new TreeMap<>()).put(window.height,frame);
        complete(frame);
        var total=totalForce(frame,slot);
        if(total!=null)previousTotal.put(slot,total);
    }
    /** 结束一台设备的上行段，同时清除该段的波动基准。 */
    void finish(int slot){closeWindow(slot);previousTotal.remove(slot);}
    /** 暂停或结束一轮时，依次结算所有设备尚开放的区间。 */
    void finishAll(){for(Integer slot:new ArrayList<>(active.keySet()))finish(slot);}
    /** 同一采集批次可被多台绞机选中，按序号合并各槽位的选点信息。 */
    private void complete(SavedFrame frame){completed.merge(frame.sampleKey(),frame,RunHistoryBo::mergeFrames);}
    /** 取出本次新封口或更新的代表点，交给轮次跟踪器写入历史。 */
    List<SavedFrame> drain(){var result=completed.values().stream().sorted(Comparator.comparing(SavedFrame::sampledAt)
            .thenComparingLong(SavedFrame::sequence)).toList();completed.clear();return result;}
}
