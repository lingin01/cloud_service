package com.company.project.repository.cleaning;
import com.company.project.infrastructure.logging.RepeatedFailureLog;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.company.project.domain.bo.page.PageSystemBo;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.core.type.TypeReference;
import org.springframework.jdbc.core.namedparam.*;
import java.time.*;
import java.util.*;

/** 新结构公共访问。内部绑定身份与可修改展示编号分开；所有DATETIME按UTC。 */
final class SchemaJdbc {
    private final java.util.concurrent.ConcurrentMap<Long,SiteTiming> localOwners=new java.util.concurrent.ConcurrentHashMap<>();
    static void afterSuccessfulCommit(Runnable report) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) { report.run(); return; }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { report.run(); }
        });
    }

    private static final org.slf4j.Logger LOCK_LOG=org.slf4j.LoggerFactory.getLogger(SchemaJdbc.class);
    private final RepeatedFailureLog lockFailures = new RepeatedFailureLog(LOCK_LOG, "站点加锁");
    record StatisticsStart(long site,Instant instant){
        LocalDate day(){return instant.atZone(BUSINESS_ZONE).toLocalDate();}
    }
    volatile StatisticsStart statistics;
    Instant statisticsStart(long site){
        var rule=statistics;
        return rule!=null && rule.site()==site?rule.instant():null;
    }
    final HistoryChanges changes;
    final NamedParameterJdbcTemplate jdbc;
    final ObjectMapper mapper;
    static final ZoneId BUSINESS_ZONE=ZoneId.of("Asia/Shanghai");
    SchemaJdbc(NamedParameterJdbcTemplate jdbc,ObjectMapper mapper){this.jdbc=jdbc;this.mapper=mapper;this.changes=HistoryChanges.forJdbc(jdbc);}
    static LocalDateTime time(Instant value){return value==null?null:LocalDateTime.ofInstant(value,ZoneOffset.UTC);}
    static Instant instant(Object value){return value==null?null:(value instanceof java.sql.Timestamp t?t.toLocalDateTime():(LocalDateTime)value).toInstant(ZoneOffset.UTC);}
    static MapSqlParameterSource args(Object... pairs){var p=new MapSqlParameterSource();for(int i=0;i<pairs.length;i+=2)p.addValue((String)pairs[i],pairs[i+1]);return p;}
    String json(Object value){try{return value==null?null:mapper.writeValueAsString(value);}catch(Exception e){throw new IllegalArgumentException("无法保存业务数据",e);}}
    <T>T read(String value,Class<T> type){try{return mapper.readerFor(type).with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).readValue(value);}catch(Exception e){throw new IllegalStateException("新表数据无法读取",e);}}
    Map<String,Object> map(String value){try{return value==null?new LinkedHashMap<>():mapper.readerFor(new TypeReference<LinkedHashMap<String,Object>>(){}).with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).readValue(value);}catch(Exception e){throw new IllegalStateException("配置快照无效",e);}}
    <T>List<T> list(String sql,MapSqlParameterSource p,Class<T> type){return jdbc.query(sql,p,(r,n)->read(r.getString(1),type));}
    <T>Optional<T> one(String sql,MapSqlParameterSource p,Class<T> type){return list(sql,p,type).stream().findFirst();}
    long id(String sql,MapSqlParameterSource p){Long value=jdbc.queryForObject(sql,p,Long.class);if(value==null)throw new IllegalStateException("缺少已发布的档案绑定");return value;}
    long site(String source){return id("SELECT system_id FROM data_source WHERE source_code=:d",args("d",source));}
    long source(String source){return id("SELECT id FROM data_source WHERE source_code=:d",args("d",source));}
    long version(long system){return id("SELECT id FROM system_config_version WHERE system_id=:s AND status='PUBLISHED' ORDER BY version_no DESC LIMIT 1",args("s",system));}
    long version(long system, Long publishedNumber) {
        if (publishedNumber == null) return version(system);
        return id("SELECT id FROM system_config_version WHERE system_id=:s AND status='PUBLISHED' AND version_no=:v",
                args("s",system,"v",publishedNumber));
    }
    String systemKey(String source){return jdbc.queryForObject("SELECT s.runtime_key FROM site_system s JOIN data_source d ON d.system_id=s.id WHERE d.source_code=:d",args("d",source),String.class);}
    long siteByKey(String key){return id("SELECT id FROM site_system WHERE runtime_key=:s",args("s",key));}
    long device(long system,String key){return id("SELECT id FROM power_device WHERE system_id=:s AND runtime_key=:w",args("s",system,"w",key));}
    long component(long system,String device,String key){return id("SELECT c.id FROM device_component c JOIN power_device d ON d.id=c.device_id WHERE d.system_id=:s AND d.runtime_key=:w AND c.runtime_key=:c",args("s",system,"w",device,"c",key));}
    long typedComponent(long system,String device,String kind){return id("SELECT c.id FROM device_component c JOIN power_device d ON d.id=c.device_id WHERE d.system_id=:s AND d.runtime_key=:w AND c.component_type=:k AND c.enabled=1 AND c.deleted=0 ORDER BY c.slot_no LIMIT 1",args("s",system,"w",device,"k",kind));}
    void lockSite(long system) {
        lockSiteColumn(system,"SELECT id FROM site_system WHERE id=:s FOR UPDATE");
    }

    boolean lockImportState(long system) {
        return lockSiteColumn(system,"SELECT trend_history_importing FROM site_system WHERE id=:s FOR UPDATE")!=0;
    }

    private long lockSiteColumn(long system,String sql) {
        long start=System.nanoTime();
        long result;
        try {
            result=id(sql,args("s",system));
        } catch (RuntimeException failure) {
            var transaction=TransactionSynchronizationManager.getCurrentTransactionName();
            if (lockFailures.first(Instant.now(),system+"/"+transaction,failure)) {
                Throwable cause=org.springframework.core.NestedExceptionUtils.getMostSpecificCause(failure);
                var sqlError=cause instanceof java.sql.SQLException e ? e.getErrorCode()+"/"+e.getSQLState() : "-";
                LOCK_LOG.warn("站点加锁失败 site={} waitMs={} transaction={} error={} mysqlCode/state={} localOwnerHint={}",
                        system,elapsedMs(start),transaction,failure.getClass().getSimpleName(),sqlError,localOwners.get(system));
            }
            throw failure;
        }
        long acquired=System.nanoTime();
        long wait=(acquired-start)/1_000_000;
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            // 同一事务可能反复访问同一站点。只登记第一次，结束后记录，避免持锁期间写日志。
            if (TransactionSynchronizationManager.getSynchronizations().stream()
                    .noneMatch(s->s instanceof SiteTiming timing && timing.site==system)) {
                var timing=new SiteTiming(system,wait,acquired,TransactionSynchronizationManager.getCurrentTransactionName(),
                        Thread.currentThread().getName(),localOwners);
                TransactionSynchronizationManager.registerSynchronization(timing);
                localOwners.put(system,timing);
            }
        } else if (wait>=1000) LOCK_LOG.warn("站点加锁较慢 site={} waitMs={}",system,wait);
        return result;
    }

    private static long elapsedMs(long start) { return (System.nanoTime()-start)/1_000_000; }

    // Spring stores callbacks in a set. A value-based hash would recurse through owners -> this
    // after registration, including when a suspended transaction is resumed.
    private final class SiteTiming implements TransactionSynchronization {
        private final long site,waitMs,acquired;
        private final String transaction,thread;
        private final java.util.concurrent.ConcurrentMap<Long,SiteTiming> owners;

        private SiteTiming(long site,long waitMs,long acquired,String transaction,String thread,
                           java.util.concurrent.ConcurrentMap<Long,SiteTiming> owners) {
            this.site=site;
            this.waitMs=waitMs;
            this.acquired=acquired;
            this.transaction=transaction;
            this.thread=thread;
            this.owners=owners;
        }
        @Override public String toString(){return thread+"/"+transaction+" heldMs="+elapsedMs(acquired);}
        @Override public void afterCompletion(int status) {
            owners.remove(site,this);
            long untilEnd=elapsedMs(acquired);
            if (lockFailures.active()) lockFailures.flushDue(Instant.now());
            if (waitMs>=1000 || untilEnd>=3000)
                LOCK_LOG.warn("站点事务耗时 site={} waitMs={} afterLockMs={} transaction={} completion={}",
                        site,waitMs,untilEnd,transaction,status);
        }
    }
    long runId(String key){return id("SELECT id FROM run_record WHERE record_key=:k",args("k",key));}
    void put(String table,Map<String,Object> values,String... immutable){
        // table/column names are private code constants, never request-supplied identifiers.
        var fixed=new HashSet<>(List.of(immutable));var columns=new ArrayList<>(values.keySet());
        String assignments=columns.stream().filter(k->!fixed.contains(k)&&!k.equals("id")).map(k->"`"+k+"`=VALUES(`"+k+"`)").collect(java.util.stream.Collectors.joining(","));
        if(assignments.isEmpty())assignments="id=id";
        jdbc.update("INSERT INTO "+table+" (`"+String.join("`,`",columns)+"`) VALUES ("+columns.stream().map(k->":"+k).collect(java.util.stream.Collectors.joining(","))+") ON DUPLICATE KEY UPDATE "+assignments,new MapSqlParameterSource(values));
    }
    /** 一次写入同表同列的多行数据，列名只来自内部行构造器。 */
    void putGroup(String table,List<Map<String,Object>> rows,String... immutable) {
        if (rows.isEmpty()) return;
        var columns=new ArrayList<>(rows.get(0).keySet());
        var fixed=Set.of(immutable);
        var params=new MapSqlParameterSource();
        var tuples=new StringJoiner(",");
        for (int i=0;i<rows.size();i++) {
            var row=rows.get(i);
            if (!row.keySet().equals(rows.get(0).keySet())) throw new IllegalArgumentException("同批写入列不一致");
            var tuple=new StringJoiner(",","(",")");
            for (String column:columns) {
                String name=column+"_"+i;
                tuple.add(":"+name);
                params.addValue(name,row.get(column));
            }
            tuples.add(tuple.toString());
        }
        var updates=new StringJoiner(",");
        for (String column:columns) if (!fixed.contains(column) && !"id".equals(column))
            updates.add("`"+column+"`=VALUES(`"+column+"`)");
        jdbc.update("INSERT INTO "+table+" (`"+String.join("`,`",columns)+"`) VALUES "+tuples
                +" ON DUPLICATE KEY UPDATE "+updates,params);
    }
    static Map<String,Object> row(Object... pairs){var m=new LinkedHashMap<String,Object>();for(int i=0;i<pairs.length;i+=2)m.put((String)pairs[i],pairs[i+1]);return m;}
    List<PageSystemBo> topology(){
        List<PageSystemBo> result=new ArrayList<>();
        for(var s:jdbc.queryForList("SELECT s.id,s.system_code,s.system_name,s.archive_snapshot,d.source_code FROM site_system s JOIN data_source d ON d.system_id=s.id WHERE s.deleted=0 AND d.id=(SELECT d2.id FROM data_source d2 WHERE d2.system_id=s.id AND d2.deleted=0 ORDER BY d2.enabled DESC,d2.id LIMIT 1) ORDER BY s.id",Map.of())){
            List<PageSystemBo.Winch> devices=new ArrayList<>();
            for(var d:jdbc.queryForList("SELECT id,runtime_key,device_code,device_name,slot_no FROM power_device WHERE system_id=:s AND deleted=0 AND enabled=1 ORDER BY slot_no,id",args("s",s.get("id")))){
                var sensors=jdbc.query("SELECT component_code,component_name,runtime_key,rope_key,slot_no FROM device_component WHERE device_id=:d AND component_type='TENSION_SENSOR' AND deleted=0 AND enabled=1 ORDER BY slot_no,id",args("d",d.get("id")),
                        (r,n)->new PageSystemBo.Sensor(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getInt(5)));
                devices.add(new PageSystemBo.Winch((String)d.get("device_code"),(String)d.get("device_name"),(String)d.get("runtime_key"),((Number)d.get("slot_no")).intValue(),sensors));
            }
            var allowed=new LinkedHashSet<String>();Object access=map((String)s.get("archive_snapshot")).get("allowedUsernames");
            if(access instanceof Collection<?> names)names.forEach(name->allowed.add(name.toString()));
            result.add(new PageSystemBo((String)s.get("system_code"),(String)s.get("system_name"),(String)s.get("source_code"),devices,Set.copyOf(allowed)));
        }
        return result;
    }
    Map<String,Integer> winches(String key){var values=new LinkedHashMap<String,Integer>();jdbc.query("SELECT runtime_key,slot_no FROM power_device WHERE system_id=:s AND deleted=0 ORDER BY slot_no,id",args("s",siteByKey(key)),(org.springframework.jdbc.core.RowCallbackHandler)r->values.put(r.getString(1),r.getInt(2)));return values;}
    Map<String,Object> configuration(String source){
        long system=site(source);
        var published=jdbc.queryForObject("""
                SELECT c.version_no,c.config_json,s.ordinary_log_enabled FROM system_config_version c
                JOIN site_system s ON s.id=c.system_id
                WHERE c.system_id=:s AND c.status='PUBLISHED' ORDER BY c.version_no DESC LIMIT 1
                """,args("s",system),(r,i)->new RuntimeSettingsRow(r.getLong(1),map(r.getString(2)),r.getBoolean(3)));
        var root=published.configuration();
        Object runtime=root.get("runtime");
        var result=new LinkedHashMap<String,Object>();
        if(runtime instanceof Map<?,?> settings){
            for(var entry:settings.entrySet()){
                if(!(entry.getKey() instanceof String key))throw new IllegalStateException("运行配置的字段名必须是字符串");
                result.put(key,entry.getValue());
            }
        }else result.putAll(root);
        result.remove("plcSources");
        result.remove("plcSourcePublication");
        result.remove("collectionPolicies");
        result.remove("collectionPolicyRequest");
        result.remove("forceDisplayProfiles");
        for (String key : List.of("runRetention","fieldLog")) {
            result.remove(key);
            if (root.get(key)!=null) result.put(key,root.get(key));
        }
        if(root.get(ForceSettingsStore.KEY)!=null)result.put(ForceSettingsStore.KEY,root.get(ForceSettingsStore.KEY));
        result.put("ordinaryLogEnabled",published.ordinaryLogEnabled());
        result.put(RuntimeProcessingSettingsStore.REVISION_KEY,
                RuntimeProcessingSettingsStore.revision(this,system,published.version(),root));
        return result;
    }
    private record RuntimeSettingsRow(long version, Map<String,Object> configuration, boolean ordinaryLogEnabled) { }
    void configuration(String source,Map<String,Object> value){
        long site=site(source);lockSite(site);
        var current=jdbc.queryForMap("SELECT * FROM system_config_version WHERE system_id=:s AND status='PUBLISHED' ORDER BY version_no DESC LIMIT 1",args("s",site));
        var root=map((String)current.get("config_json"));
        var runtime=new LinkedHashMap<>(value);
        runtime.remove(ForceSettingsStore.KEY);
        runtime.remove(RuntimeProcessingSettingsStore.REVISION_KEY);
        if(mapper.valueToTree(root.get("runtime")).equals(mapper.valueToTree(runtime)))return;
        root.put("runtime",runtime);
        root.remove("forceSettingsRequest");
        root.remove("travelDraftRequest");
        var now=time(Instant.now());
        long next=id("SELECT COALESCE(MAX(version_no),0)+1 FROM system_config_version WHERE system_id=:s",args("s",site));
        put("system_config_version",row("system_id",site,"version_no",next,"status","PUBLISHED","config_json",json(root),"created_by",current.get("created_by"),"created_at",now,"published_by",current.get("published_by"),"published_at",now,"change_note","运行换算配置更新，保留上一版本"));
    }
}
