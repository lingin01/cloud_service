package com.company.project.repository.cleaning;

import com.company.project.config.PlcAccessProperties;
import com.company.project.config.PlcAccessProperties.Device;
import com.company.project.config.PlcAccessProperties.Point;
import com.company.project.domain.bo.page.PageSystemBo;
import com.company.project.domain.bo.plc.PlcCollectionPolicy;
import com.company.project.domain.bo.plc.PlcReadGroup;
import com.company.project.domain.bo.plc.PlcSettingsCodec;
import com.company.project.domain.bo.plc.PlcParameterMapping;
import com.company.project.domain.exception.PageApiException;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

import static com.company.project.repository.cleaning.SchemaJdbc.*;

@Repository
public class PlcPublishedConfigurationStore {
    private static final String SOURCES = "plcSources";
    private static final String POLICIES = "collectionPolicies";
    private static final String DRAFT = "plcSourceDraft";
    private static final String PUBLICATION = "plcSourcePublication";
    private static final String MODBUS = "MODBUS_TCP";
    private static final Comparator<JsonNode> CONFIGURATION_VALUES = (left, right) -> left.isNumber() && right.isNumber()
            ? left.decimalValue().compareTo(right.decimalValue()) : left.equals(right) ? 0 : 1;
    private final SchemaJdbc db;
    private final AlarmRuleStore alarmRules;

    public record Source(long systemId, long id, String code, String name, String protocol, boolean enabled) {}
    public record Definition(Device device, PlcCollectionPolicy policy, Long policyVersion) {
        public Definition(Device device, PlcCollectionPolicy policy) {
            this(device, policy, null);
        }
    }
    public record View(long version, @JsonInclude(JsonInclude.Include.ALWAYS) Definition definition) {}
    public enum PublicationOutcome { UNCHANGED, PUBLISHED }
    public record PublicationView(long version, Definition definition, PublicationOutcome outcome) {}
    public record Draft(long version, long baseVersion, Definition definition) {}
    public record ParameterDefault(String savedVersion, Integer topDwellSeconds, boolean initialized) {}
    public record PointCatalog(Long mappingVersion, List<PublishedPoint> points) {}
    public record PublishedPoint(String pointId, String symbol, String name, Integer address, int functionCode,
                                 PlcAccessProperties.DataType dataType, PlcReadGroup readGroupKey,
                                 String field, int index, String winchId, String sensorId, String ropeId) {}
    private record Revision(long version, Map<String, Object> json) {}

    public PlcPublishedConfigurationStore(NamedParameterJdbcTemplate jdbc, ObjectMapper mapper, AlarmRuleStore alarmRules) {
        this.db = new SchemaJdbc(jdbc, mapper);
        this.alarmRules = alarmRules;
    }

    public Source source(long systemId, long sourceId) {
        return db.jdbc.query("""
                SELECT d.system_id,d.id,d.source_code,d.source_name,d.protocol,d.enabled
                FROM data_source d JOIN site_system s ON s.id=d.system_id
                WHERE d.system_id=:s AND d.id=:d AND d.deleted=0 AND s.deleted=0
                """, args("s", systemId, "d", sourceId), (row, index) -> new Source(row.getLong(1),
                row.getLong(2), row.getString(3), row.getString(4), row.getString(5), row.getBoolean(6)))
                .stream().findFirst().orElseThrow(() -> new PageApiException(404, "SOURCE_NOT_FOUND", "找不到现场来源"));
    }

    public View current(Source source) {
        var revision = latest(source.systemId());
        return new View(revision.version(), definition(source, revision.json()).orElse(null));
    }

    /** 编辑页面按正式点表判断能力，现场命令仍由已采用点表和调度状态决定。 */
    @Transactional(readOnly = true)
    public boolean topDwellMapped(String systemCode, String sourceCode) {
        return db.jdbc.query("""
                SELECT d.id,c.config_json FROM site_system s JOIN data_source d ON d.system_id=s.id
                JOIN system_config_version c ON c.system_id=s.id AND c.status='PUBLISHED'
                WHERE s.system_code=:system AND s.enabled=1 AND s.deleted=0 AND d.source_code=:source
                  AND d.protocol='MODBUS_TCP' AND d.enabled=1 AND d.deleted=0
                ORDER BY c.version_no DESC LIMIT 1
                """, args("system", systemCode, "source", sourceCode), (row, index) ->
                definition(row.getLong(1), sourceCode, db.map(row.getString(2))).map(value -> {
                    var group = value.policy().group(PlcReadGroup.RUN_PARAMETERS);
                    return group.enabled() && PlcSettingsCodec.topDwellMapped(value.device())
                            && value.device().getPoints().stream().filter(Point::isEnabled)
                            .filter(point -> PlcParameterMapping.isReadField(point.getField())
                                    || "settingsTopDwellRaw".equals(point.getField()))
                            .allMatch(point -> group.pointIds().contains(point.getId()));
                }).orElse(false)).stream().findFirst().orElse(false);
    }

    /** 用现场柜模板替换运行参数分量，其他来源配置沿用对应的正式基准。 */
    @Transactional
    public PublicationView publishRunParameterMapping(long system, long sourceId, long expectedVersion,
            String username, Device template) {
        db.lockSite(system);
        var source = requireRunParameterSource(system, sourceId);
        var current = latest(system);
        var base = current.version() == expectedVersion ? current : db.jdbc.query("""
                SELECT version_no,config_json FROM system_config_version
                WHERE system_id=:s AND version_no=:v AND status='PUBLISHED'
                """, args("s", system, "v", expectedVersion), (row, index) ->
                new Revision(row.getLong(1), db.map(row.getString(2)))).stream().findFirst()
                .orElseThrow(() -> new PageApiException(409,"VERSION_CONFLICT","系统配置已变化，请读取最新版本"));
        var definition = definition(source, base.json()).orElseThrow(() ->
                new PageApiException(409, "PLC_MAPPING_NOT_PUBLISHED", "该现场来源尚未发布点表"));
        return publish(system, sourceId, expectedVersion, username, "更新运行参数、下次启动时分与 M20 提交点",
                mergeRunParameterMapping(definition, template));
    }

    Definition mergeRunParameterMapping(Definition base, Device template) {
        final Device cabinet;
        try {
            if (template == null) throw new IllegalArgumentException("缺少现场柜模板");
            cabinet = db.mapper.convertValue(template, Device.class);
            normalizePointFields(cabinet);
            PlcParameterMapping.validate(cabinet);
            if (!PlcParameterMapping.writable(cabinet))
                throw new IllegalArgumentException("现场柜模板须启用八个参数读写分量、下次启动时分及 M20 提交点");
        } catch (IllegalArgumentException invalidTemplate) {
            throw new PageApiException(409, "PARAMETER_TEMPLATE_UNAVAILABLE",
                    "运行进程未加载有效的整组参数模板，请核对部署配置并重新加载");
        }

        var device = db.mapper.convertValue(base.device(), Device.class);
        normalizePointFields(device);
        var reads = cabinet.getPoints().stream().filter(point -> PlcParameterMapping.isReadField(point.getField())).toList();
        var schedule = cabinet.getPoints().stream().filter(point -> point.getField()!=null
                && PlcParameterMapping.SCHEDULE_FIELDS.contains(point.getField())).toList();
        var oldScheduleIds = new HashSet<String>();
        var oldParameterIds = new HashSet<String>();
        var scheduleIds = schedule.stream().map(Point::getId).toList();
        var newIds = new HashSet<>(scheduleIds);
        reads.forEach(point -> newIds.add(point.getId()));
        // 原有点位可能与新点位交错。以原参数组的位置为锚点，保留其他组的点位相对次序。
        var points = new ArrayList<Point>();
        boolean inserted = false;
        for (var point : device.getPoints()) {
            if (PlcParameterMapping.isPreviousOrCurrentReadField(point.getField())) {
                oldParameterIds.add(point.getId());
                if (!inserted) points.addAll(reads);
                inserted = true;
            } else if (point.getField()!=null && PlcParameterMapping.SCHEDULE_FIELDS.contains(point.getField())) {
                oldScheduleIds.add(point.getId());
            } else {
                if (newIds.contains(point.getId()))
                    throw new IllegalArgumentException("现有自定义点与运行参数模板的点位标识重复："+point.getId());
                points.add(point);
            }
        }
        if (!inserted) points.addAll(reads);
        points.addAll(schedule);
        device.setPoints(points);
        device.setParameters(cabinet.getParameters());
        device.setParameterCommit(cabinet.getParameterCommit());
        var policy = base.policy().bind(base.device());
        var ids = reads.stream().map(Point::getId).toList();
        var groups = policy.groups().stream().map(group -> {
            if (group.groupKey()==PlcReadGroup.RUN_PARAMETERS) {
                var selected = new ArrayList<>(ids);
                group.pointIds().stream().filter(id -> !oldParameterIds.contains(id)).forEach(selected::add);
                return new PlcCollectionPolicy.GroupConfig(group.groupKey(),group.category(),true,group.intervalMs(),selected);
            }
            if (group.groupKey()!=PlcReadGroup.RUN_STATE) return group;
            var stateIds = new ArrayList<>(group.pointIds());
            stateIds.removeAll(oldScheduleIds);
            stateIds.addAll(scheduleIds);
            return new PlcCollectionPolicy.GroupConfig(group.groupKey(),group.category(),group.enabled(),group.intervalMs(),stateIds);
        }).toList();
        return new Definition(device, new PlcCollectionPolicy(policy.runtimeIntervalMs(), policy.alarmIntervalMs(),
                policy.controlIdleIntervalMs(), policy.controlVerifyIntervalMs(), policy.requestTimeoutMs(), groups));
    }

    @Transactional
    public ParameterDefault initializeParameterDefault(long system, long sourceId, long expectedVersion, String username) {
        db.lockSite(system);
        requireRunParameterSource(system, sourceId);
        return new CommandDataStore(db).initializeTopDwellDefault(system, expectedVersion, username);
    }

    private Source requireRunParameterSource(long system, long sourceId) {
        var source = source(system, sourceId);
        boolean target = db.id("SELECT COUNT(*) FROM site_system WHERE id=:s AND system_code='ZQJ-01' AND enabled=1 AND deleted=0",
                args("s", system)) == 1;
        if (!target || !source.enabled() || !MODBUS.equals(source.protocol()) || !"plc-001".equals(source.code()))
            throw new PageApiException(404, "PLC_SOURCE_NOT_FOUND", "此更新仅适用于 ZQJ-01 的 plc-001 来源");
        return source;
    }

    /** 从已发布点表读取可选项，与设备连接及调度器回执无关。 */
    @Transactional(readOnly = true)
    public PointCatalog pointCatalog(long systemId, long sourceId) {
        var source = source(systemId, sourceId);
        if (!source.enabled() || !MODBUS.equals(source.protocol()))
            throw new PageApiException(404, "PLC_SOURCE_NOT_FOUND", "该系统未登记此启用的 PLC 来源");
        var revision = latest(systemId);
        var device = mapping(source.id(), source.code(), revision.json())
                .orElseThrow(() -> new PageApiException(409, "PLC_MAPPING_NOT_PUBLISHED", "该现场来源尚未发布点表"));
        var points = device.getPoints().stream().filter(Point::isEnabled)
                .filter(point -> !"settingsChangeVersion".equals(point.getField()))
                .map(point -> new PublishedPoint(point.getId(), point.getSymbol(),
                        point.getSymbol() == null || point.getSymbol().isBlank() ? point.getId() : point.getSymbol(),
                        point.getAddress(), point.getFunctionCode(), point.getDataType(), point.getReadGroupKey(),
                        point.getField(), point.getIndex(), point.getWinchId(), point.getSensorId(), point.getRopeId()))
                .toList();
        return new PointCatalog(device.getConfigurationVersion(), points);
    }

    public List<PageSystemBo> topology() {
        return db.topology();
    }

    /** 将来源身份与同一条已发布版本关联，采集线程只使用载入后的定义。 */
    @Transactional(readOnly = true)
    public Map<String, Definition> active() {
        var rows = db.jdbc.query("""
                SELECT d.system_id,d.id,d.source_code,d.source_name,d.protocol,d.enabled,c.config_json
                FROM data_source d JOIN site_system s ON s.id=d.system_id
                JOIN system_config_version c ON c.system_id=s.id AND c.status='PUBLISHED'
                  AND c.version_no=(SELECT MAX(v.version_no) FROM system_config_version v
                       WHERE v.system_id=s.id AND v.status='PUBLISHED')
                WHERE s.enabled=1 AND s.deleted=0 AND d.enabled=1 AND d.deleted=0 AND d.protocol='MODBUS_TCP'
                ORDER BY s.id,d.id
                """, Map.of(), (row, index) -> {
            var source = new Source(row.getLong(1), row.getLong(2), row.getString(3), row.getString(4),
                    row.getString(5), row.getBoolean(6));
            return Map.entry(source.code(), definition(source, db.map(row.getString(7))));
        });
        Map<String, Definition> result = new LinkedHashMap<>();
        for (var row : rows) {
            if (row.getValue().isEmpty()) continue;
            if (result.putIfAbsent(row.getKey(), row.getValue().orElseThrow()) != null)
                throw new IllegalStateException("PLC 来源编号重复：" + row.getKey());
        }
        if (result.size() > 64) throw new IllegalStateException("已启用 PLC 来源超过当前适配器容量");
        return result;
    }

    /** 从原发布版本恢复点表，供落盘采样处理使用。 */
    @Transactional(readOnly = true)
    public Optional<Device> capturedMapping(String sourceCode, long mappingVersion) {
        return db.jdbc.query("""
                SELECT d.id,c.config_json
                FROM data_source d JOIN system_config_version c ON c.system_id=d.system_id
                WHERE d.source_code=:source AND d.protocol='MODBUS_TCP'
                  AND c.version_no=:version AND c.status='PUBLISHED'
                """, args("source", sourceCode, "version", mappingVersion),
                (row, index) -> mapping(row.getLong(1), sourceCode, db.map(row.getString(2))))
                .stream().flatMap(Optional::stream)
                .filter(device -> java.util.Objects.equals(device.getConfigurationVersion(), mappingVersion))
                .findFirst();
    }

    public Optional<Draft> draft(Source source, String username) {
        return db.jdbc.query("""
                SELECT c.version_no,c.config_json FROM system_config_version c JOIN user_account u ON u.id=c.created_by
                WHERE c.system_id=:s AND c.status='DRAFT' AND u.username=:u AND u.enabled=1 AND u.deleted=0
                  AND JSON_UNQUOTE(JSON_EXTRACT(c.config_json,'$.plcSourceDraft.sourceId'))=:source
                ORDER BY c.version_no DESC LIMIT 1
                """,args("s",source.systemId(),"u",username,"source",Long.toString(source.id())),(r,i) -> {
            var value = object(db.map(r.getString(2)).get(DRAFT));
            return new Draft(r.getLong(1),((Number)value.get("baseVersion")).longValue(),
                    db.mapper.convertValue(value.get("definition"),Definition.class));
        }).stream().findFirst();
    }

    @Transactional
    public Draft saveDraft(long system, long sourceId, long expectedVersion, String username, String note, Definition incoming) {
        db.lockSite(system);
        source(system,sourceId);
        if (latest(system).version()!=expectedVersion)
            throw new PageApiException(409,"VERSION_CONFLICT","系统配置已变化，请读取最新版本");
        if (incoming.device().getPoints() == null || incoming.device().getParameters() == null
                || incoming.device().getPoints().size() > 512 || incoming.device().getParameters().size() > 8)
            throw new IllegalArgumentException("草稿的点位数量超过容量");
        var draftDevice=db.mapper.convertValue(incoming.device(),Device.class);
        normalizePointFields(draftDevice);
        PlcParameterMapping.validate(draftDevice);
        long next = db.id("SELECT COALESCE(MAX(version_no),0)+1 FROM system_config_version WHERE system_id=:s",args("s",system));
        long actor = db.id("SELECT id FROM user_account WHERE username=:u AND enabled=1 AND deleted=0",args("u",username));
        var snapshot = Map.of(DRAFT,Map.of("sourceId",sourceId,"baseVersion",expectedVersion,"definition",incoming));
        db.jdbc.update("""
                INSERT INTO system_config_version(system_id,version_no,status,config_json,created_by,created_at,change_note)
                VALUES(:s,:v,'DRAFT',:json,:u,:at,:note)
                """,args("s",system,"v",next,"json",db.json(snapshot),"u",actor,"at",time(Instant.now()),"note",note));
        return new Draft(next,expectedVersion,incoming);
    }

    @Transactional
    public PublicationView publish(long system, long sourceId, long expectedVersion, String username,
                                   String note, Definition incoming) {
        db.lockSite(system);
        Source source = source(system, sourceId);
        if (!MODBUS.equals(source.protocol())) throw new IllegalArgumentException("该来源协议没有 Modbus TCP 适配器");
        Revision previous = latest(system);
        String publishNote = note == null || note.isBlank() ? "发布 PLC 来源点表和采集策略" : note.strip();
        var publication = Map.of("sourceId", Long.toString(sourceId), "baseVersion", Long.toString(expectedVersion),
                "fingerprint", publicationFingerprint(username, publishNote, incoming));
        if (previous.version() != expectedVersion) {
            var replay = replayPublication(source, expectedVersion, publication);
            if (replay.isPresent()) return replay.orElseThrow();
            throw new PageApiException(409, "VERSION_CONFLICT", "系统配置已变化，请读取最新版本");
        }
        var device = db.mapper.convertValue(incoming.device(), Device.class);
        device.setId(source.code());
        device.setEnabled(true);
        normalizePointFields(device);
        if (PlcParameterMapping.requiresIntegerLayout(device) && (!PlcParameterMapping.isInteger(device) || PlcParameterMapping.legacyInteger(device))
                && (device.isWritesEnabled() || !device.getParameters().isEmpty()))
            throw new IllegalArgumentException("现场来源须发布含上下行速度与 M20 提交点的整组参数点表");
        PlcSettingsCodec.validateFixedTopDwellReadback(device);
        validateDefinition(device);
        var policy = (incoming.policy() == null ? device.collectionPolicy() : incoming.policy()).bind(device);
        validatePolicy(device, policy);
        requireEmergencyReadback(device, policy);

        var current = definition(source, previous.json()).orElse(null);
        if (current != null && sameEffectiveConfiguration(current, device, policy))
            return new PublicationView(previous.version(), current, PublicationOutcome.UNCHANGED);

        CommunicationMaintenanceStore.requireStopped(db, sourceId);
        requireIdle(db, system);
        validateBindings(system, device);
        var json = previous.json();
        alarmRules.validateSourceChange(sourceId, device, json);
        alarmRules.validateSourcePolicy(sourceId, json, collectedPoints(policy));
        long next = db.id("SELECT COALESCE(MAX(version_no),0)+1 FROM system_config_version WHERE system_id=:s", args("s", system));
        device.setConfigurationVersion(next);
        var mappings = publishedMappings(json);
        mappings.put(Long.toString(sourceId), device);
        json.put(SOURCES, mappings);
        var policies = object(json.get(POLICIES));
        policies.put(Long.toString(sourceId), new PlcCollectionPolicyStore.PublishedPolicy(next, policy));
        json.put(POLICIES, policies);
        json.remove("collectionPolicyRequest");
        json.put(PUBLICATION, publication);

        long operator = db.id("SELECT id FROM user_account WHERE username=:u AND enabled=1 AND deleted=0",
                args("u", username));
        db.jdbc.update("""
                INSERT INTO system_config_version(system_id,version_no,status,config_json,created_by,created_at,
                    published_by,published_at,change_note)
                VALUES(:s,:v,'PUBLISHED',:json,:u,:time,:u,:time,:note)
                """, args("s", system, "v", next, "json", db.json(json), "u", operator, "time", time(Instant.now()),
                "note", publishNote));
        alarmRules.initializeSource(system, sourceId, next, device);
        return new PublicationView(next, new Definition(device, policy, next), PublicationOutcome.PUBLISHED);
    }

    /** 同一发布基准、同一来源及相同提交内容只登记一次正式版本。 */
    private Optional<PublicationView> replayPublication(Source source, long baseVersion, Map<String, String> publication) {
        return db.jdbc.query("""
                SELECT version_no,config_json FROM system_config_version
                WHERE system_id=:s AND status='PUBLISHED' AND version_no>:v ORDER BY version_no LIMIT 1
                """, args("s", source.systemId(), "v", baseVersion), (row, index) ->
                new Revision(row.getLong(1), db.map(row.getString(2)))).stream().findFirst()
                .filter(revision -> publication.equals(object(revision.json().get(PUBLICATION))))
                .flatMap(revision -> definition(source, revision.json())
                        .map(value -> new PublicationView(revision.version(), value, PublicationOutcome.PUBLISHED)));
    }

    private boolean sameEffectiveConfiguration(Definition current, Device candidate, PlcCollectionPolicy policy) {
        return effectiveDevice(current.device()).equals(CONFIGURATION_VALUES, effectiveDevice(candidate))
                && comparablePolicy(current.policy()).equals(comparablePolicy(policy));
    }

    private ObjectNode effectiveDevice(Device device) {
        ObjectNode content = db.mapper.valueToTree(device);
        content.remove("configurationVersion");
        // 旧组字段只在缺少 readGroupKey 时用于推导，比较时已由规范化填入实际组。
        content.path("points").forEach(point -> ((ObjectNode) point).remove("readGroup"));
        if (device.getRuntimeIntervalMs() == null) content.put("runtimeIntervalMs", device.getPollIntervalMs());
        if (device.getRequestTimeoutMs() == null) content.put("requestTimeoutMs", device.getTimeoutMs());
        return content;
    }

    private static PlcCollectionPolicy comparablePolicy(PlcCollectionPolicy policy) {
        // 读取调度按点表顺序取组成员，组内成员清单本身只表示集合。
        var groups = policy.groups().stream().map(group -> new PlcCollectionPolicy.GroupConfig(group.groupKey(), group.category(),
                group.enabled(), group.intervalMs(), group.pointIds().stream().sorted().toList())).toList();
        return new PlcCollectionPolicy(policy.runtimeIntervalMs(), policy.alarmIntervalMs(), policy.controlIdleIntervalMs(),
                policy.controlVerifyIntervalMs(), policy.requestTimeoutMs(), groups);
    }

    private String publicationFingerprint(String actor, String note, Definition definition) {
        try {
            var canonical = db.mapper.convertValue(Map.of("actor", actor, "note", note, "definition", definition), Object.class);
            byte[] bytes = db.mapper.writer().with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).writeValueAsBytes(canonical);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (com.fasterxml.jackson.core.JsonProcessingException | NoSuchAlgorithmException e) {
            throw new IllegalArgumentException("无法登记 PLC 点表发布内容", e);
        }
    }

    public boolean hasMapping(long system, long sourceId) {
        return publishedMappings(latest(system).json()).get(Long.toString(sourceId)) != null;
    }

    public boolean mappedDevice(long system, String key) {
        return mappings(system).stream().flatMap(d -> d.getPoints().stream())
                .anyMatch(point -> point.isEnabled() && key.equals(point.getWinchId()));
    }

    public boolean mappedComponent(long system, String device, String key, String type) {
        return mappings(system).stream().flatMap(d -> d.getPoints().stream()).anyMatch(point ->
                point.isEnabled() && device.equals(point.getWinchId()) && switch (type) {
                    case "TENSION_SENSOR" -> key.equals(point.getSensorId());
                    case "HEIGHT_ENCODER" -> "encoderCount".equals(point.getField());
                    case "DRIVE_MOTOR" -> Set.of("winchTorque", "motorEnableFaultCode", "motorRunningFaultCode").contains(point.getField());
                    default -> false;
                });
    }

    private List<Device> mappings(long system) {
        return publishedMappings(latest(system).json()).values().stream().filter(Objects::nonNull)
                .map(value -> db.mapper.convertValue(value, Device.class)).toList();
    }

    static void requireIdle(SchemaJdbc db, long system) {
        if (db.id("SELECT COUNT(*) FROM run_record WHERE system_id=:s AND state IN ('RUNNING','PAUSED') AND voided_at IS NULL",
                args("s", system)) > 0)
            throw new PageApiException(409, "SYSTEM_RUN_ACTIVE", "当前轮次尚未结束，请在停机后维护配置");
    }

    private Revision latest(long system) {
        return db.jdbc.query("""
                SELECT version_no,config_json FROM system_config_version
                WHERE system_id=:s AND status='PUBLISHED' ORDER BY version_no DESC LIMIT 1
                """, args("s", system), (row, index) -> new Revision(row.getLong(1), db.map(row.getString(2))))
                .stream().findFirst().orElseGet(() -> new Revision(0, new LinkedHashMap<>()));
    }

    private Optional<Definition> definition(Source source, Map<String, Object> config) {
        return definition(source.id(), source.code(), config);
    }

    Optional<Definition> definition(long sourceId, String sourceCode, Map<String, Object> config) {
        var key = Long.toString(sourceId);
        var mapped = mapping(sourceId, sourceCode, config);
        if (mapped.isEmpty()) return Optional.empty();
        var device = mapped.get();
        var rawPolicy = object(config.get(POLICIES)).get(key);
        var revision = rawPolicy == null ? null
                : db.mapper.convertValue(rawPolicy, PlcCollectionPolicyStore.PublishedPolicy.class);
        var policy = (revision == null ? device.collectionPolicy() : revision.policy()).bind(device);
        validatePolicy(device, policy);
        return Optional.of(new Definition(device, policy,
                revision == null ? device.getConfigurationVersion() : revision.version()));
    }

    Optional<Device> mapping(long sourceId, String sourceCode, Map<String, Object> config) {
        var key = Long.toString(sourceId);
        var raw = publishedMappings(config).get(key);
        if (raw == null) return Optional.empty();
        var device = db.mapper.convertValue(raw, Device.class);
        device.setId(sourceCode);
        device.setEnabled(true);
        normalizePointFields(device);
        validateDefinition(device);
        return Optional.of(device);
    }

    private static void normalizePointFields(Device device) {
        if (device.getPoints() == null || device.getParameters() == null
                || device.getPoints().size() > 512 || device.getParameters().size() > 8
                || device.getPoints().stream().anyMatch(Objects::isNull) || device.getParameters().stream().anyMatch(Objects::isNull))
            throw new IllegalArgumentException("PLC 点表无效或超过适配器容量");
        for (var point : device.getPoints()) {
            if ("settingsTopStayTimeRaw".equals(point.getField())) point.setField("settingsTopDwellRaw");
            if (point.getReadGroupKey() == null)
                point.setReadGroupKey(PlcReadGroup.legacy(point.getField(), point.getReadGroup()));
            if (point.isEnabled() && "automaticRunState".equals(point.getField())
                    && (!Objects.equals(point.getAddress(), 200) || point.getFunctionCode() != 3
                    || point.getDataType() != PlcAccessProperties.DataType.INT16
                    || point.getReadGroupKey() != PlcReadGroup.RUN_STATE))
                throw new IllegalArgumentException("自动阶段须按 D200、功能码 03、INT16 读取");
        }
        for (var point : device.getParameters()) {
            if ("topStayTime".equals(point.getField())) point.setField("topDwellSeconds");
        }
    }

    private static void validateDefinition(Device device) {
        // 生产来源始终经已实现适配器的完整约束检查。
        var stop = device.getEmergencyStop();
        if (stop != null && stop.isEnabled() && (!Objects.equals(stop.getAddress(),15)
                || stop.getFunctionCode()!=5 || stop.getValue()==null || stop.getValue().compareTo(java.math.BigDecimal.ONE)!=0))
            throw new IllegalArgumentException("急停写点须为 M15 且触发值为 1");
        var properties = new PlcAccessProperties();
        properties.setEnabled(true);
        properties.setDevices(List.of(device));
        properties.validate();
        if (device.targetsLabSimulator())
            throw new IllegalArgumentException("生产配置不能连接联调模拟器");
    }

    public static void validatePolicy(Device definition, PlcCollectionPolicy policy) {
        var selected = collectedPoints(policy);
        var fields = new HashSet<String>();
        definition.getPoints().stream().filter(p -> p.isEnabled() && selected.contains(p.getId()))
                .forEach(p -> fields.add(p.getField()));
        if (!fields.containsAll(Set.of("systemState", "automaticRunState")))
            throw new IllegalArgumentException("采集配置须启用整机状态 D201 和自动阶段 D200");
        if (definition.isOperationModeCoversForceBatch() && !fields.contains("operationMode"))
            throw new IllegalArgumentException("测量批次需要启用模式读点 M10");
        if (PlcParameterMapping.isInteger(definition)) {
            if (PlcParameterMapping.legacyInteger(definition)) return;
            if ((PlcParameterMapping.readable(definition) || definition.isWritesEnabled())
                    && (!PlcParameterMapping.hasFullReadGroup(fields)
                    || !policy.group(PlcReadGroup.RUN_PARAMETERS).enabled()))
                throw new IllegalArgumentException("运行参数采集策略须启用八个参数读回点");
            if (definition.isWritesEnabled() && PlcParameterMapping.baseWritable(definition)
                    && (!fields.containsAll(Set.of("fault", "automaticCycleActive", "winchUp", "winchDown"))
                    || !fields.containsAll(PlcParameterMapping.SCHEDULE_FIELDS)))
                throw new IllegalArgumentException("参数写入需要启用故障、自动启停、单机方向和下次启动时分反馈");
            return;
        }
        if (definition.isWritesEnabled() && definition.getParameters().stream().anyMatch(Point::isEnabled)
                && !fields.containsAll(Set.of("settingsStartTimeRaw", "settingsIntervalRaw", "settingsSpeed",
                "fault", "automaticCycleActive", "winchUp", "winchDown")))
            throw new IllegalArgumentException("参数写入需要启用读回、故障、自动启停及单机方向反馈");
        if (definition.isWritesEnabled() && definition.getParameters().stream()
                .anyMatch(p -> p.isEnabled() && "topDwellSeconds".equals(p.getField()))
                && !fields.contains("settingsTopDwellRaw"))
            throw new IllegalArgumentException("顶部停留写入需要启用 D109 读回");
    }

    static Set<String> collectedPoints(PlcCollectionPolicy policy) {
        var selected = new HashSet<String>();
        policy.groups().stream().filter(PlcCollectionPolicy.GroupConfig::enabled)
                .forEach(group -> selected.addAll(group.pointIds()));
        return selected;
    }

    static void requireEmergencyReadback(Device device, PlcCollectionPolicy policy) {
        var stop = device.getEmergencyStop();
        if (device.isWritesEnabled() && stop != null && stop.isEnabled()
                && !policy.group(PlcReadGroup.EMERGENCY_FEEDBACK).enabled())
            throw new IllegalArgumentException("已启用急停写入的来源须保留操作后的急停读回");
    }

    private void validateBindings(long system, Device definition) {
        var devices = db.jdbc.query("""
                SELECT id,runtime_key,slot_no FROM power_device WHERE system_id=:s AND enabled=1 AND deleted=0 AND runtime_key IS NOT NULL
                """, args("s", system), (row, index) -> Map.entry(row.getString(2), new long[]{row.getLong(1), row.getInt(3)}));
        var byKey = new HashMap<String, long[]>();
        devices.forEach(entry -> byKey.put(entry.getKey(), entry.getValue()));
        for (var point : definition.getPoints()) {
            if (!point.isEnabled() || point.getWinchId() == null || point.getWinchId().isBlank()) continue;
            var device = byKey.get(point.getWinchId());
            boolean force = "ropeTension".equals(point.getField());
            int slot = force ? (point.getIndex() - 1) / 2 + 1 : point.getIndex();
            if (device == null || device[1] != slot)
                throw new IllegalArgumentException("测点 " + point.getId() + " 的动力设备或槽位不匹配");
            String kind = switch (point.getField()) {
                case "ropeTension" -> "TENSION_SENSOR";
                case "encoderCount" -> "HEIGHT_ENCODER";
                case "winchTorque", "motorEnableFaultCode", "motorRunningFaultCode" -> "DRIVE_MOTOR";
                default -> null;
            };
            if (kind == null) continue;
            int partSlot = force ? (point.getIndex() - 1) % 2 + 1 : 1;
            var components = db.jdbc.query("""
                    SELECT runtime_key,rope_key FROM device_component
                    WHERE device_id=:d AND component_type=:kind AND slot_no=:slot AND enabled=1 AND deleted=0
                    """, args("d", device[0], "kind", kind, "slot", partSlot),
                    (row, index) -> Arrays.asList(row.getString(1), row.getString(2)));
            if (components.size() != 1 || force && (!Objects.equals(components.get(0).get(0), point.getSensorId())
                    || !Objects.equals(components.get(0).get(1), point.getRopeId())))
                throw new IllegalArgumentException("测点 " + point.getId() + " 缺少启用的部件或钢绳绑定");
            if ("encoderCount".equals(point.getField())
                    && !com.company.project.domain.bo.plc.PlcEngineering.hasHeightCalibration(definition, slot))
                throw new IllegalArgumentException("测点 " + point.getId() + " 缺少编码器标定");
        }
    }

    private static Map<String, Object> object(Object value) {
        var entries = new LinkedHashMap<String, Object>();
        if (value instanceof Map<?, ?> source) source.forEach((key, entry) -> entries.put(key.toString(), entry));
        return entries;
    }

    private static Map<String, Object> publishedMappings(Map<String, Object> config) {
        var value = config.get(SOURCES);
        if (value != null && !(value instanceof Map<?,?>))
            throw new PageApiException(500,"PLC_CONFIGURATION_INVALID","已发布 PLC 点表资料无法读取，请核对系统配置");
        return object(value);
    }
}
