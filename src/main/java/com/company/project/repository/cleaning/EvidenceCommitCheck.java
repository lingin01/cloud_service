package com.company.project.repository.cleaning;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

/** 仅认可已正式结算且能逐点追溯到采集键的自动轮。每次复核重新读取已提交数据。 */
@Repository
@ConditionalOnProperty(prefix="cleaning.history",name={"runtime-enabled","evidence-retention.enabled"},havingValue="true")
public class EvidenceCommitCheck {
    public record Key(String session,long sequence,String winch,String point) {}
    public record Reading(BigDecimal raw,BigDecimal actual,BigDecimal height,BigDecimal speed,String motion,Instant sampledAt) {}
    public record Run(String source,String record,Map<Key,Reading> points) {}
    public record Acquisition(String source,String session,long sequence) {
        public String sampleKey(){return session+":"+sequence;}
    }
    public record Axis(Acquisition key,int slot) {}
    /** selectedRun 为空仅表示米段有明确舍弃决定。 */
    public record Candidate(String winch,String segment,long mapping,Instant at,String selectedRun,Map<Key,Reading> points) {}
    private record Session(String source,String session) {}
    private final JdbcTemplate jdbc;

    public EvidenceCommitCheck(JdbcTemplate jdbc) { this.jdbc=jdbc; }

    public record Period(Instant start,Instant end) {}

    /** 库内 DATETIME 为 UTC。先查覆盖候选日期的轮次，避免在零点拆开仍有关联的文件。 */
    @Transactional(readOnly=true,timeout=30)
    public Map<String,Period> periods(Instant from,Instant until) {
        Map<String,Period> periods=new HashMap<>();
        jdbc.query("""
                SELECT record_key,started_at,ended_at FROM run_record
                WHERE started_at < ? AND ended_at >= ? AND voided_at IS NULL
                """,(RowCallbackHandler)rs->{
            var period=new Period(SchemaJdbc.instant(rs.getObject(2)),SchemaJdbc.instant(rs.getObject(3)));
            if(periods.putIfAbsent(rs.getString(1),period)!=null)throw new IllegalStateException("轮次键不唯一");
        },SchemaJdbc.time(until),SchemaJdbc.time(from));
        return periods;
    }

    // 归档和行程清理均检查所有来源，避免进程重启后内存尚未加载活动轮时放行。
    static final String IDLE_CONDITION = """
            NOT EXISTS(SELECT 1 FROM run_record WHERE state IN ('RUNNING','PAUSED')
                       OR runtime_pending_owner IS NOT NULL)
            AND NOT EXISTS(SELECT 1 FROM site_system WHERE trend_history_importing<>0)
            """;

    public boolean idle() {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT " + IDLE_CONDITION, Boolean.class));
    }

    /** 对旧键和原会话同时查重，不限本轮或当天，防止遗漏跨轮关联和未结算的正式明细。 */
    @Transactional(readOnly=true,timeout=30)
    public void verifyUnused(Set<Acquisition> keys) {
        var grouped=new HashMap<Session,ArrayList<Long>>();
        for(var key:keys)
            grouped.computeIfAbsent(new Session(key.source(),key.session()),k->new ArrayList<>()).add(key.sequence());
        var query=new NamedParameterJdbcTemplate(jdbc);
        grouped.forEach((session,sequences)->{
            for(int i=0;i<sequences.size();i+=256) {
                var batch=sequences.subList(i,Math.min(i+256,sequences.size()));
                Boolean unused=query.queryForObject("""
                        SELECT NOT EXISTS (
                            SELECT 1 FROM component_sample p WHERE p.source_id=s.id
                              AND p.source_session=:session AND p.sample_seq IN (:seq))
                          AND NOT EXISTS (
                            SELECT 1 FROM device_force_total t WHERE t.system_id=s.system_id AND t.source_id=s.id
                              AND t.source_session=:session AND t.sample_seq IN (:seq))
                        FROM data_source s WHERE s.source_code=:source
                        """,Map.of("source",session.source(),"session",session.session(),"seq",batch),Boolean.class);
                if(!Boolean.TRUE.equals(unused))throw new IllegalStateException("旧模式帧已被数据库采样或设备合力引用");
            }
        });
    }

    /** 不按 run_id 过滤，空归属、其他轮或仅残留合力的引用也必须查出。 */
    @Transactional(readOnly=true,timeout=30)
    public void verifyCandidates(Map<Axis,Candidate> candidates) {
        var grouped=new HashMap<Session,Set<Long>>();
        var remaining=new HashMap<Axis,Map<String,BigDecimal>>();
        candidates.forEach((axis,c)->{
            var key=axis.key();
            grouped.computeIfAbsent(new Session(key.source(),key.session()),s->new HashSet<>()).add(key.sequence());
            if(c.selectedRun()==null)return;
            var values=new HashMap<String,BigDecimal>();
            c.points().forEach((k,v)->values.put(k.point(),v.actual()));
            if(values.size()!=3 || !values.containsKey("MOTOR"))throw new IllegalStateException("候选分量不完整");
            values.put("SENSOR_TOTAL",values.values().stream().reduce(BigDecimal.ZERO,BigDecimal::add).subtract(values.get("MOTOR")));
            values.put("SERVO_TOTAL",values.get("MOTOR"));
            remaining.put(axis,values);
        });
        var query=new NamedParameterJdbcTemplate(jdbc);
        grouped.forEach((session,seq)->{
            long source=jdbc.queryForObject("SELECT id FROM data_source WHERE source_code=?",Long.class,session.source());
            var sequences=new ArrayList<>(seq);
            for(int i=0;i<sequences.size();i+=256) {
                var batch=sequences.subList(i,Math.min(i+256,sequences.size()));
                query.query("""
                        SELECT b.sample_seq,w.slot_no,w.runtime_key,r.record_key,b.segment_id,b.sampled_at,b.quality,
                               b.channel,b.kg,b.mapping_version
                        FROM (
                          SELECT system_id,source_id,device_id,run_id,sample_seq,segment_id,sampled_at,quality,
                                 CASE WHEN metric_code='MOTOR_FORCE' THEN 'MOTOR' ELSE point_key END channel,
                                 actual_value kg,NULL mapping_version
                          FROM component_sample WHERE source_id=:source AND source_session=:session AND sample_seq IN (:seq)
                          UNION ALL
                          SELECT system_id,source_id,device_id,run_id,sample_seq,segment_id,sampled_at,quality,
                                 total_source,actual_kg,mapping_version
                          FROM device_force_total WHERE source_id=:source AND source_session=:session AND sample_seq IN (:seq)
                        ) b
                        LEFT JOIN power_device w ON w.id=b.device_id AND w.system_id=b.system_id
                        LEFT JOIN run_record r ON r.id=b.run_id AND r.source_id=b.source_id AND r.system_id=b.system_id
                        """,Map.of("source",source,"session",session.session(),"seq",batch),(RowCallbackHandler) row->{
                    var axis=new Axis(new Acquisition(session.source(),session.session(),row.getLong(1)),row.getInt(2));
                    var c=candidates.get(axis);
                    if(c==null || c.selectedRun()==null)throw new IllegalStateException("舍弃或未知候选轴存在正式分量或合力");
                    String channel=row.getString(8);
                    BigDecimal value=remaining.get(axis).remove(channel);
                    if(!c.winch().equals(row.getString(3)) || !c.selectedRun().equals(row.getString(4))
                            || !c.segment().equals(row.getString(5)) || !"GOOD".equals(row.getString(7))
                            || Duration.between(SchemaJdbc.time(c.at()),row.getObject(6,LocalDateTime.class))
                                    .abs().compareTo(Duration.ofMillis(1))>=0
                            || value==null || !same(value,row.getBigDecimal(9))
                            || (channel.endsWith("_TOTAL") && !Long.valueOf(c.mapping()).equals(row.getObject(10,Long.class))))
                        throw new IllegalStateException("候选轴轮次、行程段、测点或合力不符");
                });
            }
        });
        if(remaining.values().stream().anyMatch(m->!m.isEmpty()))throw new IllegalStateException("入选候选轴缺少分量或合力");
    }

    private long settledRun(Run expected) {
        var ids=jdbc.queryForList("""
                SELECT r.id FROM run_record r JOIN data_source s ON s.id=r.source_id AND s.system_id=r.system_id
                WHERE s.source_code=? AND r.record_key=? AND r.state='ENDED' AND r.result='NORMAL_COMPLETED'
                  AND r.end_reason='TRAVEL_COMPLETED' AND r.ended_at IS NOT NULL
                  AND r.voided_at IS NULL AND r.runtime_pending_owner IS NULL
                  AND JSON_TYPE(JSON_EXTRACT(r.participant_snapshot,'$.ascentArchivedAt'))='STRING'
                  AND r.run_evidence IS NOT NULL
                  AND JSON_EXTRACT(r.run_evidence,'$.pendingRuntimeOwner') IS NULL
                  AND EXISTS (SELECT 1 FROM system_work_settlement t WHERE t.run_id=r.id
                              AND t.source_id=r.source_id AND t.system_id=r.system_id
                              AND t.settlement_type='AUTOMATIC' AND t.motion_ms=r.motion_ms)
                """,Long.class,expected.source(),expected.record());
        if(ids.size()!=1) throw new IllegalStateException("轮次未正式归档或未结算");
        verifyRunForces(ids.get(0));
        return ids.get(0);
    }

    /** 已删除的上行选点无法逐点重读。只接受与人工删除前后核实的正式计数一致、且没有次日选点的整轮。 */
    @Transactional(readOnly=true,timeout=30)
    public void verifyAfterRemoval(Run expected,String code,Instant midnight,int components,int totals,int representatives) {
        if(!expected.points().isEmpty())throw new IllegalStateException("跨日归轮原件仍在");
        long id=settledRun(expected);
        var complete=jdbc.queryForObject("""
                SELECT r.run_code=?
                AND (SELECT COUNT(*)=? AND COUNT(DISTINCT p.device_id)=4 AND COUNT(DISTINCT p.component_id)=12
                     AND COUNT(CASE WHEN p.source_id=r.source_id AND p.system_id=r.system_id
                          AND p.sample_origin='MEASURED' AND p.quality='GOOD' AND p.sampled_at<? THEN 1 END)=?
                     FROM component_sample p WHERE p.run_id=r.id)
                AND (SELECT COUNT(*)=? AND COUNT(CASE WHEN t.source_id=r.source_id AND t.system_id=r.system_id
                          AND t.quality='GOOD' AND t.sampled_at<? THEN 1 END)=?
                     FROM device_force_total t WHERE t.run_id=r.id)
                AND (SELECT COUNT(*)=? AND COUNT(DISTINCT h.component_id)=12
                     AND COUNT(CASE WHEN p.selection_reason='HEIGHT_REPRESENTATIVE'
                          AND p.selected_height_m=h.representative_height_m AND p.display_value=h.display_kg THEN 1 END)=?
                     FROM run_force_representative h LEFT JOIN component_sample p ON p.id=h.source_sample_id
                          AND p.run_id=h.run_id AND p.device_id=h.device_id AND p.component_id=h.component_id
                     WHERE h.run_id=r.id)
                FROM run_record r WHERE r.id=?
                """,Boolean.class,code,components,SchemaJdbc.time(midnight),components,
                totals,SchemaJdbc.time(midnight),totals,representatives,representatives,id);
        if(!Boolean.TRUE.equals(complete))throw new IllegalStateException("跨日轮号、开轮日选点、合力或代表点与回执不一致");
    }

    @Transactional(readOnly=true,timeout=30)
    public void verify(Run expected) {
        if(expected.points().isEmpty())throw new IllegalStateException("轮次未正式归档或未结算");
        long runId=settledRun(expected);
        Set<Key> found=new HashSet<>();
        Set<String> representatives=new HashSet<>();
        Map<String,Set<String>> channels=new HashMap<>();
        jdbc.query("""
                SELECT p.source_session,p.sample_seq,w.runtime_key,p.metric_code,p.point_key,
                       p.raw_value,p.actual_value,p.context_height_m,p.speed_mpm,p.motion_event,p.quality,
                       p.sample_key,p.selected_height_m,p.selection_reason,h.source_sample_id,h.representative_height_m,
                       p.display_value,h.display_kg,p.sampled_at
                FROM component_sample p JOIN run_record r ON r.id=p.run_id
                JOIN power_device w ON w.id=p.device_id AND w.system_id=p.system_id
                JOIN device_component c ON c.id=p.component_id AND c.device_id=p.device_id
                     AND c.runtime_key=p.point_key
                     AND ((p.metric_code='MOTOR_FORCE' AND c.component_type='DRIVE_MOTOR')
                       OR (p.metric_code='ROPE_FORCE' AND c.component_type='TENSION_SENSOR'))
                LEFT JOIN run_force_representative h ON h.source_sample_id=p.id AND h.run_id=p.run_id
                    AND h.device_id=p.device_id AND h.component_id=p.component_id
                WHERE p.run_id=? AND p.source_id=r.source_id AND p.system_id=r.system_id
                  AND p.metric_code IN ('ROPE_FORCE','MOTOR_FORCE') AND p.sample_origin='MEASURED' AND p.unit='kg'
                """,(RowCallbackHandler) row -> {
            var k=new Key(row.getString(1),row.getLong(2),row.getString(3),
                    "MOTOR_FORCE".equals(row.getString(4))?"MOTOR":row.getString(5));
            var value=expected.points().get(k);
            if(value==null || !found.add(k) || !"GOOD".equals(row.getString(11))
                    || !(k.session()+":"+k.sequence()).equals(row.getString(12))
                    || !same(value.raw(),row.getBigDecimal(6)) || !same(value.actual(),row.getBigDecimal(7))
                    || !same(value.height(),row.getBigDecimal(8)) || !same(value.speed(),row.getBigDecimal(9))
                    || !value.motion().equals(row.getString(10))
                    || Duration.between(SchemaJdbc.time(value.sampledAt()),row.getObject(19,LocalDateTime.class))
                            .abs().compareTo(Duration.ofMillis(1))>=0)
                throw new IllegalStateException("采集键、四台原值或工程值不一致");
            channels.computeIfAbsent(k.winch(),id->new HashSet<>()).add(k.point());
            if("HEIGHT_REPRESENTATIVE".equals(row.getString(14)) || row.getObject(15)!=null) {
                if(!"HEIGHT_REPRESENTATIVE".equals(row.getString(14)) || row.getObject(15)==null
                        || row.getBigDecimal(13)==null || row.getBigDecimal(17)==null
                        || !same(row.getBigDecimal(13),row.getBigDecimal(16))
                        || !same(row.getBigDecimal(17),row.getBigDecimal(18)))
                    throw new IllegalStateException("高度代表点来源未核实");
                representatives.add(k.winch());
            }
        },runId);
        if(!found.equals(expected.points().keySet()) || representatives.size()!=4
                || !representatives.equals(channels.keySet())
                || channels.values().stream().anyMatch(points->points.size()!=3 || !points.contains("MOTOR")))
            throw new IllegalStateException("四台采样或代表点不完整");
    }

    /** 释放临时采样前检查已提交的整轮摘要。半米统计和历史核定值均不能代替采集结算。 */
    private void verifyRunForces(long runId) {
        var complete=jdbc.queryForObject("""
                SELECT COUNT(DISTINCT CASE WHEN m.scope='COMPONENT' AND m.metric_code='ROPE_FORCE'
                              AND c.component_type='TENSION_SENSOR' AND c.slot_no BETWEEN 1 AND 2
                              AND w.slot_no BETWEEN 1 AND 4 THEN 2*w.slot_no+c.slot_no END)=8
                       AND COUNT(CASE WHEN m.scope='SYSTEM' AND m.scope_id=r.system_id
                              AND m.metric_code='ROPE_TOTAL' THEN 1 END)=1
                FROM run_record r JOIN run_metric_summary m ON m.run_id=r.id
                LEFT JOIN device_component c ON m.scope='COMPONENT' AND c.id=m.scope_id
                LEFT JOIN power_device w ON w.id=c.device_id AND w.system_id=r.system_id
                WHERE r.id=? AND m.aggregation_key='RUN_PARTICIPANTS'
                  AND m.value_basis=IF(r.force_display_policy='ACTUAL','ACTUAL','DISPLAY')
                  AND m.valid_count>0 AND m.valid_count<=m.expected_count AND m.min_value<=m.max_value
                  AND m.min_at IS NOT NULL AND m.max_at IS NOT NULL
                """,Boolean.class,runId);
        if (!Boolean.TRUE.equals(complete))
            throw new IllegalStateException("整轮八路传感器或同期总拉力汇总未核实");
    }

    private static boolean same(BigDecimal a,BigDecimal b) {
        return a==null?b==null:b!=null && a.setScale(6,RoundingMode.HALF_UP).compareTo(b)==0;
    }
}
