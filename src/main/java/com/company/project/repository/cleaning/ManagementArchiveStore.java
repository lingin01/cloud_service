package com.company.project.repository.cleaning;

import com.company.project.domain.exception.PageApiException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

import static com.company.project.repository.cleaning.SchemaJdbc.*;

@Repository
public class ManagementArchiveStore {
    private static final String CODE = "[A-Za-z0-9._-]{1,64}";
    private static final Set<String> TYPES = Set.of("TENSION_SENSOR", "HEIGHT_ENCODER", "DRIVE_MOTOR");
    private final SchemaJdbc db;
    private final PlcPublishedConfigurationStore configurations;

    public record SystemRow(String id, String code, String name, String tankName, boolean enabled,
                            boolean ordinaryLogEnabled, int deviceCount, Set<String> allowedUsernames) {}
    public record DeviceRow(String id, String runtimeKey, String code, String name, int slot, String position, boolean enabled) {}
    public record ComponentRow(String id, String runtimeKey, String ropeKey, String type, int slot, String code,
                               String name, String ropeCode, String ropeName, boolean enabled) {}
    public record SourceRow(String id, String code, String name, String protocol, boolean enabled) {}
    public record SystemInput(@NotBlank @Pattern(regexp=CODE) String code, @NotBlank @Size(max=100) String name,
            @Size(max=100) String tankName, boolean enabled, boolean ordinaryLogEnabled,
            @NotNull @Size(max=256) Set<@NotBlank @Size(max=64) String> allowedUsernames) {}
    public record DeviceInput(@NotBlank @Pattern(regexp=CODE) String code, @NotBlank @Size(max=100) String name,
            @Min(1) @Max(32767) int slot, @Size(max=150) String position, boolean enabled,
            @Size(max=100) List<@Valid ComponentInput> initialComponents) {}
    public record ComponentInput(@NotBlank @Pattern(regexp="TENSION_SENSOR|HEIGHT_ENCODER|DRIVE_MOTOR") String type,
            @Min(1) @Max(32767) int slot, @NotBlank @Pattern(regexp=CODE) String code,
            @NotBlank @Size(max=100) String name, @Pattern(regexp=CODE) String ropeCode,
            @Size(max=100) String ropeName, boolean enabled) {}
    public record SourceInput(@NotBlank @Pattern(regexp=CODE) String code, @NotBlank @Size(max=100) String name, boolean enabled) {}

    public ManagementArchiveStore(NamedParameterJdbcTemplate jdbc, ObjectMapper mapper,
                                  PlcPublishedConfigurationStore configurations) {
        db = new SchemaJdbc(jdbc, mapper);
        this.configurations = configurations;
    }

    public List<SystemRow> systems() {
        return db.jdbc.query("""
                SELECT s.id,s.system_code,s.system_name,s.tank_name,s.enabled,s.ordinary_log_enabled,s.archive_snapshot,
                    (SELECT COUNT(*) FROM power_device w WHERE w.system_id=s.id AND w.enabled=1 AND w.deleted=0)
                FROM site_system s WHERE s.deleted=0 ORDER BY s.system_code,s.id
                """, Map.of(), (r,i) -> {
            var allowed = new LinkedHashSet<String>();
            if (db.map(r.getString(7)).get("allowedUsernames") instanceof Collection<?> names)
                names.forEach(name -> allowed.add(name.toString()));
            return new SystemRow(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getBoolean(5),
                    r.getBoolean(6),r.getInt(8),Set.copyOf(allowed));
        });
    }

    public List<DeviceRow> devices(long system) {
        return db.jdbc.query("""
                SELECT id,runtime_key,device_code,device_name,slot_no,installation_position,enabled
                FROM power_device WHERE system_id=:s AND deleted=0 ORDER BY slot_no,id
                """, args("s",system), (r,i) -> new DeviceRow(r.getString(1),r.getString(2),r.getString(3),
                r.getString(4),r.getInt(5),r.getString(6),r.getBoolean(7)));
    }

    public List<ComponentRow> components(long system, long device) {
        device(system,device);
        return db.jdbc.query("""
                SELECT id,runtime_key,rope_key,component_type,slot_no,component_code,component_name,rope_code,rope_name,enabled
                FROM device_component WHERE device_id=:d AND deleted=0 ORDER BY component_type,slot_no,id
                """, args("d",device), (r,i) -> new ComponentRow(r.getString(1),r.getString(2),r.getString(3),r.getString(4),
                r.getInt(5),r.getString(6),r.getString(7),r.getString(8),r.getString(9),r.getBoolean(10)));
    }

    public List<SourceRow> sources(long system) {
        return db.jdbc.query("""
                SELECT id,source_code,source_name,protocol,enabled FROM data_source
                WHERE system_id=:s AND deleted=0 ORDER BY id
                """, args("s",system), (r,i) -> new SourceRow(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getBoolean(5)));
    }

    @Transactional
    public String createSystem(SystemInput value) {
        if (value.enabled()) throw new IllegalArgumentException("请先登记来源并发布点表，再启用系统");
        String key = identity("SYS");
        return Long.toString(insert("""
                INSERT INTO site_system(runtime_key,system_code,system_name,tank_name,archive_snapshot,enabled,ordinary_log_enabled,created_at,updated_at)
                VALUES(:key,:code,:name,:tank,:archive,0,:ordinary,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, args("key",key,"code",value.code(),"name",value.name().strip(),"tank",value.tankName(),
                "archive",db.json(row("allowedUsernames",value.allowedUsernames(),"tankId",key,"ringId",key)),
                "ordinary",value.ordinaryLogEnabled())));
    }

    @Transactional
    public void updateSystem(long id, SystemInput value) {
        lock(id);
        var old = db.jdbc.queryForMap("SELECT enabled,archive_snapshot FROM site_system WHERE id=:s", args("s",id));
        boolean enabled = db.id("SELECT enabled FROM site_system WHERE id=:s",args("s",id)) == 1;
        if (value.enabled() != enabled) {
            PlcPublishedConfigurationStore.requireIdle(db,id);
            if (value.enabled() && sources(id).stream().noneMatch(source -> source.enabled()
                    && configurations.hasMapping(id,Long.parseLong(source.id()))))
                throw new IllegalArgumentException("请先启用已发布点表的现场来源");
        }
        var archive = db.map((String)old.get("archive_snapshot"));
        archive.put("allowedUsernames",value.allowedUsernames());
        db.jdbc.update("""
                UPDATE site_system SET system_code=:code,system_name=:name,tank_name=:tank,
                    ordinary_log_enabled=:ordinary,enabled=:enabled,archive_snapshot=:archive,updated_at=UTC_TIMESTAMP(3)
                WHERE id=:s
                """,args("s",id,"code",value.code(),"name",value.name().strip(),"tank",value.tankName(),
                "ordinary",value.ordinaryLogEnabled(),"enabled",value.enabled(),"archive",db.json(archive)));
    }

    @Transactional
    public void deleteSystem(long id) {
        lock(id);
        if (db.id("SELECT enabled FROM site_system WHERE id=:s",args("s",id)) == 1)
            throw new IllegalArgumentException("请先停用系统");
        PlcPublishedConfigurationStore.requireIdle(db,id);
        db.jdbc.update("""
                UPDATE device_component c JOIN power_device d ON d.id=c.device_id
                SET c.deleted=1,c.enabled=0,c.updated_at=UTC_TIMESTAMP(3) WHERE d.system_id=:s
                """,args("s",id));
        db.jdbc.update("UPDATE power_device SET deleted=1,enabled=0,updated_at=UTC_TIMESTAMP(3) WHERE system_id=:s",args("s",id));
        db.jdbc.update("UPDATE data_source SET deleted=1,enabled=0,updated_at=UTC_TIMESTAMP(3) WHERE system_id=:s",args("s",id));
        db.jdbc.update("UPDATE site_system SET deleted=1,updated_at=UTC_TIMESTAMP(3) WHERE id=:s",args("s",id));
        new ForceCollectionDayStore(db).rebuild(id);
    }

    @Transactional
    public String createDevice(long system, DeviceInput value) {
        lock(system);
        PlcPublishedConfigurationStore.requireIdle(db,system);
        checkDeviceSlot(system,0,value);
        long id = insert("""
                INSERT INTO power_device(system_id,runtime_key,device_code,device_name,slot_no,installation_position,enabled,created_at,updated_at)
                VALUES (:s,:key,:code,:name,:slot,:position,:enabled,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """,deviceParameters(system,0,value).addValue("key",identity("W")));
        if (value.initialComponents() != null) value.initialComponents().forEach(part -> insertComponent(id,part));
        return Long.toString(id);
    }

    @Transactional
    public void updateDevice(long system, long id, DeviceInput value) {
        lock(system);
        var old = device(system,id);
        if (old.slot()!=value.slot() || old.enabled()!=value.enabled()) {
            PlcPublishedConfigurationStore.requireIdle(db,system);
            if (configurations.mappedDevice(system,old.runtimeKey()))
                throw new IllegalArgumentException("请先发布移除此设备旧绑定的点表");
        }
        checkDeviceSlot(system,id,value);
        db.jdbc.update("""
                UPDATE power_device SET device_code=:code,device_name=:name,slot_no=:slot,
                    installation_position=:position,enabled=:enabled,updated_at=UTC_TIMESTAMP(3)
                WHERE id=:d AND system_id=:s
                """,deviceParameters(system,id,value));
    }

    @Transactional
    public void deleteDevice(long system, long id) {
        lock(system);
        var old = device(system,id);
        PlcPublishedConfigurationStore.requireIdle(db,system);
        if (configurations.mappedDevice(system,old.runtimeKey()))
            throw new IllegalArgumentException("请先发布移除此设备绑定的点表");
        db.jdbc.update("UPDATE device_component SET deleted=1,enabled=0,updated_at=UTC_TIMESTAMP(3) WHERE device_id=:d",args("d",id));
        db.jdbc.update("UPDATE power_device SET deleted=1,enabled=0,updated_at=UTC_TIMESTAMP(3) WHERE id=:d",args("d",id));
    }

    @Transactional
    public String createComponent(long system, long device, ComponentInput value) {
        lock(system);
        device(system,device);
        PlcPublishedConfigurationStore.requireIdle(db,system);
        return Long.toString(insertComponent(device,value));
    }

    @Transactional
    public void updateComponent(long system,long device,long id,ComponentInput value) {
        lock(system);
        var parent = device(system,device);
        var old = component(system,device,id);
        if (!old.type().equals(value.type())) throw new IllegalArgumentException("更换部件类型请登记新部件");
        if (old.slot()!=value.slot() || old.enabled()!=value.enabled()) guardComponent(system,parent,old);
        db.jdbc.update("""
                UPDATE device_component SET slot_no=:slot,component_code=:code,component_name=:name,
                    rope_code=:rope,rope_name=:ropeName,enabled=:enabled,updated_at=UTC_TIMESTAMP(3) WHERE id=:c
                """,componentParameters(device,value).addValue("c",id));
    }

    @Transactional
    public void deleteComponent(long system,long device,long id) {
        lock(system);
        guardComponent(system,device(system,device),component(system,device,id));
        db.jdbc.update("UPDATE device_component SET deleted=1,enabled=0,updated_at=UTC_TIMESTAMP(3) WHERE id=:c",args("c",id));
    }

    @Transactional
    public String createSource(long system,SourceInput value) {
        lock(system);
        if (value.enabled()) throw new IllegalArgumentException("发布点表后再启用来源");
        if (db.id("SELECT COUNT(*) FROM data_source WHERE source_code=:code",args("code",value.code())) > 0)
            throw new PageApiException(409,"DUPLICATE_SOURCE","来源编号已登记");
        return Long.toString(insert("""
                INSERT INTO data_source(system_id,source_code,source_name,source_kind,protocol,enabled,created_at,updated_at)
                VALUES(:s,:code,:name,'PLC','MODBUS_TCP',0,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """,args("s",system,"code",value.code(),"name",value.name().strip())));
    }

    @Transactional
    public void updateSource(long system,long id,SourceInput value) {
        lock(system);
        var old = configurations.source(system,id);
        if (!old.code().equals(value.code())) throw new IllegalArgumentException("来源编号为稳定标识");
        if (old.enabled()!=value.enabled()) {
            PlcPublishedConfigurationStore.requireIdle(db,system);
            if (value.enabled() && !configurations.hasMapping(system,id))
                throw new IllegalArgumentException("发布完整点表后再启用来源");
        }
        db.jdbc.update("UPDATE data_source SET source_name=:name,enabled=:enabled,updated_at=UTC_TIMESTAMP(3) WHERE id=:d",
                args("d",id,"name",value.name().strip(),"enabled",value.enabled()));
    }

    @Transactional
    public void deleteSource(long system,long id) {
        lock(system);
        var source = configurations.source(system,id);
        if (source.enabled()) throw new IllegalArgumentException("请先停用来源");
        PlcPublishedConfigurationStore.requireIdle(db,system);
        db.jdbc.update("UPDATE data_source SET deleted=1,updated_at=UTC_TIMESTAMP(3) WHERE id=:d",args("d",id));
        new ForceCollectionDayStore(db).rebuild(system);
    }

    private void lock(long system) {
        if (db.jdbc.query("SELECT id FROM site_system WHERE id=:s AND deleted=0 FOR UPDATE",
                args("s",system),(row,index)->row.getLong(1)).isEmpty())
            throw new PageApiException(404,"SYSTEM_NOT_FOUND","找不到系统档案");
    }

    private DeviceRow device(long system,long id) {
        return devices(system).stream().filter(row -> Long.toString(id).equals(row.id())).findFirst()
                .orElseThrow(() -> new PageApiException(404,"DEVICE_NOT_FOUND","找不到动力设备"));
    }

    private ComponentRow component(long system,long device,long id) {
        return components(system,device).stream().filter(row -> Long.toString(id).equals(row.id())).findFirst()
                .orElseThrow(() -> new PageApiException(404,"COMPONENT_NOT_FOUND","找不到设备部件"));
    }

    private void checkDeviceSlot(long system,long id,DeviceInput value) {
        if (value.enabled() && db.id("""
                SELECT COUNT(*) FROM power_device WHERE system_id=:s AND slot_no=:slot AND id<>:d AND enabled=1 AND deleted=0
                """,args("s",system,"d",id,"slot",value.slot())) > 0)
            throw new PageApiException(409,"DUPLICATE_DEVICE_SLOT","动力设备槽位已被占用");
    }

    private void guardComponent(long system,DeviceRow parent,ComponentRow part) {
        PlcPublishedConfigurationStore.requireIdle(db,system);
        if (configurations.mappedComponent(system,parent.runtimeKey(),part.runtimeKey(),part.type()))
            throw new IllegalArgumentException("请先发布移除此部件绑定的点表");
    }

    private long insertComponent(long device,ComponentInput value) {
        var params = componentParameters(device,value).addValue("key",identity("C"))
                .addValue("ropeKey","TENSION_SENSOR".equals(value.type()) ? identity("R") : null);
        return insert("""
                INSERT INTO device_component(device_id,component_type,slot_no,component_code,component_name,
                    rope_code,rope_name,runtime_key,rope_key,enabled,created_at,updated_at)
                VALUES(:d,:type,:slot,:code,:name,:rope,:ropeName,:key,:ropeKey,:enabled,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """,params);
    }

    private static org.springframework.jdbc.core.namedparam.MapSqlParameterSource componentParameters(long device,ComponentInput value) {
        if (!TYPES.contains(value.type()) || !"TENSION_SENSOR".equals(value.type()) && (value.ropeCode()!=null || value.ropeName()!=null))
            throw new IllegalArgumentException("只有传感器可填写钢绳资料");
        return args("d",device,"type",value.type(),"slot",value.slot(),"code",value.code(),
                "name",value.name().strip(),"rope",value.ropeCode(),"ropeName",value.ropeName(),"enabled",value.enabled());
    }

    private static org.springframework.jdbc.core.namedparam.MapSqlParameterSource deviceParameters(long system,long id,DeviceInput value) {
        return args("s",system,"d",id,"code",value.code(),"name",value.name().strip(),"slot",value.slot(),
                "position",value.position(),"enabled",value.enabled());
    }

    private long insert(String sql,org.springframework.jdbc.core.namedparam.MapSqlParameterSource params) {
        var key = new GeneratedKeyHolder();
        db.jdbc.update(sql,params,key,new String[]{"id"});
        return Objects.requireNonNull(key.getKey()).longValue();
    }

    private static String identity(String prefix) {
        return prefix + "-" + UUID.randomUUID();
    }
}
