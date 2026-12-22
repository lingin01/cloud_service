package com.company.project.repository.cleaning;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class RunSheetQueryTest {
    @Test void streamsOnlyThisRunAndSlotWithIndependentRepresentativeAndDetailHeights() {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        var named = new NamedParameterJdbcTemplate(ds);
        var db = named.getJdbcTemplate();
        db.execute("CREATE TABLE data_source(id INT,system_id INT,source_code VARCHAR,deleted INT)");
        db.execute("CREATE TABLE power_device(id INT,system_id INT,slot_no INT)");
        db.execute("CREATE TABLE device_component(id INT,device_id INT,slot_no INT)");
        db.execute("CREATE TABLE run_record(deleted TINYINT NOT NULL DEFAULT 0,id INT,system_id INT,record_key VARCHAR,voided_at TIMESTAMP,runtime_pending_owner VARCHAR,started_at TIMESTAMP)");
        db.execute("CREATE TABLE run_force_representative(source_sample_id INT,run_id INT,representative_height_m DECIMAL(8,2),display_kg INT,speed_mpm INT)");
        db.execute("""
                CREATE TABLE component_sample(id INT,system_id INT,device_id INT,component_id INT,run_id INT,
                    source_id INT,source_session VARCHAR,sample_seq BIGINT,sampled_at TIMESTAMP,metric_code VARCHAR,
                    unit VARCHAR,sample_origin VARCHAR,detail_rule_version VARCHAR,selection_reason VARCHAR,
                    selected_height_m DECIMAL(8,2),detail_height_m DECIMAL(8,2),context_height_m DECIMAL(8,2),
                    display_value INT,speed_mpm INT,direction VARCHAR,motion_event VARCHAR,quality VARCHAR DEFAULT 'GOOD')
                """);
        db.execute("INSERT INTO data_source VALUES(1,1,'plc',0)");
        db.execute("INSERT INTO power_device VALUES(1,1,1)");
        db.execute("INSERT INTO device_component VALUES(1,1,1),(2,1,1)");
        db.execute("INSERT INTO run_record(id,system_id,record_key,voided_at,runtime_pending_owner,started_at) VALUES(1,1,'r',NULL,NULL,'2026-12-04 12:44:48')");
        db.execute("""
                INSERT INTO component_sample VALUES
                (1,1,1,1,1,1,'s',2,'2026-12-04 12:44:48','ROPE_FORCE','kg','MEASURED','METER_FORCE_V3',NULL,NULL,1.20,1.19,310,2,'UP','UP','GOOD'),
                (2,1,1,2,1,1,'s',2,'2026-12-04 12:44:48','MOTOR_FORCE','kg','MEASURED','METER_FORCE_V3',NULL,NULL,1.20,1.19,700,2,'UP','UP','GOOD'),
                (3,1,1,1,1,1,'s',1,'2026-12-04 12:44:47','ROPE_FORCE','kg','MEASURED','METER_FORCE_V3',NULL,NULL,NULL,1.15,120,0,'STOP','BOTTOM_STOP','GOOD'),
                (4,1,1,1,1,1,'s',0,'2026-12-04 12:44:46','ROPE_FORCE','kg','MEASURED','METER_FORCE_V3',NULL,NULL,NULL,1.12,100,0,'STOP','BOTTOM_STOP','GOOD'),
                (5,1,1,1,1,1,'s',3,'2026-12-04 12:44:49','ROPE_FORCE','kg','MEASURED','METER_FORCE_V3',NULL,NULL,NULL,1.25,420,0,'STOP','MOTION_STOP','GOOD'),
                (6,1,1,1,1,1,'s',4,'2026-12-04 12:44:50','ROPE_FORCE','kg','MEASURED','METER_FORCE_V3',NULL,NULL,NULL,26.98,510,0,'STOP','TOP_STOP','GOOD'),
                (7,1,1,2,1,1,'s',4,'2026-12-04 12:44:50','MOTOR_FORCE','kg','MEASURED','METER_FORCE_V3',NULL,NULL,NULL,26.98,830,0,'STOP','TOP_STOP','GOOD'),
                (8,1,1,1,1,1,'s',5,'2026-12-04 12:44:51','ROPE_FORCE','kg','MEASURED','METER_FORCE_V3',NULL,NULL,NULL,26.97,600,0,'STOP','TOP_STOP','GOOD'),
                (9,1,1,1,1,1,'s',6,'2026-12-04 12:44:52','ROPE_FORCE','kg','MEASURED','METER_FORCE_V3',NULL,NULL,1.60,1.60,330,2,'DOWN','DOWN','GOOD'),
                (10,1,1,1,1,1,'s',7,'2026-12-04 12:44:53','ROPE_FORCE','kg','MEASURED','METER_FORCE_V3',NULL,NULL,NULL,1.00,660,0,'STOP','BOTTOM_STOP','GOOD')
                """);
        db.execute("INSERT INTO run_force_representative VALUES(1,1,1.50,330,2)");
        var data = new ForceManagementData(new SchemaJdbc(named,new ObjectMapper()));
        var rows = new ArrayList<ForceManagementData.SheetValue>();
        for (boolean simple:List.of(true,false)) {
            rows.clear();
            data.streamRunSheet("plc","r",1,simple,rows::add);
            assertEquals(simple?List.of(1L,2L,4L,4L):List.of(1L,2L,2L,4L,4L),
                    rows.stream().map(ForceManagementData.SheetValue::sequence).toList());
            assertEquals(1.15,rows.get(0).height().doubleValue());
            assertEquals(.12,rows.get(0).tonnes().doubleValue());
            assertEquals(20,rows.get(0).time().getHour());
            assertEquals(simple?1.5:1.2,rows.get(1).height().doubleValue());
            assertEquals(simple?.33:.31,rows.get(1).tonnes().doubleValue());
            assertEquals(3,rows.get(rows.size()-1).channel());
            assertEquals(.83,rows.get(rows.size()-1).tonnes().doubleValue());
            assertEquals(26.98,rows.get(rows.size()-1).height().doubleValue());
        }
        // 历史数据中只有回底或无效停稳时，两个版本都不能补出首尾。
        db.execute("UPDATE component_sample SET quality='INVALID' WHERE sample_seq IN (0,1,4,5)");
        for (boolean simple:List.of(true,false)) {
            rows.clear();
            data.streamRunSheet("plc","r",1,simple,rows::add);
            assertEquals(simple?1:2,rows.size());
            assertTrue(rows.stream().allMatch(v->v.sequence()==2));
        }
        db.execute("UPDATE run_record SET voided_at=CURRENT_TIMESTAMP");
        rows.clear();
        data.streamRunSheet("plc","r",1,false,rows::add);
        assertTrue(rows.isEmpty());
        db.execute("SHUTDOWN");
    }
}
