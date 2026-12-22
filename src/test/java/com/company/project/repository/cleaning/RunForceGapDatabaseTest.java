package com.company.project.repository.cleaning;

import com.company.project.service.cleaning.MeterTestDatabase;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="METER_IT_MYSQLD",matches=".+")
class RunForceGapDatabaseTest {
    @Test void sameRunGapIsTraceableAndReplayIsIdempotent(@TempDir Path root) throws Exception {
        try(var mysql=new MeterTestDatabase(root)) {
            var named=new NamedParameterJdbcTemplate(mysql.dataSource());
            var jdbc=named.getJdbcTemplate();
            var db=new SchemaJdbc(named,new ObjectMapper());
            jdbc.update("""
                INSERT INTO run_record(id,run_code,run_date,daily_run_seq,system_id,source_id,started_at,ended_at,time_basis,
                    observed_through,state,result,duration_ms,config_version_id,participant_snapshot,runtime_snapshot,
                    rule_version,updated_at,record_key)
                VALUES(99,'20261204003','2026-12-04',3,1,1,NOW(),NOW(),'ADAPTER_OBSERVED',NOW(),'ENDED',
                    'NORMAL_COMPLETED',30000,1,JSON_OBJECT(),JSON_OBJECT(),'fixture',NOW(),'test-run')
                """);
            for(int i=1;i<=3;i++) {
                var height=new String[]{"1.5","1.93","2.5"}[i-1];
                jdbc.update("""
                    INSERT INTO component_sample(id,system_id,device_id,component_id,source_id,source_session,sample_seq,point_key,
                        config_version_id,run_id,metric_code,sampled_at,received_at,time_basis,read_group_key,actual_value,display_value,
                        unit,context_height_m,quality,direction,selected_height_m,selection_reason,operation_mode,sample_origin)
                    VALUES(?,1,1,1,1,'s',?,'S1',1,99,'ROPE_FORCE',NOW(),NOW(),'ADAPTER_OBSERVED','SENSOR_FORCE',?,?,
                           'kg',?,'GOOD','UP',?,'HEIGHT_REPRESENTATIVE',1,'MEASURED')
                    """,i,i,100+i,100+i,height,i==2?null:height);
            }
            RunForceGaps.fill(db,99);
            RunForceGaps.fill(db,99);
            assertEquals(4,jdbc.queryForObject("SELECT COUNT(*) FROM component_sample WHERE run_id=99",Integer.class));
            var ref=jdbc.queryForMap("""
                    SELECT origin_snapshot->>'$.sampleId' src,display_value,selected_height_m,speed_mpm
                    FROM component_sample WHERE run_id=99 AND sample_origin='REFERENCE'
                    """);
            assertEquals("2",ref.get("src"));
            assertEquals(102,((Number)ref.get("display_value")).intValue());
            assertEquals(2.0,((Number)ref.get("selected_height_m")).doubleValue());
            assertNull(ref.get("speed_mpm"));
        }
    }
}
