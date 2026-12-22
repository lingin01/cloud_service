package com.company.project.service.cleaning;

import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.PlcReadGroup;
import java.math.*;
import com.company.project.domain.bo.telemetry.SharedHeightSelection.Point;
import static com.company.project.domain.bo.telemetry.SharedHeightSelection.RULE;
import java.util.*;

/** 在历史处理线程、明细抽样前取同批八绳。每档只需保留两端，距上一档最远的必在两端之一。 */
public final class SharedHeightCurve {

    private static final BigDecimal STEP=new BigDecimal("0.50");

    private final SortedMap<BigDecimal,List<Point>> bounds=new TreeMap<>();
    private static final Comparator<Point> TIE=Comparator.comparing((Point p)->p.measuredHeight().subtract(p.height()).abs())
            .thenComparing(Point::at).thenComparing(Point::session).thenComparingLong(Point::sequence);
    private static final Comparator<Point> LOW=Comparator.comparing(Point::total).thenComparing(TIE);
    private static final Comparator<Point> HIGH=Comparator.comparing(Point::total).reversed().thenComparing(TIE);

    void accept(Map<String,Object> configuration,PlcDeviceSnapshotBo raw,TelemetrySample sample) {
        if (!RULE.equals(configuration.get("sharedHeightRule"))
                || !(configuration.get("representativeRopeKeys") instanceof List<?> keys) || keys.size()!=8
                || !raw.online() || raw.acquisition().sessionId()==null
                || !raw.acquisition().readGroups().contains(PlcReadGroup.SENSOR_FORCE)
                || !raw.acquisition().readGroups().contains(PlcReadGroup.HEIGHT_SPEED)) return;
        var slot=ForceDetailRetention.referenceSlot(raw,sample);
        if (slot==null) return;
        var h=sample.winches().get(slot-1).heightMeters();
        if (h==null) return;
        var bucket=h.setScale(2,RoundingMode.HALF_UP).divide(STEP,0,RoundingMode.CEILING).multiply(STEP);
        if (configuration.get("heightMin") instanceof Number min && bucket.compareTo(new BigDecimal(min.toString()))<0
                || configuration.get("heightMax") instanceof Number max && bucket.compareTo(new BigDecimal(max.toString()))>0) return;
        var ropes=new TreeMap<String,BigDecimal>();
        for (var rope:sample.ropes()) {
            if (!rope.valid() || rope.sensorId()==null || !keys.contains(rope.sensorId())
                    || rope.tension()==null || rope.displayTensionKg()==null) continue;
            if (ropes.put(rope.sensorId(),rope.displayTensionKg())!=null) return;
        }
        if (ropes.size()!=8) return;
        var total=ropes.values().stream().reduce(BigDecimal.ZERO,BigDecimal::add);
        add(new Point(bucket,h,slot,raw.acquisition().sessionId(),raw.sequence(),raw.sampledAt(),Map.copyOf(ropes),total));
    }

    void add(Point p) {
        var old=bounds.get(p.height());
        if (old==null) { bounds.put(p.height(),List.of(p)); return; }
        var lo=old.get(0); var hi=old.get(old.size()-1);
        if (LOW.compare(p,lo)<0) lo=p;
        if (HIGH.compare(p,hi)<0) hi=p;
        bounds.put(p.height(),lo==hi?List.of(lo):List.of(lo,hi));
    }

    List<Point> checkpoint() {
        return bounds.isEmpty()?List.of():bounds.values().stream().flatMap(Collection::stream).toList();
    }

    List<Point> selected(){return choose(bounds);}

    static List<Point> choose(SortedMap<BigDecimal,List<Point>> candidates) {
        var result=new ArrayList<Point>();
        for (var group:candidates.values()) {
            var previous=result.isEmpty()?null:result.get(result.size()-1).total();
            // 首档保留合力峰值。以后比较与上一档的绝对变化，平局依次取最近高度、较早批次。
            var order=Comparator.comparing((Point p)->previous==null?p.total():p.total().subtract(previous).abs())
                    .reversed().thenComparing(TIE);
            group.stream().min(order).ifPresent(result::add);
        }
        return List.copyOf(result);
    }
}
