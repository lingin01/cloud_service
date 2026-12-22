package com.company.project.repository.cleaning;

import com.company.project.domain.bo.LastMeasuredHeight;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import static com.company.project.repository.cleaning.SchemaJdbc.*;

/** 首页启动恢复专用。按设备标识读取实测值，格高和力值上下文不能当作本轴位置。 */
final class LastMeasuredHeightStore {
    private final SchemaJdbc db;
    LastMeasuredHeightStore(SchemaJdbc db) { this.db=db; }
    private record Axis(long device,String key) {}
    private record Binding(long source,long site,Axis axis) {}
    private record Batch(long id,Instant at,String axes,String points,String sampleTime) {}
    static final String SCOPE = """
            SELECT s.id,s.system_id,d.id,d.runtime_key
            FROM data_source s JOIN power_device d ON d.system_id=s.system_id
            WHERE s.source_code=:src AND d.enabled=1 AND d.deleted=0 AND d.slot_no BETWEEN 1 AND 4
            """;
    static final String STATE = """
            SELECT state_json,last_valid_at FROM system_last_state WHERE system_id=:site
            """;
    static final String LEGACY = """
            SELECT actual_value,sampled_at FROM component_sample
            WHERE system_id=:site AND source_id=:source AND device_id=:device AND metric_code='HEIGHT'
              AND unit='m' AND quality='GOOD' AND sample_origin='MEASURED' AND actual_value>=0
              AND (raw_value IS NULL OR raw_value<>0)
            """;
    // 先对锚点分页，再只读取四轴高度和对应点的原码、观测时刻。
    static final String BATCHES = """
            SELECT p.id,p.sampled_at,
                   CASE WHEN JSON_UNQUOTE(JSON_EXTRACT(c.batch_snapshot,'$.sample.deviceId'))=:code
                           AND JSON_UNQUOTE(JSON_EXTRACT(c.batch_snapshot,'$.raw.deviceId'))=:code
                           AND JSON_UNQUOTE(JSON_EXTRACT(c.batch_snapshot,'$.raw.online'))='true'
                        THEN JSON_EXTRACT(c.batch_snapshot,'$.sample.winches') END,
                   (SELECT JSON_ARRAYAGG(JSON_OBJECT('axis',v.axis_key,'field',v.field_name,
                           'valid',v.point_valid,'value',v.engineering,'raw',v.raw_value,'at',v.point_at))
                    FROM JSON_TABLE(c.batch_snapshot,'$.raw.points[*]' COLUMNS(
                        axis_key VARCHAR(191) PATH '$.winchId', field_name VARCHAR(64) PATH '$.field',
                        point_valid INT PATH '$.valid', engineering DECIMAL(30,10) PATH '$.value',
                        raw_value DECIMAL(30,10) PATH '$.rawValue', point_at VARCHAR(64) PATH '$.observedAt')) v
                    WHERE v.field_name IN ('encoderCount','winchHeight')),
                   JSON_UNQUOTE(JSON_EXTRACT(c.batch_snapshot,'$.sample.sampledAt'))
            FROM (
                SELECT id,sampled_at FROM component_sample
                WHERE system_id=:site AND source_id=:source AND batch_anchor=1 AND batch_snapshot IS NOT NULL
                  AND sample_origin='MEASURED' %s
                ORDER BY sampled_at DESC,id DESC LIMIT 32
            ) p JOIN component_sample c ON c.id=p.id
            ORDER BY p.sampled_at DESC,p.id DESC
            """;

    Map<String,LastMeasuredHeight> read(String source) {
        var bindings=db.jdbc.query(SCOPE,args("src",source),(r,n)->new Binding(
                r.getLong(1),r.getLong(2),new Axis(r.getLong(3),r.getString(4))));
        if (bindings.isEmpty()) return Map.of();
        long src=bindings.get(0).source(),site=bindings.get(0).site();
        var axes=new LinkedHashSet<String>();
        var best=new HashMap<String,LastMeasuredHeight>();
        for(var row:bindings) {
            if (src!=row.source() || site!=row.site())
                throw new IllegalStateException("无法唯一确定高度恢复的采集来源");
            var key=row.axis().key();
            if (key==null || key.isBlank() || !axes.add(key)) throw new IllegalStateException("高度恢复遇到空或重复的动力设备标识");
        }
        db.jdbc.query(STATE,args("site",site),(org.springframework.jdbc.core.RowCallbackHandler)r->{
            var state=db.read(r.getString(1),JsonNode.class);
            state(state,instant(r.getObject(2)),source,src,axes,best);
        });
        for(var row:bindings) {
            var axis=row.axis();
            var params=args("site",site,"source",src,"device",axis.device());
            var previous=best.get(axis.key());
            if (previous!=null) params.addValue("floor",time(previous.observedAt().truncatedTo(ChronoUnit.MILLIS)));
            db.jdbc.query(LEGACY+(previous==null?"":" AND sampled_at>=:floor")
                     +" ORDER BY sampled_at DESC,id DESC LIMIT 1",params,
                     (org.springframework.jdbc.core.RowCallbackHandler)r->keep(best,axis.key(),r.getBigDecimal(1),instant(r.getObject(2))));
        }
        Batch cursor=null;
        for (;;) {
            Instant floor=axes.stream().allMatch(best::containsKey)
                    ? best.values().stream().map(LastMeasuredHeight::observedAt).min(Instant::compareTo).orElseThrow()
                          .truncatedTo(ChronoUnit.MILLIS) : null;
            var params=args("site",site,"source",src,"code",source);
            String where="";
            if (floor!=null) { where+=" AND sampled_at>=:floor";params.addValue("floor",time(floor)); }
            if (cursor!=null) {
                where+=" AND (sampled_at<:before OR (sampled_at=:before AND id<:id))";
                params.addValue("before",time(cursor.at())).addValue("id",cursor.id());
            }
            var page=db.jdbc.query(BATCHES.formatted(where),params,
                    (r,n)->new Batch(r.getLong(1),instant(r.getObject(2)),r.getString(3),r.getString(4),r.getString(5)));
            for(var batch:page) if (batch.axes()!=null && batch.points()!=null) {
                var observed=parseTime(batch.sampleTime());
                anchored(db.read(batch.axes(),JsonNode.class),db.read(batch.points(),JsonNode.class),
                        observed==null?batch.at():observed,axes,best);
            }
            if (page.size()<32) break;
            cursor=page.get(page.size()-1);
        }
        return Map.copyOf(best);
    }

    static void state(JsonNode state,Instant validAt,String source,long src,Set<String> axes,Map<String,LastMeasuredHeight> best) {
        var saved=state.path("lastMeasuredHeights").path(Long.toString(src));
        for(String key:axes) {
            // 显示检查点独立于本机实测，绝不作为恢复后选取参考轴的证据。
            var display=saved.path("_display").path(key);
            keep(best,key,number(display.get("meters")),parseTime(display.path("observedAt").asText(null)));
            var value=saved.path(key);
            keep(best,key,number(value.get("meters")),parseTime(value.path("observedAt").asText(null)));
        }
        // 新格式的逐点时刻具有优先权。空来源或空轴同样表示此处没有可恢复的实测，
        // 继续由归档查找，不能把顶层整批时刻写成该轴的一次新测量。
        if (state.has("lastMeasuredHeights")) return;
        // 旧版系统状态按系统存一行，恢复前必须核实行内来源。仅更新过通信状态时使用原采样时刻。
        if (!source.equals(state.path("deviceId").asText()) ||
                validAt==null && !state.path("status").path("online").asBoolean()) return;
        var at=parseTime(state.path("sampledAt").asText(null));
        if (at==null) at=validAt;
        for(var w:state.path("winches")) {
            var key=w.path("winchId").asText();
            if (axes.contains(key) && w.path("online").asBoolean(true) && w.path("heightValid").asBoolean())
                keep(best,key,number(w.get("heightMeters")),at);
        }
    }
    static void anchored(JsonNode winches,JsonNode points,Instant frameAt,Set<String> axes,Map<String,LastMeasuredHeight> best) {
        for(var w:winches) {
            var key=w.path("winchId").asText();
            if (!axes.contains(key) || !w.path("online").asBoolean(true) || !w.path("heightValid").asBoolean()) continue;
            JsonNode encoder=null,direct=null;
            boolean duplicate=false;
            for(var p:points) {
                if (!key.equals(p.path("axis").asText()) || p.path("valid").asInt()!=1) continue;
                if ("encoderCount".equals(p.path("field").asText())) {duplicate|=encoder!=null; encoder=p;}
                if ("winchHeight".equals(p.path("field").asText())) {duplicate|=direct!=null; direct=p;}
            }
            var used=encoder!=null?encoder:direct;
            if (duplicate || used==null) continue;
            var value=number(used.get("value"));
            if (value==null || used==encoder && (value.signum()==0
                    || used.path("raw").isNumber() && used.path("raw").decimalValue().signum()==0)) continue;
            var at=parseTime(used.path("at").asText(null));
            // 老点表无逐点时刻时沿用同批采样时刻，新点表仍保留实际的逐点观测时间。
            if (at==null) at=frameAt;
            if (at!=null && !at.isAfter(frameAt))
                keep(best,key,number(w.get("heightMeters")),at);
        }
    }
    private static BigDecimal number(JsonNode value) {return value!=null && value.isNumber()?value.decimalValue():null;}
    private static void keep(Map<String,LastMeasuredHeight> best,String key,BigDecimal height,Instant at) {
        if (height==null || height.signum()<0 || at==null) return;
        if (!best.containsKey(key) || at.isAfter(best.get(key).observedAt())) best.put(key,new LastMeasuredHeight(height,at));
    }
    static Instant parseTime(String value) {
        if (value==null || value.isBlank() || "null".equals(value)) return null;
        try { return Instant.parse(value); }
        catch (java.time.format.DateTimeParseException ignored) {
            try { var t=new BigDecimal(value);long s=t.setScale(0,RoundingMode.FLOOR).longValueExact();
                return Instant.ofEpochSecond(s,t.subtract(BigDecimal.valueOf(s)).movePointRight(9).intValue());
            } catch (RuntimeException unsupported) { return null; }
        }
    }
}
