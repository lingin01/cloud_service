package com.company.project.repository.cleaning;

import com.company.project.infrastructure.logging.MaintenanceLog;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;
import static com.company.project.repository.cleaning.SchemaJdbc.args;

/** 仅补上行曲线内部缺档。每次从原始明细取值，不递归引用补点，不生成设备合计。 */
final class RunForceGaps {
    record Reading(long id,long device,long component,String metric,String direction,
                   BigDecimal height,BigDecimal selected,boolean measured) {}
    record Gap(long source,BigDecimal height) {}
    private record Channel(long device,long component,String metric) {}
    private static final BigDecimal STEP=new BigDecimal("0.5");

    // 输入按采集时刻、采样序号和主键排序。没有经过该高度的证据时不外推。
    static List<Gap> plan(List<Reading> rows) {
        var occupied=new HashMap<Channel,TreeSet<BigDecimal>>();
        BigDecimal lower=null,upper=null;
        for (var r:rows) {
            if (r.selected()==null) continue;
            occupied.computeIfAbsent(new Channel(r.device(),r.component(),r.metric()),k->new TreeSet<>()).add(r.selected());
            if (r.measured() && "UP".equals(r.direction())) {
                lower=lower==null?r.selected():lower.min(r.selected());
                upper=upper==null?r.selected():upper.max(r.selected());
            }
        }
        if (lower==null) return List.of();
        var last=new HashMap<Channel,Reading>();
        var result=new ArrayList<Gap>();
        for (var r:rows) {
            var key=new Channel(r.device(),r.component(),r.metric());
            if (!"UP".equals(r.direction())) { last.remove(key);continue; }
            if (!r.measured() || r.height()==null) continue;
            var prior=last.put(key,r);
            if (prior==null || r.height().compareTo(prior.height())<=0) continue;
            var taken=occupied.computeIfAbsent(key,k->new TreeSet<>());
            var first=prior.height().max(lower).divide(STEP,0,RoundingMode.CEILING).multiply(STEP);
            for (var h=first;h.compareTo(upper)<=0 && h.compareTo(r.height())<0;h=h.add(STEP)) {
                if (taken.add(h)) result.add(new Gap(prior.id(),h));
            }
        }
        return result;
    }

    static void fill(SchemaJdbc db,long run) {
        fill(db,run,null);
    }
    static void fill(SchemaJdbc db,long run,String key) {
        var rows=db.jdbc.query("""
                SELECT p.id,p.device_id,p.component_id,p.metric_code,p.direction,p.context_height_m,
                       COALESCE(rep.representative_height_m,p.selected_height_m) AS node,
                       p.sample_origin='MEASURED' AND p.quality='GOOD' AND p.display_value IS NOT NULL AS measured
                FROM component_sample p
                LEFT JOIN run_force_representative rep ON rep.source_sample_id=p.id AND rep.run_id=p.run_id
                JOIN run_record owner ON owner.id=p.run_id AND owner.state='ENDED' AND owner.deleted=0 AND owner.voided_at IS NULL AND COALESCE(owner.operation_mode,1)=1
                WHERE p.run_id=:run AND p.unit='kg' AND p.metric_code IN ('ROPE_FORCE','MOTOR_FORCE')
                ORDER BY p.sampled_at,p.sample_seq,p.id
                """,args("run",run),(r,n)->new Reading(r.getLong(1),r.getLong(2),r.getLong(3),r.getString(4),
                        r.getString(5),r.getBigDecimal(6),r.getBigDecimal(7),r.getBoolean(8)));
        int measured=0,referenced=0;
        for (var gap:plan(rows)) {
            var p=args("id",gap.source(),"run",run,"height",gap.height());
            // 恰好命中该高度的真实样本直接引用，保留其原始时间和速度。
            int exact=db.jdbc.update("""
                    INSERT INTO run_force_representative(run_id,device_id,component_id,representative_height_m,
                        source_sample_id,actual_height_m,display_kg,speed_mpm,sampled_at)
                    SELECT a.run_id,a.device_id,a.component_id,:height,a.id,
                           IF(JSON_EXTRACT(a.origin_snapshot,'$.heightReferenceSlot')>0,NULL,
                              COALESCE(JSON_VALUE(a.origin_snapshot,'$.originalHeight' RETURNING DECIMAL(18,6)),a.context_height_m)),
                           a.display_value,a.speed_mpm,a.sampled_at
                    FROM component_sample a WHERE a.id=:id AND a.run_id=:run AND a.context_height_m=:height
                      AND a.selected_height_m IS NULL
                    """,p);
            if (exact==1) {measured++;continue;}
            int wrote=db.jdbc.update("""
                    INSERT INTO component_sample(system_id,device_id,component_id,source_id,source_session,sample_seq,
                      point_key,config_version_id,run_id,metric_code,sampled_at,received_at,time_basis,read_group_key,
                      force_no,actual_value,display_value,unit,context_height_m,quality,direction,segment_id,selected_height_m,
                      selection_reason,operation_mode,force_rule_version,object_name_snapshot,sample_origin,origin_snapshot,business_observed_at)
                    SELECT a.system_id,a.device_id,a.component_id,a.source_id,
                      CONCAT('GAP-',a.run_id,'-',CAST(:height*10 AS SIGNED)),a.id,a.point_key,a.config_version_id,a.run_id,
                      a.metric_code,a.sampled_at,a.received_at,a.time_basis,a.read_group_key,
                      CONCAT(r.run_code,LPAD(CAST(:height*10 AS SIGNED),3,'0')),a.actual_value,a.display_value,a.unit,
                      :height,'GOOD',a.direction,a.segment_id,:height,'HEIGHT_REPRESENTATIVE',a.operation_mode,
                      a.force_rule_version,a.object_name_snapshot,'REFERENCE',
                      JSON_OBJECT('reason','PREVIOUS_IN_RUN','sampleId',CAST(a.id AS CHAR),'runId',CAST(a.run_id AS CHAR),
                                  'sampledAt',a.sampled_at,'sourceHeight',a.context_height_m,'direction',a.direction),a.sampled_at
                    FROM component_sample a JOIN run_record r ON r.id=a.run_id
                    WHERE a.id=:id AND a.run_id=:run AND a.sample_origin='MEASURED' AND a.direction='UP'
                      AND r.state='ENDED' AND r.deleted=0 AND r.voided_at IS NULL AND COALESCE(r.operation_mode,1)=1
                    """,p);
            if (wrote!=1) throw new IllegalStateException("本轮补点来源已改变");
            referenced++;
        }
        int real=measured,previous=referenced;
        SchemaJdbc.afterSuccessfulCommit(()->MaintenanceLog.BUSINESS.info(
                "运行主键 {}{}，上行缺档核对已提交，本次直接引用同高度实测 {} 点，引用本轮同通道此前上行实测 {} 点。按通道计，未补到的档位不计入。",
                run,MaintenanceLog.reference(key),real,previous));
    }
}
