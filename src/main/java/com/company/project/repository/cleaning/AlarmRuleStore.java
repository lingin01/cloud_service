package com.company.project.repository.cleaning;

import com.company.project.config.PlcAccessProperties;
import com.company.project.config.PlcAccessProperties.Device;
import com.company.project.domain.bo.plc.AlarmRules;
import com.company.project.domain.exception.PageApiException;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;

import static com.company.project.repository.cleaning.SchemaJdbc.*;

@Repository
public class AlarmRuleStore {
    private static final Logger log = LoggerFactory.getLogger(AlarmRuleStore.class);
    private static final String RULES = "alarmRules";
    private static final String REVISION = "alarmRuleRevision";
    private static final String SWITCHED = "alarmRulesSwitched";
    private static final String DRAFTS = "alarmRuleDrafts";
    private static final String TEMPLATE = "D3_20261122";
    private static final String SAVE = "ALARM_RULE_DRAFT";
    private static final String PUBLISH = "ALARM_RULE_PUBLISH";
    private final SchemaJdbc db;
    private final AlarmRuleBindings bindings;
    private volatile RuntimeView runtime = new RuntimeView(false,false,Map.of(),Map.of(),Map.of());

    public record Draft(
            @NotBlank @Pattern(regexp="[1-9][0-9]{0,8}") String faultCode,
            @NotBlank @Size(max=24) String objectType,
            @NotBlank @Size(max=200) String title,
            @Pattern(regexp="NOTICE|SERIOUS") String severity,
            @Size(max=100) String contactName,
            @Size(max=64) String contactPhone,
            @Size(max=20) List<@NotBlank @Size(max=300) String> steps,
            @NotNull Boolean enabled,
            @Valid PopupDraft popup,
            String sourceId, String codePointId, String targetId, String detailPointId, Map<String,String> detailLabels,
            List<AlarmRules.@Valid Scenario> scenarios, Long mappingVersion, String measurementPointId) {
        public Draft(String faultCode,String objectType,String title,String severity,String contactName,
                     String contactPhone,List<String> steps,Boolean enabled,PopupDraft popup) {
            this(faultCode,objectType,title,severity,contactName,contactPhone,steps,enabled,popup,
                    null,null,null,null,null,null,null,null);
        }
        public Draft(String faultCode,String objectType,String title,String severity,String contactName,
                     String contactPhone,List<String> steps,Boolean enabled) {
            this(faultCode,objectType,title,severity,contactName,contactPhone,steps,enabled,null);
        }
    }
    public record PopupDraft(@NotBlank @Pattern(regexp="SERIOUS|RECOVERABLE") String type,
                             @NotNull Boolean autoDismiss,BigDecimal dismissAfterMs) {}
    public record PopupPolicy(String type,boolean autoDismiss,Integer dismissAfterMs) {}
    public record Publication(@NotNull @Positive Long expectedVersion,@PositiveOrZero Long expectedDraftVersion,
                              @Size(max=128) String requestId,@Valid Draft rule,
                              @Size(max=128) List<AlarmRules.@NotNull @Valid Key> ruleKeys,Boolean activate) {
        public Publication(Long expectedVersion,Draft rule) {
            this(expectedVersion,null,null,rule,null,false);
        }
    }
    public record DraftSave(@NotNull @PositiveOrZero Long expectedDraftVersion,@NotBlank @Size(max=128) String requestId,
                            @NotNull @Size(min=1,max=128) List<AlarmRules.@NotNull @Valid Rule> rules) {}
    public record Application(Long savedVersion,Long appliedVersion,Instant appliedAt,String state,String reason,String source) {}
    public record StatusCode(String sourceId,String codePointId,int faultCode,String title,String meaning) {}
    public record DraftIssue(String sourceId,String codePointId,Integer faultCode,String missingBinding,String reason) {}
    public record Entry(AlarmRules.Key ruleKey,@JsonUnwrapped AlarmRules.Rule rule,String severity,PopupPolicy popup) {}
    public record Rule(String faultCode,String objectType,String title,String severity,String contactName,
                       String contactPhone,List<String> steps,boolean enabled,String updatedAt,PopupPolicy popup) {}
    public record Rules(long version,List<Entry> entries,Application application,long draftVersion,List<Entry> draftEntries,
                        List<StatusCode> statusCodes,boolean switched,List<DraftIssue> draftIssues,List<Rule> legacyEntries) {}
    private record Published(long version,long editor,Map<String,Object> config) {}
    private record SharedDraft(long version,Map<String,AlarmRules.Rule> rules,Map<String,SeedState> sources) {}
    private record SeedState(String template,String codePointId,List<String> ruleKeys,List<String> issues) {}
    private record SourceRow(long system,String systemCode,String sourceId,String code,Long version,Map<String,Object> config) {}
    private record Applied(Long version,Instant at,Long failedVersion,String reason) {}
    private record RuntimeView(boolean loaded,boolean failed,Map<String,AlarmRules.Effective> rules,
                               Map<Long,Applied> applied,Map<String,Long> targets) {}
    private record Audit(String request,String hash,long system) {}

    public AlarmRuleStore(NamedParameterJdbcTemplate jdbc,ObjectMapper mapper) {
        db=new SchemaJdbc(jdbc,mapper);
        bindings=new AlarmRuleBindings(db);
    }

    @Transactional(readOnly=true)
    public Rules list(String source) {
        long system=db.site(source);
        return view(system,published(system),sharedDraft(system));
    }

    @Transactional(isolation=Isolation.READ_COMMITTED)
    public Rules saveDraft(String source,String actor,DraftSave request) {
        long system=db.site(source);
        db.lockSite(system);
        long user=operator(actor);
        var audit=audit(system, user, SAVE, request.requestId(),request);
        var replay=previous(audit);
        if (replay.isPresent()) return replay.get();
        var base=published(system);
        var existing=sharedDraft(system);
        requireDraftVersion(request.expectedDraftVersion(),existing);
        Map<String,AlarmRules.Rule> changed=new LinkedHashMap<>(existing.rules());
        Set<String> keys=new HashSet<>();
        for (var rule:request.rules()) {
            var key=key(rule.key());
            if (!keys.add(key)) throw bad("同一次草稿请求包含重复规则 "+key);
            validate(system,base,rule,false);
            changed.put(key,normalized(rule));
        }
        var saved=changed.equals(existing.rules())?existing:writeDraft(system,user,changed,existing.sources());
        var result=view(system,base,saved);
        audit(system,user,actor,SAVE,audit,request,existing.version(),result);
        return result;
    }

    @Transactional(isolation=Isolation.READ_COMMITTED)
    public Rules publish(String source,String actor,Publication request) {
        long system=db.site(source);
        db.lockSite(system);
        long user=operator(actor);
        var audit=audit(system,user,PUBLISH,request.requestId(),request);
        var replay=previous(audit);
        if (replay.isPresent()) return replay.get();
        var base=published(system);
        if (base.version()!=request.expectedVersion())
            throw new PageApiException(409,"VERSION_CONFLICT","告警资料已更新，请重新读取");
        var draft=sharedDraft(system);
        boolean activate=Boolean.TRUE.equals(request.activate());
        var selected=request.ruleKeys()==null?List.<AlarmRules.Key>of():request.ruleKeys();
        boolean single=request.rule()!=null;
        if (single&&!selected.isEmpty()||!single&&selected.isEmpty()&&!activate)
            throw bad("请提供要发布的故障码，或单独提交启用新版判定");
        if (!single || request.expectedDraftVersion()!=null) requireDraftVersion(request.expectedDraftVersion(),draft);
        var changes=new LinkedHashMap<String,AlarmRules.Rule>();
        if (single) {
            var rule=singleRule(base,draft,request.rule());
            var normalized=normalized(rule);
            validate(system,base,normalized,true);
            changes.put(key(normalized.key()),normalized);
        } else for (var selector : selected) {
            String key=key(selector);
            if (changes.containsKey(key)) throw bad("发布请求包含重复规则 "+key);
            var rule=draft.rules().get(key);
            if (rule==null) throw new PageApiException(409,"ALARM_RULE_DRAFT_MISSING","草稿已变化，请重新读取规则 "+key);
            validate(system,base,rule,true);
            changes.put(key,rule);
        }
        var before=publishedRules(base.config());
        var after=new LinkedHashMap<>(before);
        after.putAll(changes);
        changes.forEach((key,rule)->{
            if (changesDetection(before.get(key),rule))
                CommunicationMaintenanceStore.requireStopped(db,Long.parseLong(rule.sourceId()));
        });
        boolean switched=Boolean.TRUE.equals(base.config().get(SWITCHED));
        if (activate&&!switched) {
            if (!after.equals(before))
                throw new PageApiException(409,"ALARM_RULES_PENDING","请先发布规则，确认已应用后再启用新版判定");
            requireReady(system,base,draft,after);
            switched=true;
        }
        var draftRules=new LinkedHashMap<>(draft.rules());
        changes.keySet().forEach(draftRules::remove);
        var savedDraft=draftRules.equals(draft.rules())?draft:writeDraft(system,user,draftRules,draft.sources());
        var saved=base;
        if (!after.equals(before)||switched!=Boolean.TRUE.equals(base.config().get(SWITCHED))) {
            var config=new LinkedHashMap<>(base.config());
            var merged=definitions(config);
            merged.putAll(changes);
            long version=next(system);
            config.put(RULES,merged);
            config.put(REVISION,version);
            config.put(SWITCHED,switched);
            var at=time(Instant.now());
            db.jdbc.update("""
                    INSERT INTO system_config_version(system_id,version_no,status,config_json,created_by,created_at,
                        published_by,published_at,change_note)
                    VALUES(:s,:v,'PUBLISHED',:json,:u,:at,:u,:at,:note)
                    """,args("s",system,"v",version,"json",db.json(config),"u",user,"at",at,
                    "note",activate?"启用新版告警规则判定":"发布告警资料"));
            saved=new Published(version,user,config);
        }
        var result=view(system,saved,savedDraft);
        audit(system,user,actor,PUBLISH,audit,request,base.version(),result);
        return result;
    }

    private static boolean changesDetection(AlarmRules.Rule previous,AlarmRules.Rule next) {
        if (previous==null||!Objects.equals(previous.enabled(),next.enabled())
                ||!Objects.equals(previous.objectType(),next.objectType())
                ||!Objects.equals(previous.targetId(),next.targetId())
                ||!Objects.equals(previous.detailPointId(),next.detailPointId())
                ||!Objects.equals(previous.measurementPointId(),next.measurementPointId())
                ||!Objects.equals(previous.mappingVersion(),next.mappingVersion())
                ||previous.scenarios().size()!=next.scenarios().size()) return true;
        for (int i=0;i<previous.scenarios().size();i++) {
            var before=previous.scenarios().get(i);
            var after=next.scenarios().get(i);
            if (!Objects.equals(before.id(),after.id())||!Objects.equals(before.trigger(),after.trigger())
                    ||!Objects.equals(before.clearWhen(),after.clearWhen())
                    ||!Objects.equals(before.severity(),after.severity())) return true;
        }
        return false;
    }

    private void requireReady(long system,Published base,SharedDraft draft,Map<String,AlarmRules.Rule> rules) {
        var receipt=application(system,base);
        if (!"APPLIED".equals(receipt.state())||receipt.savedVersion()==null)
            throw new PageApiException(409,"ALARM_RULES_PENDING","请先确认已发布规则集完成应用");
        var sourceIds=sourceRows(system).stream().map(SourceRow::sourceId).toList();
        if (sourceIds.isEmpty()) throw bad("该系统没有已登记的现场来源");
        for (String sourceId:sourceIds) {
            CommunicationMaintenanceStore.requireStopped(db,Long.parseLong(sourceId));
            var seed=draft.sources().get(sourceId);
            if (seed==null)
                throw new PageApiException(409,"ALARM_RULES_NOT_REVIEWED","来源 "+sourceId+" 尚未完成初始告警资料准备");
            if (seed.ruleKeys().isEmpty()&&rules.values().stream().noneMatch(r->r.sourceId().equals(sourceId)))
                throw new PageApiException(409,"ALARM_RULES_NOT_REVIEWED","来源 "+sourceId+" 需要先核对点表并发布明确规则");
            var missing=seed.ruleKeys().stream().filter(key->!rules.containsKey(key)).toList();
            if (!missing.isEmpty()) throw new PageApiException(409,"ALARM_RULES_NOT_REVIEWED",
                    "请发布或停用尚未确认的 "+missing.size()+" 条故障码，首条为 "+missing.get(0));
        }
        Long active=db.jdbc.queryForObject("""
                SELECT COUNT(*) FROM alarm_event WHERE system_id=:s AND event_state='ACTIVE'
                """,args("s",system),Long.class);
        if (active!=null&&active>0)
            throw new PageApiException(409,"LEGACY_ALARMS_ACTIVE","请待本系统现有活动告警结束后再切换");
    }

    /** 点表发布持有同一系统锁。已发布规则和活动事件保留原有点位身份。 */
    public void validateSourceChange(long sourceId,Device proposed,Map<String,Object> config) {
        var rules=pointsInUse(config,sourceId);
        if (!rules.isEmpty()) {
            var previous=device(config,Long.toString(sourceId));
            bindings.validateSourceChange(previous,proposed,rules);
            long system=db.id("SELECT system_id FROM data_source WHERE id=:source",args("source",sourceId));
            for (var rule:rules) {
                if (Boolean.TRUE.equals(rule.enabled())) bindings.validate(system,sourceId,proposed,rule,true);
            }
        }
    }

    /** 规则引用的点必须仍在来源启用的周期采集组中。 */
    public void validateSourcePolicy(long sourceId,Map<String,Object> config,Set<String> collectedPointIds) {
        String id=Long.toString(sourceId);
        var device=device(config,id);
        for (var rule:pointsInUse(config,sourceId)) {
            if (!Boolean.TRUE.equals(rule.enabled())) continue;
            var missing=new TreeSet<>(AlarmRuleBindings.references(device,rule));
            missing.removeAll(collectedPointIds);
            if (!missing.isEmpty())
                throw new PageApiException(409,"ALARM_RULE_POINT_IN_USE","故障码 "+rule.faultCode()+" 仍在使用测点 "+missing.iterator().next());
        }
    }

    private List<AlarmRules.Rule> pointsInUse(Map<String,Object> config,long sourceId) {
        var rules=new ArrayList<>(forSource(publishedRules(config),Long.toString(sourceId)));
        rules.addAll(db.list("""
                SELECT JSON_EXTRACT(event_snapshot,'$.ruleSnapshot.rule')
                FROM alarm_event WHERE source_id=:source AND event_state='ACTIVE'
                    AND JSON_CONTAINS_PATH(event_snapshot,'one','$.ruleSnapshot.rule')
                """,args("source",sourceId),AlarmRules.Rule.class));
        return rules;
    }

    /** 首次发布来源点表时登记草稿，调用方已持有系统锁。 */
    public void initializeSource(long system,long source,long mappingVersion,Device device) {
        seed(system,source,mappingVersion,device,published(system),sharedDraft(system));
    }

    /** 已登记来源升级时初始化草稿，页面查询本身仅用于读取。 */
    @Transactional(isolation=Isolation.READ_COMMITTED)
    public void initializeExisting() {
        var sources=sourceRows(null);
        for (long system:sources.stream().map(SourceRow::system).distinct().sorted().toList()) {
            db.lockSite(system);
            var base=published(system);
            var draft=sharedDraft(system);
            for (var item:sources) {
                if (item.system()!=system) continue;
                var device=device(base.config(),item.sourceId());
                if (device!=null) draft=seed(system,Long.parseLong(item.sourceId()),
                        device.getConfigurationVersion(),device,base,draft);
            }
        }
    }

    private SharedDraft seed(long system,long source,Long mappingVersion,Device device,Published base,SharedDraft draft) {
        String id=Long.toString(source);
        var previous=draft.sources().get(id);
        var template=bindings.initial(system,source,device);
        var additions=new LinkedHashMap<>(draft.rules());
        var published=publishedRules(base.config());
        var unresolved=new ArrayList<>(template.unresolved().stream().map(DraftIssue::reason).toList());
        var legacy=legacyRules(system,base);
        for (var defaultRule : template.rules()) {
            var rule=withMapping(defaultRule,mappingVersion);
            var migrated=confirmedLegacy(system,source,rule,base.config());
            if (migrated!=null) rule=migrated;
            else if (legacy.stream().anyMatch(item->item.faultCode().equals(Integer.toString(defaultRule.faultCode()))))
                unresolved.add("故障码 "+rule.faultCode()+" 存在未绑定来源的旧资料，请核对后合并");
            String key=key(rule.key());
            if (!published.containsKey(key)) additions.putIfAbsent(key,rule);
        }
        var keys=template.rules().stream().map(rule->key(rule.key())).toList();
        var state=new SeedState(TEMPLATE,template.rules().stream().findFirst().map(AlarmRules.Rule::codePointId).orElse(null),
                keys,List.copyOf(unresolved));
        if (Objects.equals(previous,state)&&additions.equals(draft.rules())) return draft;
        var all=new LinkedHashMap<>(draft.sources());
        all.put(id,state);
        return writeDraft(system,base.editor(),additions,all);
    }

    private AlarmRules.Rule confirmedLegacy(long system,long source,AlarmRules.Rule rule,Map<String,Object> config) {
        var legacyKey=ruleKey(Integer.toString(rule.faultCode()));
        // 独立旧定义只有在数据库明确关联相同来源和已核实的 D3 时才转入草稿。
        var old=definitions(config).get(legacyKey);
        Rule previous;
        if (old instanceof Map<?,?> value) {
            if (!Objects.equals(rule.sourceId(),String.valueOf(value.get("sourceId")))
                    ||!Objects.equals(rule.codePointId(),value.get("codePointId"))) return null;
            previous=toLegacy(legacyKey,value);
        } else {
            previous=db.jdbc.query("""
                    SELECT object_type,title,severity,contact_name,contact_phone,guidance_steps,enabled,
                           JSON_EXTRACT(trigger_condition,'$.popup')
                    FROM alarm_definition WHERE system_id=:system AND source_id=:source AND rule_code=:key
                        AND source_key IN (:point,'faultCode') ORDER BY version DESC LIMIT 1
                    """,args("system",system,"source",source,"key",legacyKey,"point",rule.codePointId()),(row,index)->
                    toLegacy(legacyKey,row("object_type",row.getString(1),"title",row.getString(2),"severity",row.getString(3),
                            "contact_name",row.getString(4),"contact_phone",row.getString(5),
                            "guidance_steps",db.read(row.getString(6),Object.class),"enabled",row.getBoolean(7),
                            "popup",row.getString(8)==null?null:db.read(row.getString(8),Object.class))))
                    .stream().findFirst().orElse(null);
        }
        if (previous==null||!Objects.equals(previous.objectType(),rule.objectType())||rule.targetId()==null) return null;
        var popup=previous.popup();
        var scenarios=rule.scenarios().stream().map(scenario->{
            if (popup==null||!Objects.equals(previous.severity(),scenario.severity())) return scenario;
            return new AlarmRules.Scenario(scenario.id(),scenario.trigger(),scenario.clearWhen(),scenario.severity(),
                    popup.autoDismiss()?"TIMED":"UNTIL_CLEAR",popup.dismissAfterMs());
        }).toList();
        return new AlarmRules.Rule(rule.sourceId(),rule.codePointId(),rule.faultCode(),previous.enabled(),previous.title(),
                rule.objectType(),rule.targetId(),rule.detailPointId(),rule.detailLabels(),scenarios,previous.steps(),
                previous.contactName(),previous.contactPhone(),rule.mappingVersion(),rule.measurementPointId());
    }

    /** 采集线程只读内存。切换已登记但尚未加载时，暂停旧规则回退。 */
    public Optional<AlarmRules.Effective> runtime(String sourceCode) {
        return Optional.ofNullable(runtime.rules().get(sourceCode));
    }

    public boolean loaded() { return runtime.loaded(); }

    public Long savedRevision(long systemId) { return revision(published(systemId).config()); }

    public boolean communicationReady(String sourceCode,Long mappingVersion) {
        var current=runtime;
        if (!current.loaded()) return false;
        var effective=current.rules().get(sourceCode);
        if (effective==null) return !current.targets().containsKey(sourceCode);
        return appliedForMapping(current,effective,mappingVersion);
    }

    public boolean communicationReady(String sourceCode,Long mappingVersion,Long expectedRevision) {
        return communicationReady(runtime,sourceCode,mappingVersion,expectedRevision);
    }

    private static boolean communicationReady(RuntimeView current,String sourceCode,Long mappingVersion,Long expectedRevision) {
        if (!current.loaded()||current.failed()||!Objects.equals(expectedRevision,current.targets().get(sourceCode))) return false;
        if (expectedRevision==null) return true;
        var effective=current.rules().get(sourceCode);
        return effective!=null&&Objects.equals(expectedRevision,effective.version())
                &&appliedForMapping(current,effective,mappingVersion);
    }

    private static boolean appliedForMapping(RuntimeView current,AlarmRules.Effective effective,Long mappingVersion) {
        if (effective.version()==null||!Objects.equals(mappingVersion,effective.mappingVersion())) return false;
        var applied=current.applied().get(effective.systemId());
        return applied!=null&&Objects.equals(effective.version(),applied.version());
    }

    public synchronized void recordLoadFailure() {
        var previous=runtime;
        runtime=new RuntimeView(previous.loaded(),true,previous.rules(),previous.applied(),previous.targets());
    }

    public synchronized void reload(PlcAccessProperties properties) {
        var rows=sourceRows(null);
        var bySystem=new LinkedHashMap<Long,List<SourceRow>>();
        rows.forEach(row->bySystem.computeIfAbsent(row.system(),key->new ArrayList<>()).add(row));
        var previous=runtime;
        var current=new LinkedHashMap<String,AlarmRules.Effective>();
        var receipts=new LinkedHashMap<Long,Applied>();
        var targets=new LinkedHashMap<String,Long>();
        for (var group:bySystem.entrySet()) {
            var system=group.getKey();
            var sources=group.getValue();
            Long target=sources.get(0).version();
            var before=previous.applied().get(system);
            for (var source:sources) {
                if (target!=null) targets.put(source.code(),target);
                var old=previous.rules().get(source.code());
                if (old!=null) current.put(source.code(),old);
                else if (Boolean.TRUE.equals(source.config().get(SWITCHED)))
                    current.put(source.code(),effective(source,List.of(),null,Map.of()));
            }
            try {
                if (target==null) continue;
                var candidate=new LinkedHashMap<String,AlarmRules.Effective>();
                if (loadSystem(properties,sources,previous.rules(),candidate)) {
                    current.putAll(candidate);
                    receipts.put(system,before!=null&&Objects.equals(target,before.version())
                            ?new Applied(target,before.at(),null,null):new Applied(target,Instant.now(),null,null));
                } else if (before!=null) receipts.put(system,before);
            } catch (RuntimeException failure) {
                if (before==null||!Objects.equals(target,before.failedVersion()))
                    log.warn("系统 {} 的告警规则修订 {} 未采用，保留此前配置",system,target,failure);
                receipts.put(system,new Applied(before==null?null:before.version(),before==null?null:before.at(),
                        target,"规则引用无法应用，请核对已发布测点、采集组和对象绑定"));
            }
        }
        runtime=new RuntimeView(true,false,Map.copyOf(current),Map.copyOf(receipts),Map.copyOf(targets));
    }

    private boolean loadSystem(PlcAccessProperties properties,List<SourceRow> sources,
                               Map<String,AlarmRules.Effective> previous,Map<String,AlarmRules.Effective> candidate) {
        var config=sources.get(0).config();
        var rules=publishedRules(config);
        for (var source:sources) {
            var published=device(config,source.sourceId());
            var applied=properties.activeDevice(source.code()).orElse(null);
            var local=forSource(rules,source.sourceId());
            if (published==null&&local.isEmpty()) continue;
            if (published==null||applied==null||!Objects.equals(published.getConfigurationVersion(),applied.getConfigurationVersion())) return false;
            var old=previous.get(source.code());
            if (old!=null&&Objects.equals(source.version(),old.version())&&Objects.equals(applied.getConfigurationVersion(),old.mappingVersion())
                    && local.equals(old.rules())) {
                candidate.put(source.code(),old);
                continue;
            }
            var targets=new LinkedHashMap<AlarmRules.Key,AlarmRules.Target>();
            for (var rule:local) {
                if (Boolean.TRUE.equals(rule.enabled()))
                    targets.put(rule.key(),bindings.validate(source.system(),Long.parseLong(source.sourceId()),applied,rule,true));
            }
            validateSourcePolicy(Long.parseLong(source.sourceId()),config,collected(config,source.sourceId(),published));
            candidate.put(source.code(),effective(source,local,applied.getConfigurationVersion(),targets));
        }
        return true;
    }

    private static AlarmRules.Effective effective(SourceRow source,List<AlarmRules.Rule> rules,Long mapping,
                                                   Map<AlarmRules.Key,AlarmRules.Target> targets) {
        return new AlarmRules.Effective(source.system(),source.systemCode(),source.version(),List.copyOf(rules),
                Boolean.TRUE.equals(source.config().get(SWITCHED)),mapping,Map.copyOf(targets));
    }

    private List<SourceRow> sourceRows(Long system) {
        return db.jdbc.query("""
                SELECT s.id,s.system_code,d.id,d.source_code,c.config_json
                FROM data_source d JOIN site_system s ON d.system_id=s.id
                JOIN system_config_version c ON c.system_id=s.id AND c.status='PUBLISHED'
                    AND c.version_no=(SELECT MAX(v.version_no) FROM system_config_version v
                       WHERE v.system_id=s.id AND v.status='PUBLISHED')
                WHERE s.enabled=1 AND s.deleted=0 AND d.enabled=1 AND d.deleted=0 AND d.protocol='MODBUS_TCP'
                   AND (:s IS NULL OR s.id=:s)
                ORDER BY s.id,d.id
                """,args("s",system),(row,n)->{
            var config=db.map(row.getString(5));
            return new SourceRow(row.getLong(1),row.getString(2),row.getString(3),row.getString(4),revision(config),config);
        });
    }

    private Device device(Map<String,Object> config,String sourceId) {
        if (!(config.get("plcSources") instanceof Map<?,?> devices)||devices.get(sourceId)==null) return null;
        return db.mapper.convertValue(devices.get(sourceId),Device.class);
    }

    private Set<String> collected(Map<String,Object> config,String sourceId,Device device) {
        var policies=config.get("collectionPolicies") instanceof Map<?,?> entries?entries:Map.of();
        var raw=policies.get(sourceId);
        var policy=raw==null?device.collectionPolicy()
                :db.mapper.convertValue(raw,PlcCollectionPolicyStore.PublishedPolicy.class).policy();
        var points=new HashSet<String>();
        for (var group:policy.bind(device.getPoints()).groups()) if (group.enabled()) points.addAll(group.pointIds());
        return points;
    }

    private void validate(long system,Published base,AlarmRules.Rule rule,boolean publishing) {
        String key=key(rule.key());
        if (rule.faultCode()==50) throw bad("故障码 50 用于现场状态说明");
        var source=sourceRows(system).stream().filter(row->row.sourceId().equals(rule.sourceId())).findFirst()
                .orElseThrow(()->new PageApiException(404,"PLC_SOURCE_NOT_FOUND","该系统未登记此现场来源"));
        var device=device(base.config(),source.sourceId());
        if (device==null) throw new PageApiException(409,"PLC_MAPPING_NOT_READY","来源 "+rule.sourceId()+" 尚无已发布点表");
        if (!Objects.equals(rule.mappingVersion(),device.getConfigurationVersion()))
            throw new PageApiException(409,"PLC_MAPPING_CHANGED","故障码 "+rule.faultCode()+" 点表已更新，请重新选择相关测点");
        bindings.validate(system,Long.parseLong(source.sourceId()),device,rule,publishing);
        if (publishing&&Boolean.TRUE.equals(rule.enabled())) {
            var missing=new TreeSet<>(AlarmRuleBindings.references(device,rule));
            missing.removeAll(collected(base.config(),source.sourceId(),device));
            if (!missing.isEmpty()) throw bad("规则 "+key+" 引用未启用采集的点位 "+missing.iterator().next());
        }
    }


    private AlarmRules.Rule singleRule(Published base,SharedDraft draft,Draft input) {
        int code=Integer.parseInt(input.faultCode());
        if (input.sourceId()!=null&&input.codePointId()!=null&&input.scenarios()!=null) {
            return new AlarmRules.Rule(input.sourceId(),input.codePointId(),code,input.enabled(),input.title(),
                    input.objectType(),input.targetId(),input.detailPointId(),input.detailLabels(),input.scenarios(),
                    input.steps(),input.contactName(),input.contactPhone(),input.mappingVersion(),input.measurementPointId());
        }
        var candidates=new LinkedHashMap<>(publishedRules(base.config()));
        draft.rules().forEach(candidates::putIfAbsent);
        var matches=candidates.values().stream().filter(r->r.faultCode()==code).toList();
        if (matches.size()!=1) throw bad("旧格式规则缺少唯一来源和主报码点，请使用有来源的资料草稿");
        var old=matches.get(0);
        if (!old.objectType().equals(input.objectType()))
            throw bad("更改对象时需要同时提供目标档案编号");
        var popup=input.popup();
        var severity=input.severity();
        var scenarios=new ArrayList<AlarmRules.Scenario>();
        boolean matched=false;
        for (var scenario:old.scenarios()) {
            if (popup==null||!Objects.equals(severity,scenario.severity())) {
                scenarios.add(scenario);
                continue;
            }
            if (matched) throw bad("旧格式不能区分同级别的多个场景");
            matched=true;
            boolean auto=Boolean.TRUE.equals(popup.autoDismiss());
            Integer ms=duration(popup.dismissAfterMs());
            if (auto&&ms==null||!auto&&popup.dismissAfterMs()!=null) throw bad("弹窗关闭时间必须为正整数毫秒");
            scenarios.add(new AlarmRules.Scenario(scenario.id(),scenario.trigger(),scenario.clearWhen(),scenario.severity(),
                    auto?"TIMED":"UNTIL_CLEAR",ms));
        }
        if (popup!=null&&!matched) throw bad("没有与旧格式请求相符的告警场景");
        var device=device(base.config(),old.sourceId());
        if (device==null) throw bad("该来源没有已发布的 PLC 点表");
        if (!Objects.equals(old.mappingVersion(),device.getConfigurationVersion())) {
            // 已发布规则引用由点表发布环节校验；草稿改过映射时请回页面确认。
            boolean registered=publishedRules(base.config()).containsKey(key(old.key()));
            if (!registered) throw new PageApiException(409,"PLC_MAPPING_CHANGED","点表已更新，请重新确认草稿引用");
        }
        return new AlarmRules.Rule(old.sourceId(),old.codePointId(),code,input.enabled(),input.title(),old.objectType(),
                old.targetId(),old.detailPointId(),old.detailLabels(),scenarios,input.steps(),input.contactName(),
                input.contactPhone(),device.getConfigurationVersion(),old.measurementPointId());
    }

    private static AlarmRules.Rule withMapping(AlarmRules.Rule source,Long mapping) {
        return new AlarmRules.Rule(source.sourceId(), source.codePointId(),source.faultCode(),source.enabled(),source.title(),
                source.objectType(),source.targetId(),source.detailPointId(),source.detailLabels(),source.scenarios(),
                source.steps(),source.contactName(),source.contactPhone(),mapping,source.measurementPointId());
    }

    private static AlarmRules.Rule normalized(AlarmRules.Rule rule) {
        return new AlarmRules.Rule(rule.sourceId(),rule.codePointId(),rule.faultCode(),rule.enabled(),rule.title().strip(),
                rule.objectType(),rule.targetId(),rule.detailPointId(),rule.detailLabels(),rule.scenarios(),
                rule.steps().stream().map(String::strip).toList(),trim(rule.contactName()),trim(rule.contactPhone()),
                rule.mappingVersion(),rule.measurementPointId());
    }

    private static String trim(String value) {
        return value==null||value.isBlank()?null:value.strip();
    }

    private SharedDraft writeDraft(long system,long user,Map<String,AlarmRules.Rule> rules,Map<String,SeedState> sources) {
        long version=next(system);
        var at=time(Instant.now());
        db.jdbc.update("""
                INSERT INTO system_config_version(system_id,version_no,status,config_json,created_by,created_at,change_note)
                VALUES(:s,:v,'DRAFT',:json,:u,:at,'维护共享告警资料草稿')
                """,args("s",system,"v",version,"json",db.json(Map.of(DRAFTS,Map.of("rules",rules,"sources",sources))),"u",user,"at",at));
        return new SharedDraft(version,rules,sources);
    }

    private SharedDraft sharedDraft(long system) { return sharedDraft(system,null); }

    private SharedDraft sharedDraft(long system,Long revision) {
        if (Objects.equals(revision,0L)) return new SharedDraft(0,Map.of(),Map.of());
        return db.jdbc.query("""
                SELECT version_no,config_json FROM system_config_version
                WHERE system_id=:s AND status='DRAFT' AND JSON_CONTAINS_PATH(config_json,'one','$.alarmRuleDrafts')
                  AND (:v IS NULL OR version_no=:v)
                ORDER BY version_no DESC LIMIT 1
                """,args("s",system,"v",revision),(r,i)->{
            var archive=mapValue(db.map(r.getString(2)).get(DRAFTS),"告警资料草稿");
            var rules=readMap(archive.get("rules"),AlarmRules.Rule.class);
            var sources=readMap(archive.get("sources"),SeedState.class);
            return new SharedDraft(r.getLong(1),rules,sources);
        }).stream().findFirst().orElseGet(()->new SharedDraft(0,Map.of(),Map.of()));
    }

    private static void requireDraftVersion(Long expected,SharedDraft draft) {
        if (expected==null) throw bad("缺少告警资料草稿版本");
        if (draft.version()!=expected)
            throw new PageApiException(409,"DRAFT_VERSION_CONFLICT","告警资料草稿已更新，请重新读取");
    }

    private Published published(long system) { return published(system,null); }

    private Published published(long system,Long version) {
        return db.jdbc.query("""
                SELECT version_no,created_by,config_json FROM system_config_version
                WHERE system_id=:s AND status='PUBLISHED' AND (:v IS NULL OR version_no=:v)
                ORDER BY version_no DESC LIMIT 1
                """,args("s",system,"v",version),(r,i)->new Published(r.getLong(1),r.getLong(2),db.map(r.getString(3))))
                .stream().findFirst().orElseThrow(()->new PageApiException(409,"CONFIGURATION_NOT_READY","系统需先发布来源配置"));
    }

    private long operator(String actor) {
        return db.id("SELECT id FROM user_account WHERE username=:u AND enabled=1 AND deleted=0",args("u",actor));
    }

    private long next(long system) {
        return db.id("SELECT COALESCE(MAX(version_no),0)+1 FROM system_config_version WHERE system_id=:s",args("s",system));
    }

    private static String key(AlarmRules.Key key) {
        if (key.sourceId()==null||!key.sourceId().matches("[1-9][0-9]{0,18}")
                ||key.codePointId()==null||key.codePointId().isBlank()||key.codePointId().length()>100
                ||key.faultCode()==null||key.faultCode()<=0) throw bad("告警规则的来源、主报码点或报码无效");
        return key.sourceId()+":"+key.codePointId()+":"+key.faultCode();
    }

    private static PageApiException bad(String text) {
        return new PageApiException(400,"INVALID_ALARM_RULE",text);
    }

    private static List<AlarmRules.Rule> forSource(Map<String,AlarmRules.Rule> rules,String id) {
        return rules.values().stream().filter(rule->id.equals(rule.sourceId())).toList();
    }

    private List<Entry> entries(Collection<AlarmRules.Rule> source) {
        return source.stream().sorted(Comparator.comparing(AlarmRules.Rule::sourceId)
                .thenComparing(AlarmRules.Rule::codePointId).thenComparingInt(AlarmRules.Rule::faultCode))
                .map(rule->{
                    var scene=rule.scenarios().stream().filter(s->"SERIOUS".equals(s.severity())).findFirst()
                            .orElseGet(()->rule.scenarios().stream().findFirst().orElse(null));
                    var popup=scene==null||scene.displayMode()==null?null:new PopupPolicy(
                            "TIMED".equals(scene.displayMode())?"RECOVERABLE":"SERIOUS",
                            "TIMED".equals(scene.displayMode()),scene.dismissAfterMs());
                    return new Entry(rule.key(),rule,scene==null?null:scene.severity(),popup);
                }).toList();
    }

    private Rules view(long system,Published base,SharedDraft draft) {
        return view(system,base,draft,application(system,base));
    }

    private Rules view(long system,Published base,SharedDraft draft,Application application) {
        var status=new ArrayList<StatusCode>();
        var issues=new LinkedHashSet<DraftIssue>();
        var published=publishedRules(base.config());
        draft.sources().forEach((id,value)->{
            if (value.codePointId()!=null) {
                status.add(new StatusCode(id,value.codePointId(),0,"无故障报码","单独读到 0 不解除活动告警"));
                status.add(new StatusCode(id,value.codePointId(),50,"多次尝试后仍无法移动","现场状态信息"));
            }
            var mapped=device(base.config(),id);
            if (mapped==null) return;
            var template=bindings.initial(system,Long.parseLong(id),mapped);
            for (var issue:template.unresolved()) {
                var selected=issue.faultCode()==null?null:new AlarmRules.Key(id,issue.codePointId(),issue.faultCode());
                var current=selected==null?null:draft.rules().getOrDefault(key(selected),published.get(key(selected)));
                if (current==null||Boolean.TRUE.equals(current.enabled())) issues.add(issue);
            }
            for (var current:draft.rules().values()) {
                if (!id.equals(current.sourceId())||!Boolean.TRUE.equals(current.enabled())) continue;
                if (!Objects.equals(current.mappingVersion(),mapped.getConfigurationVersion())) {
                    issues.add(new DraftIssue(id,current.codePointId(),current.faultCode(),"mappingVersion",
                            "点表版本已更新，请在草稿中核对并重新确认规则的测点与设备绑定"));
                }
                if (current.targetId()==null&&issues.stream().noneMatch(issue->id.equals(issue.sourceId())
                        &&Objects.equals(current.faultCode(),issue.faultCode())&&"targetId".equals(issue.missingBinding()))) {
                    issues.add(new DraftIssue(id,current.codePointId(),current.faultCode(),"targetId",
                            "请在草稿中选择已核实的告警对象"));
                }
                for (var scenario:current.scenarios()) {
                    if (scenario.displayMode()==null) issues.add(new DraftIssue(id,current.codePointId(),current.faultCode(),
                            "displayMode","场景 "+scenario.id()+" 尚未确认弹窗方式"));
                }
            }
        });
        return new Rules(base.version(),entries(published.values()),application,draft.version(),
                entries(draft.rules().values()),List.copyOf(status),Boolean.TRUE.equals(base.config().get(SWITCHED)),
                List.copyOf(issues),legacyRules(system,base));
    }

    private Application application(long system,Published base) {
        var saved=revision(base.config());
        var running=runtime;
        var effective=running.applied().get(system);
        String source=saved==null?"SYSTEM_DEFAULT":"PUBLISHED";
        Long applied=effective==null?null:effective.version();
        Instant appliedAt=effective==null?null:effective.at();
        if (saved!=null&&saved.equals(applied)) return new Application(saved,applied,appliedAt,"APPLIED",null,source);
        if (saved!=null&&effective!=null&&saved.equals(effective.failedVersion()))
            return new Application(saved,applied,appliedAt,"FAILED",effective.reason(),source);
        if (saved!=null&&running.failed())
            return new Application(saved,applied,appliedAt,"FAILED","暂时无法加载已保存的告警规则，后台会重试",source);
        return new Application(saved,applied,appliedAt,"PENDING",null,source);
    }

    private static Long revision(Map<String,Object> config) {
        return config.get(REVISION) instanceof Number number?number.longValue():null;
    }

    private record SavedResult(long version,long draftVersion,Application application) {}

    private Audit audit(long system,long user,String type,String request,Object value) {
        if (request==null||request.isBlank()) {
            if (value instanceof Publication publication&&publication.rule()!=null&&publication.rule().sourceId()==null)
                return new Audit(null,null,system);
            throw bad("请提供有效请求编号");
        }
        var fingerprint=row("system",system,"user",user,"operation",type,"value",value);
        String hash;
        try {
            JsonNode tree=db.mapper.valueToTree(fingerprint);
            hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(db.json(canonical(tree)).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        return new Audit(request.strip(),hash,system);
    }

    private static Object canonical(JsonNode value) {
        if (value.isObject()) {
            var result=new TreeMap<String,Object>();
            value.fields().forEachRemaining(entry->result.put(entry.getKey(),canonical(entry.getValue())));
            return result;
        }
        if (value.isArray()) {
            var result=new ArrayList<>();
            value.forEach(item->result.add(canonical(item)));
            return result;
        }
        return value;
    }

    private Optional<Rules> previous(Audit audit) {
        if (audit.request()==null) return Optional.empty();
        return db.jdbc.query("""
                SELECT request_hash,after_value FROM operation_record WHERE request_id=:id
                """,args("id",audit.request()),(row,index)->{
            if (!audit.hash().equals(row.getString(1))) throw reused();
            SavedResult result=db.read(row.getString(2),SavedResult.class);
            long system=audit.system();
            return view(system,published(system,result.version()),sharedDraft(system,result.draftVersion()),result.application());
        }).stream().findFirst();
    }

    private static PageApiException reused() {
        return new PageApiException(409,"REQUEST_ID_REUSED","请求编号已用于其他操作或不同资料");
    }

    private void audit(long system,long user,String actor,String type,Audit audit,Object value,long previous,Rules result) {
        var at=time(Instant.now());
        var checkpoint=new SavedResult(result.version(),result.draftVersion(),result.application());
        try {
            db.jdbc.update("""
                    INSERT INTO operation_record(operation_code,system_id,origin,operation_type,operator_user_id,
                        operator_name_snapshot,target_type,target_id,request_id,request_hash,requested_value,before_value,after_value,
                        requested_at,confirmed_at,status,execution_state,result_code,config_version_id,updated_at)
                    VALUES(:code,:s,'ADMIN',:type,:u,:actor,'SYSTEM',:s,:request,:hash,:requested,:before,:after,
                        :at,:at,'CONFIRMED','NOT_APPLICABLE',:result,:version,:at)
                    """,args("code","ALARM-RULE-"+UUID.randomUUID(),"s",system,"u",user,"actor",actor,"type",type,
                    "request",audit.request(),"hash",audit.hash(),"requested",db.json(value),"before",db.json(Map.of("version",previous)),
                    "after",db.json(checkpoint),"at",at,"result",SAVE.equals(type)?"ALARM_DRAFT_SAVED":"ALARM_RULE_PUBLISHED",
                    "version",db.version(system,result.version())));
        } catch (DuplicateKeyException conflict) {
            throw reused();
        }
    }

    private List<Rule> legacyRules(long system,Published base) {
        Map<String,Rule> result=new TreeMap<>();
        db.jdbc.query("""
                SELECT rule_code,object_type,title,severity,contact_name,contact_phone,guidance_steps,enabled,updated_at,
                       JSON_EXTRACT(trigger_condition,'$.popup') popup
                FROM alarm_definition WHERE system_id=:s AND rule_code REGEXP '^FIELD_[1-9][0-9]{0,8}$' ORDER BY version,id
                """,args("s",system),(org.springframework.jdbc.core.RowCallbackHandler) r -> {
            String key=r.getString("rule_code");
            LocalDateTime updated=r.getObject("updated_at",LocalDateTime.class);
            result.put(key,toLegacy(key,row("object_type",r.getString("object_type"),"title",r.getString("title"),
                    "severity",r.getString("severity"),"contact_name",r.getString("contact_name"),"contact_phone",r.getString("contact_phone"),
                    "guidance_steps",db.read(r.getString("guidance_steps"),Object.class),"enabled",r.getBoolean("enabled"),
                    "popup",r.getString("popup")==null?null:db.read(r.getString("popup"),Object.class),
                    "updated_at",updated==null?null:updated.toInstant(ZoneOffset.UTC).toString())));
        });
        definitions(base.config()).forEach((key,value)->{
            if (key.matches("FIELD_[1-9][0-9]{0,8}")&&value instanceof Map<?,?> fields) result.put(key,toLegacy(key,fields));
        });
        return List.copyOf(result.values());
    }

    private static Rule toLegacy(String key,Map<?,?> source) {
        var steps=source.get("guidance_steps") instanceof List<?> list
                ?list.stream().filter(String.class::isInstance).map(String.class::cast).toList():List.<String>of();
        return new Rule(key.substring(6),text(source,"object_type","SYSTEM"),text(source,"title",""),
                text(source,"severity","NOTICE"),text(source,"contact_name",""),text(source,"contact_phone",""),steps,
                !Boolean.FALSE.equals(source.get("enabled")),text(source,"updated_at",null),
                storedPopup(source.get("popup")));
    }

    /** 兼容旧输入的显式配置；新发布流程逐场景校验，不调用该旧投影。 */
    static PopupPolicy resolvePopup(Draft draft,PopupPolicy previous) {
        var supplied=draft.popup();
        if (supplied==null) return previous;
        boolean auto=Boolean.TRUE.equals(supplied.autoDismiss());
        Integer duration=duration(supplied.dismissAfterMs());
        if (auto&&duration==null||!auto&&supplied.dismissAfterMs()!=null) throw bad("告警弹窗策略无效");
        return new PopupPolicy(supplied.type(),auto,duration);
    }

    private static PopupPolicy storedPopup(Object raw) {
        if (!(raw instanceof Map<?,?> values)) return null;
        String type=text(values,"type",null);
        if (!"SERIOUS".equals(type)&&!"RECOVERABLE".equals(type)) return null;
        Integer ms=values.get("dismissAfterMs") instanceof Number value?duration(new BigDecimal(value.toString())):null;
        boolean auto=Boolean.TRUE.equals(values.get("autoDismiss"))&&ms!=null;
        return new PopupPolicy(type,auto,auto?ms:null);
    }

    private static Integer duration(BigDecimal value) {
        if (value==null||value.signum()<=0||value.stripTrailingZeros().scale()>0
                ||value.compareTo(BigDecimal.valueOf(Integer.MAX_VALUE))>0) return null;
        return value.intValueExact();
    }

    static String ruleKey(String code) { return "FIELD_"+code; }

    static Map<String,Object> definitions(Map<String,Object> config) {
        return mapValue(config.get(RULES),"已发布告警资料");
    }

    private Map<String,AlarmRules.Rule> publishedRules(Map<String,Object> config) {
        var ruleSet=definitions(config);
        ruleSet.keySet().removeIf(key->key.startsWith("FIELD_"));
        return readMap(ruleSet,AlarmRules.Rule.class);
    }

    private <T> Map<String,T> readMap(Object source,Class<T> type) {
        var result=new LinkedHashMap<String,T>();
        mapValue(source,"告警规则版本").forEach((key,entry)->result.put(key,db.mapper.convertValue(entry,type)));
        return result;
    }

    private static Map<String,Object> mapValue(Object source,String name) {
        var values=new LinkedHashMap<String,Object>();
        if (source==null) return values;
        if (!(source instanceof Map<?,?> map)) throw new IllegalArgumentException(name+"格式无效");
        map.forEach((key,entry)->values.put(key.toString(),entry));
        return values;
    }

    private static String text(Map<?,?> map,String key,String fallback) {
        return map.get(key) instanceof String value?value:fallback;
    }
}

