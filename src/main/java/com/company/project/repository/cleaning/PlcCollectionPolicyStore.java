package com.company.project.repository.cleaning;

import com.company.project.config.PlcAccessProperties;
import com.company.project.domain.bo.plc.PlcCollectionPolicy;
import com.company.project.domain.bo.plc.PlcEmergencyControl;
import com.company.project.domain.bo.plc.PlcReadGroup;
import com.company.project.domain.exception.PageApiException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.*;

import static com.company.project.repository.cleaning.SchemaJdbc.*;

/** 将来源策略合并进完整的已发布配置，沿用系统版本锁和发布审计。 */
@Repository
public class PlcCollectionPolicyStore {
    private static final String KEY = "collectionPolicies";
    private static final String REQUEST = "collectionPolicyRequest";
    private static final String OPERATION = "PLC_COLLECTION_POLICY";
    private final SchemaJdbc db;
    private final PlcPublishedConfigurationStore definitions;
    private final PlcAccessProperties properties;
    private final AlarmRuleStore alarmRules;

    public record Binding(long systemId, long sourceId, String systemCode, String sourceCode) {}
    public record PublishedPolicy(long version, PlcCollectionPolicy policy) {}
    public record ConfigurationView(PublishedPolicy savedPolicy, PlcEmergencyControl emergencyControl) {}
    private record Submission(long expectedVersion, PlcCollectionPolicy policy, boolean legacyPeriodsOnly) {}
    private record Audit(String type, String hash, String result) {}

    public PlcCollectionPolicyStore(NamedParameterJdbcTemplate jdbc, ObjectMapper mapper,
            PlcPublishedConfigurationStore definitions, PlcAccessProperties properties, AlarmRuleStore alarmRules) {
        db = new SchemaJdbc(jdbc, mapper);
        this.definitions = definitions;
        this.properties = properties;
        this.alarmRules = alarmRules;
    }

    public Binding binding(String systemId, String sourceId) {
        return binding(identifier(systemId), identifier(sourceId));
    }

    private Binding binding(long systemId, long sourceId) {
        return db.jdbc.query("""
                SELECT s.id,d.id,s.system_code,d.source_code FROM data_source d JOIN site_system s ON s.id=d.system_id
                WHERE s.id=:system AND d.id=:source AND d.deleted=0 AND d.enabled=1 AND d.protocol='MODBUS_TCP'
                  AND s.deleted=0 AND s.enabled=1
                """, args("system",systemId,"source",sourceId), (row,n) -> new Binding(row.getLong(1), row.getLong(2),
                    row.getString(3), row.getString(4))).stream().findFirst()
                .orElseThrow(() -> new PageApiException(404, "PLC_SOURCE_NOT_FOUND", "该系统未登记此现场来源"));
    }

    public List<Binding> sources(String systemCode) {
        return db.jdbc.query("""
                SELECT s.id,d.id,s.system_code,d.source_code FROM data_source d JOIN site_system s ON s.id=d.system_id
                WHERE s.system_code=:code AND s.deleted=0 AND s.enabled=1 AND d.deleted=0 AND d.enabled=1
                  AND d.protocol='MODBUS_TCP' ORDER BY d.id
                """,args("code",systemCode),(row,n) -> new Binding(row.getLong(1),row.getLong(2),row.getString(3),row.getString(4)));
    }

    private static long identifier(String value) {
        try {
            if (value == null || !value.matches("[0-9]{1,19}")) throw new NumberFormatException();
            long id = Long.parseLong(value);
            if (id > 0) return id;
        } catch (NumberFormatException invalid) {
            throw new PageApiException(400, "INVALID_SOURCE_ID", "系统及来源标识无效");
        }
        throw new PageApiException(400, "INVALID_SOURCE_ID", "系统及来源标识无效");
    }

    public Optional<PublishedPolicy> current(Binding source) {
        return published(source.systemId()).flatMap(config -> read(config, source.sourceId()));
    }

    @Transactional(readOnly = true)
    public ConfigurationView configurationView(Binding source) {
        var config = published(source.systemId()).orElseGet(Map::of);
        var saved = read(config, source.sourceId()).orElse(null);
        var definition = definitions.definition(source.sourceId(), source.sourceCode(), config).orElse(null);
        if (definition == null) return new ConfigurationView(saved, PlcEmergencyControl.describe(null, null));

        var effective = saved == null ? null : new PublishedPolicy(saved.version(), definition.policy());
        return new ConfigurationView(effective, PlcEmergencyControl.describe(definition.device(), definition.policy()));
    }

    /** 本机旧点表加载器沿用来源编号查询。 */
    public Optional<PublishedPolicy> current(String device) {
        return db.jdbc.query("""
                SELECT d.id,c.config_json FROM data_source d
                JOIN system_config_version c ON c.system_id=d.system_id AND c.status='PUBLISHED'
                WHERE d.source_code=:device AND d.deleted=0 AND d.enabled=1 ORDER BY c.version_no DESC LIMIT 1
                """, args("device",device), (row,n) -> read(db.map(row.getString(2)), row.getLong(1))).stream()
                .findFirst().flatMap(value -> value);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PublishedPolicy save(Binding source, String username, String request, long expected, PlcCollectionPolicy policy) {
        return save(source, username, request, expected, policy, false);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PublishedPolicy save(Binding source, String username, String request, long expected, PlcCollectionPolicy policy,
                                boolean legacyPeriodsOnly) {
        long system = source.systemId();
        db.lockSite(system);
        if (!source.equals(binding(system, source.sourceId())))
            throw new PageApiException(409, "PLC_SOURCE_CHANGED", "现场来源已变化，请重新加载");
        long operator = db.id("SELECT id FROM user_account WHERE username=:u AND enabled=1 AND deleted=0",args("u",username));
        var submission = new Submission(expected, policy, legacyPeriodsOnly);
        String hash = requestHash(List.of(OPERATION, system, source.sourceId(), operator, submission));
        // 兼容上一实现已写入的规范化请求指纹。
        String previousHash = requestHash(List.of(OPERATION, system, source.sourceId(), operator,
                Map.of("expectedVersion", expected, "policy", policy)));
        var audit = db.jdbc.query("""
                SELECT operation_type,request_hash,after_value
                FROM operation_record WHERE request_id=:r
                """, args("r",request), (row,n) -> new Audit(row.getString(1), row.getString(2), row.getString(3)))
                .stream().findFirst();
        if (audit.isPresent()) {
            var prior = audit.get();
            if (!OPERATION.equals(prior.type()) || !hash.equals(prior.hash()) && !previousHash.equals(prior.hash()))
                throw reusedRequest();
            return db.read(prior.result(), PublishedPolicy.class);
        }
        var legacy = legacySubmission(source, request, operator, submission);
        if (legacy.isPresent()) return legacy.get();

        var config = published(system)
                .orElseThrow(() -> new PageApiException(409,"CONFIGURATION_NOT_READY","系统配置尚未发布"));
        var before = read(config, source.sourceId());
        if (before.map(PublishedPolicy::version).orElse(0L) != expected)
            throw new PageApiException(409, "VERSION_CONFLICT", "采集策略已变化，请重新加载");
        var device = selectedMapping(source, config);
        var base = before.map(PublishedPolicy::policy).orElseGet(device::collectionPolicy).bind(device);
        var validated = changedPeriods(policy, base, legacyPeriodsOnly).bind(device);
        validateGroups(device, validated);
        alarmRules.validateSourcePolicy(source.sourceId(), config, PlcPublishedConfigurationStore.collectedPoints(validated));
        long next = db.id("SELECT COALESCE(MAX(version_no),0)+1 FROM system_config_version WHERE system_id=:s",args("s",system));
        var revision = new PublishedPolicy(next, validated);
        Map<String,Object> policies = new LinkedHashMap<>();
        if (config.get(KEY) instanceof Map<?,?> old) old.forEach((key,value) -> policies.put(key.toString(),value));
        policies.put(Long.toString(source.sourceId()), revision);
        config.put(KEY, policies);
        config.put(REQUEST, Map.of("id",request,"source",source.sourceId(),"operator",operator,"previous",expected));
        var at = time(Instant.now());
        db.jdbc.update("""
                INSERT INTO system_config_version(system_id,version_no,status,config_json,created_by,created_at,
                     published_by,published_at,change_note)
                VALUES(:s,:v,'PUBLISHED',:config,:o,:at,:o,:at,:note)
                """,args("s",system,"v",next,"config",db.json(config),"o",operator,"at",at,"note","更新来源 PLC 采集策略"));
        try {
            db.jdbc.update("""
                    INSERT INTO operation_record(operation_code,system_id,source_id,origin,operation_type,
                        operator_user_id,operator_name_snapshot,target_type,target_id,request_id,
                        request_hash,requested_value,before_value,after_value,requested_at,confirmed_at,status,execution_state,
                        result_code,config_version_id,updated_at)
                    VALUES(:code,:s,:d,'ADMIN',:type,:o,:actor,'DATA_SOURCE',:d,:request,:hash,:body,:before,:after,
                        :at,:at,'CONFIRMED','NOT_APPLICABLE','COLLECTION_POLICY_SAVED',:version,:at)
                    """, args("code","PLC-POLICY-"+UUID.randomUUID(),"s",system,"d",source.sourceId(),
                    "type",OPERATION,"o",operator,"actor",username,"request",request,"hash",hash,"body",db.json(submission),
                    "before",db.json(before.orElse(null)),"after",db.json(revision),"at",at,
                    "version",db.version(system,next)));
        } catch (DuplicateKeyException conflict) {
            throw reusedRequest();
        }
        return revision;
    }

    private Optional<PublishedPolicy> legacySubmission(Binding source, String request, long operator, Submission submission) {
        var past = db.jdbc.query("""
                SELECT config_json FROM system_config_version
                WHERE system_id=:s AND JSON_UNQUOTE(JSON_EXTRACT(config_json,'$.collectionPolicyRequest.id'))=:r
                ORDER BY version_no LIMIT 1
                """,args("s",source.systemId(),"r",request),(row,n) -> db.map(row.getString(1))).stream().findFirst();
        if (past.isEmpty()) return Optional.empty();
        var submitted = (Map<?,?>) past.get().get(REQUEST);
        var saved = read(past.get(), source.sourceId()).orElse(null);
        if (saved == null || !Long.toString(source.sourceId()).equals(String.valueOf(submitted.get("source")))
                || !Long.toString(operator).equals(String.valueOf(submitted.get("operator")))
                || !Long.toString(submission.expectedVersion()).equals(String.valueOf(submitted.get("previous"))))
            throw reusedRequest();
        if (!saved.policy().equals(submission.policy())) {
            try {
                if (!saved.policy().equals(submission.policy().bind(selectedMapping(source, past.get())))) throw reusedRequest();
            } catch (IllegalArgumentException invalid) {
                throw reusedRequest();
            }
        }
        return Optional.of(saved);
    }

    private Optional<Map<String,Object>> published(long system) {
        return db.jdbc.query("""
                SELECT config_json FROM system_config_version
                WHERE system_id=:s AND status='PUBLISHED' ORDER BY version_no DESC LIMIT 1
                """,args("s",system),(row,n) -> db.map(row.getString(1))).stream().findFirst();
    }

    private PlcAccessProperties.Device selectedMapping(Binding source, Map<String,Object> config) {
        var mapping = properties.isDatabaseConfiguration()
                ? definitions.mapping(source.sourceId(), source.sourceCode(), config) : properties.activeDevice(source.sourceCode());
        return mapping.orElseThrow(() -> new PageApiException(409, "PLC_MAPPING_NOT_PUBLISHED", "该现场来源尚无可用的读取点表"));
    }

    private void validateGroups(PlcAccessProperties.Device device, PlcCollectionPolicy policy) {
        if (properties.isDatabaseConfiguration()) PlcPublishedConfigurationStore.validatePolicy(device, policy);
        PlcPublishedConfigurationStore.requireEmergencyReadback(device, policy);
    }

    private static PlcCollectionPolicy changedPeriods(PlcCollectionPolicy submitted, PlcCollectionPolicy base,
                                                       boolean legacyPeriodsOnly) {
        var groups = Arrays.stream(PlcReadGroup.values()).map(key -> {
            var existing = base.group(key);
            var proposed = submitted.group(key);
            if (!legacyPeriodsOnly && (proposed.enabled() != existing.enabled()
                    || proposed.pointIds() != null && !new HashSet<>(proposed.pointIds()).equals(new HashSet<>(existing.pointIds()))))
                throw new PageApiException(409, "COLLECTION_MEMBERSHIP_CHANGED",
                        "读取组 " + key + " 的启用状态或点位有变化，请重新加载或经维护流程发布点表");
            return new PlcCollectionPolicy.GroupConfig(key, existing.category(), existing.enabled(),
                    proposed.intervalMs(), existing.pointIds());
        }).toList();
        return new PlcCollectionPolicy(base.runtimeIntervalMs(), base.alarmIntervalMs(), base.controlIdleIntervalMs(),
                submitted.controlVerifyIntervalMs(), submitted.requestTimeoutMs(), groups);
    }

    private static PageApiException reusedRequest() {
        return new PageApiException(409, "REQUEST_ID_REUSED", "请求编号已被其他操作使用");
    }

    private String requestHash(Object value) {
        try {
            byte[] payload = CommandDataStore.canonical(db.mapper.valueToTree(value)).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    private Optional<PublishedPolicy> read(Map<String,Object> config, long sourceId) {
        if (!(config.get(KEY) instanceof Map<?,?> policies)) return Optional.empty();
        Object value = policies.get(Long.toString(sourceId));
        return value == null ? Optional.empty() : Optional.of(db.mapper.convertValue(value, PublishedPolicy.class));
    }
}
