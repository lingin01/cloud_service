package com.company.project.repository.cleaning;

import com.company.project.domain.bo.LastMeasuredHeight;
import com.company.project.domain.bo.TelemetrySample;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.*;

/** 整机按收件时刻保留状态，各来源的本机高度按各自的实测时刻合并。 */
final class HeightCheckpoint {
    private HeightCheckpoint() {}
    record Previous(Instant receivedAt,long configVersion,Instant validAt,String source,String bucket,String legacy) {}

    /** 旧队列条目没有逐点时刻；新条目的空集合表示本批没有实测高度。 */
    static Map<String,LastMeasuredHeight> measurements(TelemetrySample sample,Map<String,LastMeasuredHeight> observed) {
        var eligible=LastMeasuredHeight.from(sample);
        if(observed==null || eligible.isEmpty()) return eligible;
        if(observed.isEmpty()) return Map.of();
        var unique=new HashSet<String>();
        var duplicate=new HashSet<String>();
        for(var axis:sample.winches()) if(!unique.add(axis.winchId())) duplicate.add(axis.winchId());
        var result=new LinkedHashMap<String,LastMeasuredHeight>();
        observed.forEach((key,value)->{
            var actual=eligible.get(key);
            if(actual!=null && !duplicate.contains(key) && value!=null && value.meters().compareTo(actual.meters())==0
                    && !value.observedAt().isAfter(sample.sampledAt())) result.put(key,value);
        });
        return result;
    }

    static Map<String,Object> changes(SchemaJdbc db,long site,long source,String name,Previous previous,
                                      Map<String,LastMeasuredHeight> measured) {
        var result=new LinkedHashMap<String,Object>();
        var known=new HashMap<String,LastMeasuredHeight>();
        if (previous!=null && previous.bucket()!=null) {
            var bucket=db.read(previous.bucket(),JsonNode.class);
            bucket.fields().forEachRemaining(entry->{
                var node=entry.getValue();
                var meters=node.get("meters");
                var at=LastMeasuredHeightStore.parseTime(node.path("observedAt").asText(null));
                if(meters!=null && meters.isNumber() && meters.decimalValue().signum()>=0 && at!=null)
                    known.put(entry.getKey(),new LastMeasuredHeight(meters.decimalValue(),at));
            });
        }
        // 安装前只有整机快照时，首次替换前把原来可核实的本机高度并入同一份检查点。
        if (previous!=null && previous.legacy()!=null && previous.source()!=null) {
            var old=db.read(previous.legacy(),JsonNode.class);
            var axes=new HashSet<String>();
            old.path("winches").forEach(w->{String k=w.path("winchId").asText(""); if(!k.isBlank()) axes.add(k);});
            var oldSource=previous.source().equals(name)?Optional.of(source):
                    db.jdbc.queryForList("SELECT id FROM data_source WHERE system_id=:site AND source_code=:code",
                            SchemaJdbc.args("site",site,"code",previous.source()),Long.class).stream().findFirst();
            oldSource.ifPresent(id->{
                var oldReadings=new HashMap<String,LastMeasuredHeight>();
                LastMeasuredHeightStore.state(old,previous.validAt(),previous.source(),id,axes,oldReadings);
                oldReadings.entrySet().removeIf(e->e.getValue().meters().signum()<0);
                if(id==source) known.putAll(oldReadings);
                if(!oldReadings.isEmpty()) result.put(Long.toString(id),jsonValues(oldReadings));
            });
        }
        var additions=newer(known,measured);
        if(!additions.isEmpty()) {
            // 同一来源首次升级时保留旧轴，再叠加本次实际变更。
            if(previous!=null && previous.legacy()!=null) additions=merge(known,additions);
            result.put(Long.toString(source),jsonValues(additions));
        }
        return result;
    }
    static Map<String,LastMeasuredHeight> newer(Map<String,LastMeasuredHeight> known,Map<String,LastMeasuredHeight> measured) {
        var result=new LinkedHashMap<String,LastMeasuredHeight>();
        measured.forEach((key,value)->{
            var old=known.get(key);
            if(!key.isBlank() && value.meters().signum()>=0 && (old==null || value.observedAt().isAfter(old.observedAt())))
                result.put(key,value);
        });
        return result;
    }
    private static Map<String,LastMeasuredHeight> merge(Map<String,LastMeasuredHeight> old, Map<String,LastMeasuredHeight> additional) {
        var result=new LinkedHashMap<>(old); result.putAll(additional); return result;
    }
    static void addDisplay(Map<String,Object> patch,long source,Previous previous,Map<String,LastMeasuredHeight> display,SchemaJdbc db) {
        if(display.isEmpty()) return;
        var known=new HashMap<String,LastMeasuredHeight>();
        if(previous!=null && previous.bucket()!=null) {
            db.read(previous.bucket(),JsonNode.class).path("_display").fields().forEachRemaining(entry->{
                var n=entry.getValue();
                var at=LastMeasuredHeightStore.parseTime(n.path("observedAt").asText(null));
                if(at!=null && n.path("meters").isNumber())
                    known.put(entry.getKey(),new LastMeasuredHeight(n.path("meters").decimalValue(),at));
            });
        }
        var additions=newer(known,display);
        if(additions.isEmpty()) return;
        String key=Long.toString(source);
        var bucket=new LinkedHashMap<String,Object>();
        if(patch.get(key) instanceof Map<?,?> actual) actual.forEach((k,v)->bucket.put(k.toString(),v));
        bucket.put("_display",jsonValues(additions));
        patch.put(key,bucket);
    }
    private static Map<String,Object> jsonValues(Map<String,LastMeasuredHeight> readings) {
        var result=new LinkedHashMap<String,Object>();
        readings.forEach((key,h)->result.put(key,Map.of("meters",h.meters(),"observedAt",h.observedAt().toString())));
        return result;
    }
}
