package com.company.project.repository.cleaning;

import com.company.project.domain.bo.CleaningSystemTopologyBo;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import static com.company.project.repository.cleaning.SchemaJdbc.*;

/** 系统与实际动力设备/部件关系只读取新版档案。 */
@Repository
public class JdbcCleaningDeviceDao implements CleaningDeviceDao {
    private final SchemaJdbc db;
    public JdbcCleaningDeviceDao(JdbcTemplate jdbc){db=new SchemaJdbc(new NamedParameterJdbcTemplate(jdbc),new ObjectMapper().findAndRegisterModules());}
    @Override public Optional<CleaningSystemTopologyBo> findByDeviceId(String source){return find("d.source_code=:key",source);}
    @Override public Optional<CleaningSystemTopologyBo> findBySystemId(String key){return find("s.runtime_key=:key",key);}
    private Optional<CleaningSystemTopologyBo> find(String where,String key){
        var rows=db.jdbc.queryForList("SELECT s.id,s.runtime_key,s.archive_snapshot,d.source_code FROM site_system s JOIN data_source d ON d.system_id=s.id WHERE s.deleted=0 AND d.deleted=0 AND "+where,args("key",key));
        if(rows.isEmpty())return Optional.empty();var s=rows.get(0);var archive=db.map((String)s.get("archive_snapshot"));var devices=new ArrayList<CleaningSystemTopologyBo.Winch>();
        for(var d:db.jdbc.queryForList("SELECT id,runtime_key FROM power_device WHERE system_id=:s AND deleted=0 AND enabled=1 ORDER BY slot_no,id",args("s",s.get("id")))){
            var ropes=db.jdbc.query("SELECT rope_key,runtime_key FROM device_component WHERE device_id=:d AND component_type='TENSION_SENSOR' AND deleted=0 AND enabled=1 ORDER BY slot_no,id",args("d",d.get("id")),(r,n)->new CleaningSystemTopologyBo.Rope(r.getString(1),r.getString(2)));
            devices.add(new CleaningSystemTopologyBo.Winch((String)d.get("runtime_key"),ropes));
        }
        Object weight=archive.get("ringOwnWeightKg");return Optional.of(new CleaningSystemTopologyBo((String)archive.get("tankId"),(String)s.get("runtime_key"),(String)s.get("source_code"),(String)archive.get("ringId"),weight==null?null:new BigDecimal(weight.toString()),devices));
    }
    @Override @Transactional public void insertNew(CleaningSystemTopologyBo t){
        t.requireCurrentSiteShape();var now=time(Instant.now());
        db.jdbc.update("INSERT INTO site_system(runtime_key,system_code,system_name,tank_name,archive_snapshot,enabled,created_at,updated_at) VALUES(:k,:k,:k,:tank,:archive,0,:now,:now)",args("k",t.cleaningSystemId(),"tank",t.tankId(),"archive",db.json(row("tankId",t.tankId(),"ringId",t.ringId(),"ringOwnWeightKg",t.ringOwnWeightKilograms())),"now",now));
        long site=db.siteByKey(t.cleaningSystemId());
        db.put("data_source",row("system_id",site,"source_code",t.deviceId(),"source_name",t.deviceId(),"source_kind","PLC","protocol","MODBUS_TCP","enabled",0,"created_at",now,"updated_at",now));
        int slot=0;for(var w:t.winches()){
            db.put("power_device",row("system_id",site,"runtime_key",w.winchId(),"device_code",w.winchId(),"device_name",w.winchId(),"slot_no",++slot,"enabled",1,"created_at",now,"updated_at",now));
            long device=db.device(site,w.winchId());int ropeSlot=0;
            for(var r:w.ropes())db.put("device_component",row("device_id",device,"component_type","TENSION_SENSOR","slot_no",++ropeSlot,"component_code",r.tensionSensorId(),"component_name",r.tensionSensorId(),"runtime_key",r.tensionSensorId(),"rope_key",r.ropeId(),"rope_code",r.ropeId(),"rope_name",r.ropeId(),"enabled",1,"created_at",now,"updated_at",now));
        }
        // 这里只登记档案；协议点位和实际电机/编码器在配置发布时登记，不自动虚构硬件。
    }
}
