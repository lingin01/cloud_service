package com.company.project.repository.cleaning;

import com.company.project.domain.bo.RuntimeProcessingConfiguration;
import com.company.project.domain.bo.RuntimeProcessingConfiguration.FieldLog;
import com.company.project.domain.bo.RuntimeProcessingConfiguration.Retention;
import com.company.project.domain.exception.PageApiException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.*;

import static com.company.project.repository.cleaning.SchemaJdbc.*;

@Repository
public class RuntimeProcessingSettingsStore {
    static final String REVISION_KEY = "processingSettingsRevision";
    private final SchemaJdbc db;

    public record Settings(long version, long revision, Retention runRetention, FieldLog fieldLog, String source) {
        public RuntimeProcessingConfiguration values() {
            return new RuntimeProcessingConfiguration(runRetention, fieldLog);
        }
    }
    private record Published(long version, Map<String,Object> config, boolean defaultLogEnabled) { }

    public RuntimeProcessingSettingsStore(NamedParameterJdbcTemplate jdbc,ObjectMapper mapper) {
        this.db = new SchemaJdbc(jdbc,mapper);
    }

    @Transactional(readOnly = true)
    public Settings current(String source) {
        long system=db.site(source);
        return settings(system,published(system));
    }

    public List<String> activeSources(String source) {
        return db.jdbc.queryForList("""
                SELECT source_code FROM data_source WHERE system_id=:s AND enabled=1 AND deleted=0 ORDER BY id
                """,args("s",db.site(source)),String.class);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Settings save(String source,String actor,String requestId,long expected,Retention retention,FieldLog fieldLog) {
        if (requestId==null || !requestId.matches("[A-Za-z0-9._-]{1,128}") || expected<0 || retention==null || fieldLog==null)
            throw new IllegalArgumentException("缺少有效的配置请求");
        long system=db.site(source);
        db.lockSite(system);
        long user=db.id("SELECT id FROM user_account WHERE username=:u AND enabled=1 AND deleted=0",args("u",actor));
        var requested=row("expectedVersion",expected,"runRetention",retention,"fieldLog",fieldLog);
        var prior=db.jdbc.query("""
                SELECT system_id,operator_user_id,operation_type,requested_value,after_value
                FROM operation_record WHERE request_id=:r
                """,args("r",requestId),(r,i)->row("systemId",r.getLong(1),"actorId",r.getLong(2),
                "kind",r.getString(3),"requested",db.map(r.getString(4)),"applied",db.map(r.getString(5))))
                .stream().findFirst();
        if (prior.isPresent()) {
            var audit=prior.get();
            if (!Objects.equals(audit.get("systemId"),system) || !Objects.equals(audit.get("actorId"),user)
                    || !"PROCESSING_SETTINGS".equals(audit.get("kind"))
                    || !sameRequest((Map<?,?>)audit.get("requested"),expected,retention,fieldLog))
                throw new PageApiException(409,"REQUEST_ID_REUSED","该请求编号已用于其他操作");
            var saved = db.mapper.convertValue(audit.get("applied"), Settings.class);
            return saved.source() == null
                    ? new Settings(saved.version(), saved.version(), saved.runRetention(), saved.fieldLog(), "LEGACY_PUBLISHED")
                    : saved;
        }
        var base=published(system);
        var before=settings(system,base);
        if (base.version()!=expected) throw new PageApiException(409,"VERSION_CONFLICT","处理配置已更新，请重新读取");
        var at=time(Instant.now());
        var after = before;
        if (!before.values().equals(new RuntimeProcessingConfiguration(retention, fieldLog))) {
            long next=db.id("SELECT COALESCE(MAX(version_no),0)+1 FROM system_config_version WHERE system_id=:s",args("s",system));
            base.config().put("runRetention",retention);
            base.config().put("fieldLog",fieldLog);
            base.config().put(REVISION_KEY,next);
            db.jdbc.update("""
                    INSERT INTO system_config_version(system_id,version_no,status,config_json,created_by,created_at,
                        published_by,published_at,change_note)
                    VALUES(:s,:v,'PUBLISHED',:json,:u,:at,:u,:at,'修改运行保留与普通点位日志')
                    """,args("s",system,"v",next,"json",db.json(base.config()),"u",user,"at",at));
            after = new Settings(next,next,retention,fieldLog,"PUBLISHED");
        }
        db.jdbc.update("""
                INSERT INTO operation_record(operation_code,system_id,origin,operation_type,operator_user_id,
                    operator_name_snapshot,target_type,target_id,request_id,request_hash,requested_value,before_value,after_value,
                    requested_at,confirmed_at,status,execution_state,result_code,config_version_id,updated_at)
                VALUES (:code,:s,'ADMIN','PROCESSING_SETTINGS',:u,:actor,'SYSTEM',:s,:request,SHA2(:value,256),:value,:before,:after,
                    :at,:at,'CONFIRMED','NOT_APPLICABLE','PROCESSING_CONFIGURATION_SAVED',:version,:at)
                """,args("code","PROCESS-"+UUID.randomUUID(),"s",system,"u",user,"actor",actor,"request",requestId,
                "value",db.json(requested),"before",db.json(before),"after",db.json(after),"at",at,"version",db.version(system,after.version())));
        return after;
    }

    private boolean sameRequest(Map<?,?> stored,long expected,Retention retention,FieldLog fieldLog) {
        return stored.get("expectedVersion") instanceof Number value && value.longValue()==expected
                && retention.equals(db.mapper.convertValue(stored.get("runRetention"),Retention.class))
                && fieldLog.equals(db.mapper.convertValue(stored.get("fieldLog"),FieldLog.class));
    }

    private Published published(long system) {
        return db.jdbc.query("""
                SELECT c.version_no,c.config_json,s.ordinary_log_enabled FROM system_config_version c
                JOIN site_system s ON s.id=c.system_id
                WHERE c.system_id=:s AND c.status='PUBLISHED' ORDER BY c.version_no DESC LIMIT 1
                """,args("s",system),(r,i)->new Published(r.getLong(1),db.map(r.getString(2)),r.getBoolean(3))).stream().findFirst()
                .orElseThrow(()->new PageApiException(409,"CONFIGURATION_NOT_READY","系统需先发布来源配置"));
    }

    private Settings settings(long system,Published published) {
        var root = published.config();
        var values = RuntimeProcessingConfiguration.fromRuntime(row("runRetention",root.get("runRetention"),
                "fieldLog",root.get("fieldLog"),"ordinaryLogEnabled",published.defaultLogEnabled()));
        String source = root.get(REVISION_KEY) != null ? "PUBLISHED"
                : hasLegacySettings(root) ? "LEGACY_PUBLISHED" : "SYSTEM_ARCHIVE";
        return new Settings(published.version(),revision(db,system,published.version(),root),values.runRetention(),values.fieldLog(),source);
    }

    private static boolean hasLegacySettings(Map<String,Object> root) {
        return root.get("runRetention") != null || root.get("fieldLog") != null;
    }

    static long revision(SchemaJdbc db, long system, long publishedVersion, Map<String,Object> root) {
        if (root.get(REVISION_KEY) instanceof Number revision) return revision.longValue();
        if (!hasLegacySettings(root)) return 0;
        Long audited = db.jdbc.queryForObject("""
                SELECT MAX(c.version_no) FROM system_config_version c
                JOIN operation_record o ON o.config_version_id=c.id AND o.system_id=c.system_id
                WHERE c.system_id=:s AND c.version_no<=:v AND c.status='PUBLISHED'
                  AND o.operation_type='PROCESSING_SETTINGS' AND o.status='CONFIRMED'
                """,args("s",system,"v",publishedVersion),Long.class);
        return audited == null ? 0 : audited;
    }
}
