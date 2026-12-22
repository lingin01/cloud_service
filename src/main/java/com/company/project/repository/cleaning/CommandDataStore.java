package com.company.project.repository.cleaning;

import com.company.project.domain.bo.*;
import com.company.project.domain.exception.PageApiException;
import com.company.project.domain.bo.plc.PlcParameterMapping;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import static com.company.project.repository.cleaning.SchemaJdbc.*;

/** 参数统一存system_parameter；远程操作统一存operation_record，协议应答不冒充执行确认。 */
final class CommandDataStore {
    final SchemaJdbc db;
    CommandDataStore(SchemaJdbc db){this.db=db;}
    private static final List<String> KEYS=List.of("startTime","intervalSeconds","groupSpeedMetersPerMinute","topDwellSeconds","downSpeedMetersPerMinute");
    private static final List<String> NAMES=List.of("首次启动时刻","间隔时间","上行速度","顶部停留","下行速度");
    private static final List<String> UNITS=List.of("HH:mm","s","m/min","s","m/min");
    private static final List<String> TYPES=List.of("TIME_OF_DAY","INTEGER","DECIMAL","INTEGER","DECIMAL");
    private static final int DEFAULT_TOP_DWELL_SECONDS = 30 * 60;
    private static final Set<String> UNVERIFIED_LEGACY=Set.of("PENDING","FAILED","UNCONFIRMED");
    private record SettingsState(long version,CleaningSettingsBo desired,Long appliedVersion,CleaningSettingsBo observed,
                                 String state,boolean hasBaselineRows,Map<String,StoredSettingsBo.Observation> observations) {}
    private record SavedVersion(long version,CleaningSettingsBo value) {}

    StoredSettingsBo settings(String source){
        long site=db.site(source);
        var state=parameterState(site);
        var saved=committedSettings(site,state);
        var result=new StoredSettingsBo(saved.version(),saved.value(),state.appliedVersion(),state.observed(),state.state(),
                saved.value()==null?"上次成功保存的运行参数未确认":"平台保存值与现场读回值已分别记录",
                null,null,null,state.observations());
        var receipt=db.one("SELECT feedback_snapshot FROM operation_record WHERE source_id=:s AND operation_type='PARAMETER_WRITE' AND feedback_snapshot IS NOT NULL ORDER BY id DESC LIMIT 1",args("s",db.source(source)),CleaningCommandStatusBo.class);
        return receipt.map(result::withReceipt).orElse(result);
    }

    private SettingsState parameterState(long site) {
        var rows=db.jdbc.queryForList("""
                SELECT parameter_key,desired_value,desired_version,observed_value,observed_at,observed_quality,applied_version,apply_state
                FROM system_parameter WHERE system_id=:s AND parameter_key IN (:keys)
                """,args("s",site,"keys",KEYS));
        Map<String,Object> desired=new HashMap<>(),observed=new HashMap<>();
        Map<String,StoredSettingsBo.Observation> observations=new HashMap<>();
        Set<Long> versions=new HashSet<>();
        Long applied=null;
        String applyState="UNSUPPORTED";
        for(var row:rows) {
            String key=(String)row.get("parameter_key");
            desired.put(key,row.get("desired_value"));
            observed.put(key,row.get("observed_value"));
            observations.put(key,new StoredSettingsBo.Observation(instant(row.get("observed_at")),
                    (String)row.get("observed_quality")));
            if (!"topDwellSeconds".equals(key) && !"downSpeedMetersPerMinute".equals(key))
                versions.add(((Number)row.get("desired_version")).longValue());
            if ("startTime".equals(key)) {
                if (row.get("applied_version") instanceof Number value) applied=value.longValue();
                applyState=(String)row.get("apply_state");
            }
        }
        long version=versions.stream().mapToLong(Long::longValue).max().orElse(0);
        var intended=settingsValue(desired);
        var initial=versions.size()==1 && intended!=null && intended.hasCoreValues()?intended:null;
        var actual=settingsValue(observed);
        if (initial==null || actual==null || !actual.hasCoreValues() || UNVERIFIED_LEGACY.contains(applyState)
                || !initial.matchesRequested(actual)) applied=null;
        return new SettingsState(version,initial,applied,actual,applyState,
                rows.stream().anyMatch(row->!"topDwellSeconds".equals(row.get("parameter_key"))
                        && (row.get("desired_value")!=null || ((Number)row.get("desired_version")).longValue()>0)),
                Map.copyOf(observations));
    }

    private SavedVersion committedSettings(long site,SettingsState current) {
        if (current.desired()!=null && !UNVERIFIED_LEGACY.contains(current.state()))
            return new SavedVersion(current.version(),current.desired());
        // 老版本可能已经覆盖待写值。仅使用当时确实获得一致现场读回的请求作为保存前像。
        var confirmed=db.one("""
                SELECT requested_value FROM operation_record WHERE system_id=:s AND operation_type='PARAMETER_WRITE'
                  AND status='CONFIRMED' AND result_code='PLC_SETTINGS_READBACK_CONFIRMED' AND requested_value IS NOT NULL
                ORDER BY confirmed_at DESC,id DESC LIMIT 1
                """,args("s",site),CleaningCommand.class);
        return confirmed.map(command->new SavedVersion(expectedVersion(command)+1,requestedSettings(command)))
                .orElse(new SavedVersion(current.version(),null));
    }

    private CleaningSettingsBo settingsValue(Map<String,Object> values) {
        var start = parse(values.get("startTime"), LocalTime::parse);
        var interval = parse(values.get("intervalSeconds"), Long::valueOf);
        var speed = parse(values.get("groupSpeedMetersPerMinute"), BigDecimal::new);
        var dwell = parse(values.get("topDwellSeconds"), Integer::valueOf);
        var down = parse(values.get("downSpeedMetersPerMinute"), BigDecimal::new);
        return start == null && interval == null && speed == null && dwell == null && down == null ? null
                : new CleaningSettingsBo(start, interval, speed, dwell, down);
    }

    private static <T> T parse(Object value, java.util.function.Function<String,T> parser) {
        try {
            return value==null?null:parser.apply(value.toString());
        } catch (DateTimeException | NumberFormatException malformed) {
            return null;
        }
    }

    private static List<String> values(CleaningSettingsBo value) {
        return value == null ? Collections.nCopies(KEYS.size(), null) : Arrays.asList(Objects.toString(value.startTime(),null),
                Objects.toString(value.intervalSeconds(),null),
                value.groupSpeedMetersPerMinute()==null?null:value.groupSpeedMetersPerMinute().stripTrailingZeros().toPlainString(),
                Objects.toString(value.topDwellSeconds(),null),
                value.downSpeedMetersPerMinute()==null?null:value.downSpeedMetersPerMinute().stripTrailingZeros().toPlainString());
    }

    private void parameters(long site, CleaningSettingsBo desired, long version, CleaningSettingsBo observed,
            Long applied, String state, Instant at, Long actor, boolean updateDwell, Long operation) {
        var ds = values(desired);
        var os = values(observed);
        for (int i = 0; i < KEYS.size(); i++) {
            if ((i == 3 && !updateDwell) || (i == 4 && desired.downSpeedMetersPerMinute() == null)) continue;
            db.put("system_parameter", row("system_id",site,"parameter_key",KEYS.get(i),"parameter_name",NAMES.get(i),
                    "unit",UNITS.get(i),"value_type",TYPES.get(i),"desired_value",ds.get(i),"desired_version",version,
                    "observed_value",os.get(i),"observed_at",os.get(i)==null?null:time(at),
                    "observed_quality",os.get(i)==null?"MISSING":"GOOD","applied_version",applied,
                    "apply_state",state,"modified_by",actor,"modified_at",time(at),"last_operation_id",operation),"system_id","parameter_key");
        }
    }

    boolean observe(String source, CleaningSettingsBo value, Instant at) {
        return observe(source,value,at,null);
    }

    boolean observe(String source, CleaningSettingsBo value, Instant at, PlcParameterMapping.Feedback feedback) {
        long site=db.site(source);
        db.lockSite(site);
        if (feedback!=null && !currentParameterVersions(site,source,feedback.mappingVersion(),feedback.policyVersion())) return false;
        var old=parameterState(site);
        boolean completeForSite = !"plc-001".equals(source) || (feedback!=null
                && value.downSpeedMetersPerMinute()!=null && value.topDwellSeconds()!=null);
        if (!old.hasBaselineRows() && completeForSite && value.hasCoreValues() && value.intervalSeconds()>0
                && old.observations().values().stream().noneMatch(evidence -> evidence.observedAt()!=null && evidence.observedAt().isAfter(at))
                && value.intervalSeconds()<=CleaningSettingsBo.MAX_INTERVAL_MINUTES*60L
                && value.groupSpeedMetersPerMinute().signum()>0 && value.groupSpeedMetersPerMinute().compareTo(BigDecimal.TEN)<=0) {
            // 首次合格的项目现场读回建立零版本。observed_at 保存其来源时刻，后续观察不改默认值。
            var baseline=new CleaningSettingsBo(value.startTime().withSecond(0).withNano(0),value.intervalSeconds(),
                    value.groupSpeedMetersPerMinute(),value.topDwellSeconds(),value.downSpeedMetersPerMinute());
            parameters(site,baseline,0,value,null,"SAVED",at,null,value.topDwellSeconds()!=null,null);
            return true;
        }
        var observed=values(value);
        var previous=values(old.observed());
        var desired=values(old.desired());
        boolean changed=false;
        for (int i=0;i<KEYS.size();i++) {
            if (observed.get(i)==null || observed.get(i).equals(previous.get(i))) continue;
            boolean matches=desired.get(i)!=null && switch(i) {
                case 0 -> CleaningSettingsBo.sameStartMinute(old.desired().startTime(),value.startTime());
                case 2, 4 -> new BigDecimal(desired.get(i)).compareTo(new BigDecimal(observed.get(i)))==0;
                default -> desired.get(i).equals(observed.get(i));
            };
            changed |= db.jdbc.update("""
                    INSERT INTO system_parameter (system_id,parameter_key,parameter_name,unit,value_type,observed_value,observed_at,observed_quality)
                    VALUES (:site,:key,:name,:unit,:type,:observed,:at,'GOOD')
                    ON DUPLICATE KEY UPDATE applied_version=CASE WHEN (observed_at IS NULL OR observed_at<VALUES(observed_at)) AND NOT :matches THEN NULL ELSE applied_version END,
                        apply_state=CASE WHEN (observed_at IS NULL OR observed_at<VALUES(observed_at)) AND NOT :matches AND apply_state='APPLIED' THEN 'SAVED' ELSE apply_state END,
                        observed_value=CASE WHEN observed_at IS NULL OR observed_at<VALUES(observed_at) THEN VALUES(observed_value) ELSE observed_value END,
                        observed_quality=CASE WHEN observed_at IS NULL OR observed_at<VALUES(observed_at) THEN 'GOOD' ELSE observed_quality END,
                        observed_at=CASE WHEN observed_at IS NULL OR observed_at<VALUES(observed_at) THEN VALUES(observed_at) ELSE observed_at END
                    """,args("site",site,"key",KEYS.get(i),"name",NAMES.get(i),"unit",UNITS.get(i),"type",TYPES.get(i),
                    "observed",observed.get(i),"at",time(at),"matches",matches)) > 0;
        }
        return changed;
    }

    StoredSettingsBo saveSettings(CleaningCommand command, long expected, CleaningSettingsBo value) {
        long site=db.site(command.deviceId());
        db.lockSite(site);
        var prior=existingRequest(command);
        if (!prior.isEmpty()) {
            var current=settings(command.deviceId());
            return operation(command.deviceId(),command.requestId(),null).map(current::withReceipt).orElse(current);
        }
        var old=parameterState(site);
        var saved=committedSettings(site,old);
        if (saved.value()==null) throw new PageApiException(503,"PARAMETER_BASELINE_UNCONFIRMED","尚未确认上次成功保存的运行参数");
        if (saved.version()!=expected) throw new org.springframework.dao.OptimisticLockingFailureException("配置版本已变化");
        verifyObservedVersion(command,old);
        if (parameterWritePending(site))
            throw new org.springframework.dao.OptimisticLockingFailureException("已有运行参数保存正在等待现场确认");
        var status=new CleaningCommandStatusBo(command.requestId(),command.commandId(),command.deviceId(),command.type(),
                CleaningCommandStatusBo.State.CREATED,"SETTINGS_REQUEST_REGISTERED","保存请求已登记，等待现场下发与读回",
                command.createdAt(),command.expiresAt(),Instant.now());
        saveOperation(command,status);
        return settings(command.deviceId()).withReceipt(status);
    }

    private boolean parameterWritePending(long site) {
        return db.id("""
                SELECT COUNT(*) FROM operation_record WHERE system_id=:s AND operation_type='PARAMETER_WRITE'
                  AND status IN ('CREATED','QUEUED','SENT','ACKNOWLEDGED','UNCONFIRMED') AND expires_at>:now
                """, args("s", site, "now", time(Instant.now()))) > 0;
    }

    private static void verifyObservedVersion(CleaningCommand command, SettingsState state) {
        Object expected=command.parameters().get("expectedObservedVersion");
        if (expected!=null && !expected.equals(CleaningSettingsBo.observedVersion(state.observed())))
            throw new org.springframework.dao.OptimisticLockingFailureException("现场参数已变化，请核对最新读数后再提交");
    }

    /** 调用方已在同一事务锁定 site_system，与现场保存、读回使用同一把锁。 */
    PlcPublishedConfigurationStore.ParameterDefault initializeTopDwellDefault(long site, long expected, String username) {
        var state = parameterState(site);
        var saved = committedSettings(site, state);
        if (saved.value() == null || state.desired() == null || UNVERIFIED_LEGACY.contains(state.state()))
            throw new PageApiException(409, "PARAMETER_BASELINE_UNCONFIRMED", "请先确认已保存的启动、间隔和速度参数");
        if (saved.version() != expected)
            throw new PageApiException(409, "CONFIGURATION_VERSION_CONFLICT", "运行参数保存版本已变化，请重新读取");
        if (parameterWritePending(site))
            throw new PageApiException(409, "PARAMETER_WRITE_PENDING", "已有运行参数保存正在等待现场确认");
        var version = Long.toString(saved.version());
        if (saved.value().topDwellSeconds() != null)
            return new PlcPublishedConfigurationStore.ParameterDefault(version, saved.value().topDwellSeconds(), false);

        long operator = db.id("SELECT id FROM user_account WHERE username=:u AND enabled=1 AND deleted=0", args("u", username));
        var params = args("s", site, "version", saved.version(), "seconds", Integer.toString(DEFAULT_TOP_DWELL_SECONDS),
                "operator", operator, "at", time(Instant.now()));
        // 初始化只写平台保存列。单独已有的读回证据及其生效版本原样保留。
        db.jdbc.update("""
                INSERT INTO system_parameter(system_id,parameter_key,parameter_name,unit,value_type,
                    desired_value,desired_version,apply_state,modified_by,modified_at)
                VALUES(:s,'topDwellSeconds','顶部停留','s','INTEGER',:seconds,:version,'SAVED',:operator,:at)
                ON DUPLICATE KEY UPDATE
                    desired_version=IF(desired_value IS NULL,:version,desired_version),
                    apply_state=IF(desired_value IS NULL,'SAVED',apply_state),
                    modified_by=IF(desired_value IS NULL,:operator,modified_by),
                    modified_at=IF(desired_value IS NULL,:at,modified_at),
                    desired_value=COALESCE(desired_value,:seconds)
                """, params);
        return new PlcPublishedConfigurationStore.ParameterDefault(version, DEFAULT_TOP_DWELL_SECONDS, true);
    }

    void confirm(CleaningCommand command, CleaningCommandStatusBo status, CleaningSettingsBo observed) {
        long site=db.site(command.deviceId());
        db.lockSite(site);
        var entry=existingRequest(command);
        if (entry.isEmpty() || !command.commandId().equals(entry.get(0).get("operation_code")))
            throw new org.springframework.dao.OptimisticLockingFailureException("参数请求已变化，现场读回未提交");
        var operation=entry.get(0);
        if ("CONFIRMED".equals(operation.get("status"))) return;
        var old=parameterState(site);
        var saved=committedSettings(site,old);
        var requested=requestedSettings(command);
        long expected=expectedVersion(command);
        boolean priorPending=UNVERIFIED_LEGACY.contains(old.state()) && old.version()==expected+1
                && requested.matchesRequested(old.desired());
        boolean feedbackMatches=status.parameterFeedback()!=null
                ? matchesParameterFeedback(site,command,status,operation,observed,requested)
                : !"plc-001".equals(command.deviceId()) && requested.matchesRequested(observed);
        if ("FAILED".equals(operation.get("status")) || !transportRecorded(operation) || !feedbackMatches
                || (!priorPending && saved.version()!=expected))
            throw new org.springframework.dao.OptimisticLockingFailureException("参数版本或现场读回不匹配");
        if (!saveOperation(command,status))
            throw new org.springframework.dao.OptimisticLockingFailureException("参数操作回执已变化");
        long actor=db.id("SELECT id FROM user_account WHERE username=:u",args("u",command.operatorId()));
        Instant observedAt=status.parameterFeedback()==null?status.updatedAt():status.parameterFeedback().sampledAt();
        parameters(site,requested,expected+1,observed,expected+1,"APPLIED",observedAt,actor,
                requested.topDwellSeconds()!=null,((Number)operation.get("id")).longValue());
        if (requested.topDwellSeconds()==null && observed.topDwellSeconds()!=null)
            observe(command.deviceId(),observed,observedAt,status.parameterFeedback());
    }

    private boolean matchesParameterFeedback(long site,CleaningCommand command,CleaningCommandStatusBo status,
            Map<String,Object> operation,CleaningSettingsBo observed,CleaningSettingsBo requested) {
        if (!(operation.get("feedback_snapshot") instanceof String json)) return false;
        var stored=db.read(json,CleaningCommandStatusBo.class).transport();
        var feedback=status.parameterFeedback();
        var plan=stored==null?null:stored.parameterWrites();
        return plan!=null && stored.equals(status.transport()) && stored.sent() && stored.acknowledged()
                && requested.downSpeedMetersPerMinute()!=null && requested.topDwellSeconds()!=null
                && requested.topDwellSeconds()>0 && stored.parameterDispatchConfirmed()
                && stored.confirmedWrites()==plan.writes().size() && plan.writes().equals(PlcParameterMapping.writes(requested))
                && currentParameterVersions(site,command.deviceId(),plan.mappingVersion(),plan.policyVersion())
                && feedback.belongsTo(command.deviceId(),command.requestId(),plan,stored.completedAt(),command.expiresAt())
                && feedback.differences(plan,stored.completedAt()).isEmpty()
                && PlcParameterMapping.decode(feedback).filter(value->value.equals(observed)).isPresent()
                && db.id("SELECT COUNT(*) FROM system_parameter WHERE system_id=:s AND parameter_key IN (:keys) AND observed_at>:at",
                        args("s",site,"keys",KEYS,"at",time(feedback.sampledAt())))==0;
    }

    private boolean currentParameterVersions(long site,String source,Long mapping,Long policy) {
        if (mapping==null) return false;
        String key=Long.toString(db.source(source));
        var json=db.jdbc.queryForObject("""
                SELECT config_json FROM system_config_version WHERE system_id=:s AND status='PUBLISHED'
                ORDER BY version_no DESC LIMIT 1
                """,args("s",site),String.class);
        var config=db.read(json,JsonNode.class);
        var version=config.path("plcSources").path(key).path("configurationVersion");
        var revision=config.path("collectionPolicies").path(key).path("version");
        return version.isIntegralNumber() && version.longValue()==mapping
                && Objects.equals(policy,revision.isIntegralNumber()?revision.longValue():version.longValue());
    }

    private static long expectedVersion(CleaningCommand command) {
        return ((Number)command.parameters().get("expectedVersion")).longValue();
    }

    private CleaningSettingsBo requestedSettings(CleaningCommand command) {
        return db.mapper.convertValue(command.parameters().get("settings"),CleaningSettingsBo.class);
    }
    StoredThresholdsBo thresholds(String source,String device){var rows=db.jdbc.queryForList("SELECT threshold_snapshot FROM power_device WHERE system_id=:s AND runtime_key=:w",args("s",db.site(source),"w",device),String.class);return rows.isEmpty()||rows.get(0)==null?new StoredThresholdsBo(0,List.of(),null,List.of(),"UNSUPPORTED"):db.read(rows.get(0),StoredThresholdsBo.class);}
    StoredThresholdsBo thresholds(CleaningCommand command,String device,long expected,List<StoredThresholdsBo.Value> values){
        long site=db.site(command.deviceId());db.lockSite(site);var prior=operation(command.deviceId(),command.requestId(),null);if(prior.isPresent()){saveOperation(command,prior.get());return thresholds(command.deviceId(),device).withReceipt(prior.get());}
        var old=thresholds(command.deviceId(),device);if(old.savedVersion()!=expected)throw new org.springframework.dao.OptimisticLockingFailureException("阈值版本冲突");
        var sensors=db.jdbc.queryForList("SELECT component_code FROM device_component WHERE device_id=:d AND component_type='TENSION_SENSOR' AND enabled=1 AND deleted=0",args("d",db.device(site,device)),String.class);
        if(values.size()!=sensors.size()||!new HashSet<>(sensors).equals(new HashSet<>(values.stream().map(StoredThresholdsBo.Value::sensorCode).toList())))throw new IllegalArgumentException("阈值必须对应本设备的实际传感器集合");
        for(var v:values)if(v.alarmThresholdKg()==null||v.safetyValueKg()==null||v.alarmThresholdKg().signum()<=0||v.safetyValueKg().compareTo(v.alarmThresholdKg())<=0)throw new IllegalArgumentException("提示阈值须为正数且小于保护值");
        var status=new CleaningCommandStatusBo(command.requestId(),command.commandId(),command.deviceId(),command.type(),CleaningCommandStatusBo.State.UNCONFIRMED,"THRESHOLDS_SAVED","阈值已保存，现场映射未接入时不下发",command.createdAt(),command.expiresAt(),Instant.now());
        var saved=new StoredThresholdsBo(expected+1,values,old.appliedVersion(),old.applied(),"SAVED").withReceipt(status);db.jdbc.update("UPDATE power_device SET threshold_snapshot=:v WHERE id=:d",args("v",db.json(saved),"d",db.device(site,device)));saveOperation(command,status);return saved;
    }
    static String canonical(JsonNode n){if(n.isNumber())return n.decimalValue().stripTrailingZeros().toPlainString();if(n.isArray()){var j=new StringJoiner(",","[","]");n.forEach(v->j.add(canonical(v)));return j.toString();}if(n.isObject()){var m=new TreeMap<String,JsonNode>();n.fields().forEachRemaining(e->m.put(e.getKey(),e.getValue()));var j=new StringJoiner(",","{","}");m.forEach((k,v)->j.add(com.fasterxml.jackson.databind.node.TextNode.valueOf(k).toString()+":"+canonical(v)));return j.toString();}return n.toString();}
    String hash(Object value){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical(db.mapper.valueToTree(value)).getBytes(StandardCharsets.UTF_8)));}catch(Exception e){throw new IllegalStateException(e);}}
    private String requestHash(CleaningCommand command) {
        return hash(List.of(command.deviceId(),command.operatorId(),command.type(),command.parameters()));
    }

    private List<Map<String,Object>> existingRequest(CleaningCommand command) {
        var rows=db.jdbc.queryForList("""
                SELECT id,operation_code,request_hash,requested_value,feedback_snapshot,status,result_code,updated_at,ack_at,confirmed_write_count
                FROM operation_record WHERE request_id=:r FOR UPDATE
                """,args("r",command.requestId()));
        if (rows.isEmpty()) return rows;
        var row=rows.get(0);
        String hash=requestHash(command);
        if (!hash.equals(row.get("request_hash"))) {
            if (!(row.get("requested_value") instanceof String json)
                    || !hash.equals(requestHash(db.read(json,CleaningCommand.class))))
                throw new IllegalArgumentException("请求编号已用于其他操作");
        }
        return rows;
    }

    boolean reserveOperation(CleaningCommand command,CleaningCommandStatusBo initial) {
        db.lockSite(db.site(command.deviceId()));
        if (!existingRequest(command).isEmpty()) return false;
        return saveOperation(command,initial);
    }

    boolean claimParameterSubmission(CleaningCommand command,CleaningCommandStatusBo initial) {
        long site=db.site(command.deviceId());
        db.lockSite(site);
        var rows=existingRequest(command);
        if (rows.isEmpty() || !"SETTINGS_REQUEST_REGISTERED".equals(rows.get(0).get("result_code"))
                || !command.commandId().equals(rows.get(0).get("operation_code"))) return false;
        var state=parameterState(site);
        verifyObservedVersion(command,state);
        var baseline=committedSettings(site,state);
        if (baseline.value()==null || baseline.version()!=expectedVersion(command))
            throw new org.springframework.dao.OptimisticLockingFailureException("配置已变化，参数未下发");
        return saveOperation(command,initial);
    }

    Optional<CleaningCommandStatusBo> rejectUnsubmittedParameter(CleaningCommand command,CleaningCommandStatusBo rejected) {
        db.lockSite(db.site(command.deviceId()));
        var rows=existingRequest(command);
        if (rows.isEmpty() || !"SETTINGS_REQUEST_REGISTERED".equals(rows.get(0).get("result_code"))) return Optional.empty();
        var original=db.read((String)rows.get(0).get("requested_value"),CleaningCommand.class);
        var terminal=new CleaningCommandStatusBo(original.requestId(),original.commandId(),original.deviceId(),original.type(),
                rejected.state(),rejected.code(),rejected.message(),original.createdAt(),original.expiresAt(),
                rejected.updatedAt(),rejected.transport());
        return saveOperation(original,terminal)?Optional.of(terminal):Optional.empty();
    }

    boolean saveOperation(CleaningCommand command,CleaningCommandStatusBo status){
        long site=db.site(command.deviceId()),source=db.source(command.deviceId());db.lockSite(site);
        String hash=requestHash(command);
        var previous=existingRequest(command);
        if(!previous.isEmpty()){
            var old=previous.get(0);
            if(instant(old.get("updated_at")).isAfter(status.updatedAt()))return false;
            if(Set.of("CONFIRMED","FAILED").contains(old.get("status")) || terminalUnconfirmed((String)old.get("result_code"))) return false;
        }
        boolean ack=status.transport()!=null ? status.transport().acknowledged() : Set.of("PLC_SETTINGS_WRITTEN_STORAGE_PENDING","PLC_EMERGENCY_WRITE_CONFIRMED").contains(status.code());
        boolean writeReadback="PLC_EMERGENCY_WRITE_READBACK_CONFIRMED".equals(status.code());
        boolean confirmed=status.state()==CleaningCommandStatusBo.State.SUCCEEDED&&Set.of("PLC_EMERGENCY_STOP_OBSERVED","PLC_EMERGENCY_STOP_CONFIRMED","PLC_EMERGENCY_STOP_CONFIRMED_NO_WRITE_REPLY","PLC_EMERGENCY_WRITE_READBACK_CONFIRMED","PLC_SETTINGS_READBACK_CONFIRMED").contains(status.code());
        String state=confirmed?"CONFIRMED":!status.state().terminal()&&ack?"ACKNOWLEDGED":switch(status.state().name()){case "CREATED","QUEUED"->status.state().name();case "FAILED","REJECTED","BLOCKED"->"FAILED";default->status.transport()!=null&&status.transport().sent()?"SENT":"UNCONFIRMED";};
        String type=switch(command.type()){case "emergency_stop"->"EMERGENCY_STOP";case "update_cleaning_parameters"->"PARAMETER_WRITE";default->"THRESHOLD_SAVE";};
        Object acknowledgedAt=previous.isEmpty()?null:previous.get(0).get("ack_at");
        long writes=previous.isEmpty()?0:((Number)previous.get(0).get("confirmed_write_count")).longValue();
        db.put("operation_record",row("operation_code",command.commandId(),"system_id",site,"source_id",source,"origin","REMOTE","operation_type",type,"operator_user_id",db.id("SELECT id FROM user_account WHERE username=:u",args("u",command.operatorId())),"operator_name_snapshot",command.operatorId(),"target_type","SYSTEM","target_id",site,"request_id",command.requestId(),"request_hash",hash,"requested_value",db.json(command),"requested_at",time(command.createdAt()),"expires_at",time(command.expiresAt()),
                "ack_at",acknowledgedAt!=null?acknowledgedAt:ack?time(status.transport()==null?status.updatedAt():status.transport().completedAt()):null,"confirmed_at",confirmed||writeReadback?time(status.updatedAt()):null,
                "confirmation_basis",writeReadback||confirmed&&status.parameterFeedback()!=null?"VALUE_MATCH_AFTER_WRITE":null,
                "status",state,"execution_state",confirmed?"CONFIRMED":"UNCONFIRMED","result_code",status.code(),"result_message",status.message(),
                "confirmed_write_count",Math.max(writes,status.transport()!=null?status.transport().confirmedWrites():ack?1:0),
                "feedback_snapshot",db.json(status),"config_version_id",db.version(site,status.transport()!=null
                        && status.transport().parameterWrites()!=null?status.transport().parameterWrites().mappingVersion():null),
                "updated_at",time(status.updatedAt())),"operation_code","system_id","source_id","request_id","requested_at","requested_value","expires_at","operator_user_id","operator_name_snapshot");
        return true;
    }
    Optional<CleaningCommandStatusBo> operation(String source,String request,String code){return db.one("SELECT feedback_snapshot FROM operation_record WHERE source_id=:s AND "+(code==null?"request_id=:r":"operation_code=:code")+" AND feedback_snapshot IS NOT NULL",args("s",db.source(source),"r",request,"code",code),CleaningCommandStatusBo.class);}

    List<CleaningCommand> pending() {
        var rows=db.jdbc.queryForList("""
                SELECT requested_value,feedback_snapshot,status,result_code FROM operation_record
                WHERE status IN ('SENT','ACKNOWLEDGED','UNCONFIRMED')
                  AND operation_type IN ('EMERGENCY_STOP','PARAMETER_WRITE') AND requested_value IS NOT NULL
                  AND COALESCE(result_code,'') NOT IN ('PLC_SETTINGS_READBACK_TIMEOUT','DEVICE_RESULT_TIMEOUT')
                  AND COALESCE(RIGHT(result_code,17),'')<>'_STOP_UNCONFIRMED'
                """,args());
        var pending=new ArrayList<CleaningCommand>();
        for (var row:rows) {
            if (!transportRecorded(row)) continue;
            var command=db.read((String)row.get("requested_value"),CleaningCommand.class);
            if ("update_cleaning_parameters".equals(command.type())) {
                var values=new LinkedHashMap<>(command.parameters());
                values.put("settings",requestedSettings(command));
                values.put("expectedVersion",expectedVersion(command));
                command=new CleaningCommand(command.commandId(),command.deviceId(),command.type(),values,
                        command.createdAt(),command.requestId(),command.operatorId(),command.expiresAt());
            }
            pending.add(command);
        }
        return pending;
    }

    private boolean transportRecorded(Map<String,Object> row) {
        String code=(String)row.get("result_code");
        if (terminalUnconfirmed(code)) return false;
        if (Set.of("SENT","ACKNOWLEDGED").contains(row.get("status"))) return true;
        if (code!=null && Set.of("PLC_SETTINGS_WRITTEN_STORAGE_PENDING","PLC_EMERGENCY_WRITE_CONFIRMED","PLC_EMERGENCY_SENT_NO_REPLY").contains(code)) return true;
        if (!(row.get("feedback_snapshot") instanceof String snapshot)) return false;
        var receipt=db.read(snapshot,CleaningCommandStatusBo.class);
        return receipt.transport()!=null && receipt.transport().sent();
    }

    private static boolean terminalUnconfirmed(String code) {
        return code!=null && ("PLC_SETTINGS_READBACK_TIMEOUT".equals(code) || "DEVICE_RESULT_TIMEOUT".equals(code)
                || code.endsWith("_STOP_UNCONFIRMED"));
    }
}
