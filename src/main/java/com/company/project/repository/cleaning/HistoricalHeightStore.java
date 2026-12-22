package com.company.project.repository.cleaning;

import com.company.project.config.PlcAccessProperties.Device;
import com.company.project.config.PlcAccessProperties;
import com.company.project.domain.bo.plc.PlcCollectionPolicy;
import com.company.project.domain.bo.plc.PlcReadGroup;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Run;
import com.company.project.domain.bo.telemetry.RunHistoryBo.SavedFrame;
import com.company.project.repository.cleaning.HistoricalHeightBackfill.Scope;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;

import static com.company.project.repository.cleaning.SchemaJdbc.*;

/** 回算清单、同轮事务和前后像回退。SQL 字段名固定在本类。 */
final class HistoricalHeightStore {
    private static final int FORMAT = 1;
    private static final String SAMPLE = "component_sample";
    private static final String TOTAL = "device_force_total";
    private static final String RUN = "run_record";
    private static final String HEIGHT = "run_height_summary";
    private static final String METRIC = "run_metric_summary";
    private static final Set<String> SAMPLE_FIELDS = Set.of("actual_value", "display_value", "context_height_m",
            "selection_mask", "selected_height_m", "selection_reason", "force_no", "segment_id", "batch_snapshot","detail_height_m");
    private static final Set<String> RUN_FIELDS = Set.of("runtime_snapshot", "run_evidence", "curve_reference",
            "height_snapshot");
    private static final LocalDate PROTECTED_FIRST = LocalDate.of(2026, 11, 6);
    private static final LocalDate PROTECTED_END = LocalDate.of(2026, 11, 11);
    private final SchemaJdbc db;
    private final TransactionTemplate transactions;
    private final RunDataStore runs;
    RunDataStore runs() { return runs; }

    record Database(String name,String serverUuid) {}
    record Mapping(Device device,Instant publishedAt) {}
    private record SourceIdentity(String sourceCode,String systemCode) {}
    record Target(Database database,String sourceCode,Mapping old,Mapping corrected,Map<Integer,String> winches) {}
    record Key(Long runId,String sourceSession,Long sequence) {}
    record Row(long id, Map<String,String> fields) {
        String get(String field) { return fields.get(field); }
        boolean is(String field,String value) { return value.equals(get(field)); }
    }
    record State(List<Row> runs,List<Row> samples,List<Row> totals,List<Row> heights,List<Row> metrics,List<Row> references,
                 List<Row> representatives) {
        State { representatives=representatives==null?List.of():List.copyOf(representatives); }
    }
    record Change(long id,Map<String,String> values) {}
    record Unit(Key key,String recordKey,String runCode,String reason,Set<LocalDate> days,State before,
                List<HistoricalHeightPlanning.Finding> findings,List<Change> sampleChanges,List<Change> totalChanges) {}
    record Report(int format,String batchId,Instant generatedAt,Scope scope,Database database,String calibrationDigest,
                  List<Unit> units,Map<String,Long> unitReasons,Map<String,Long> frameDecisions,
                  long plannedCorrectedFrames,long plannedSampleRows,long plannedTotalRows) {}
    private record DecisionKey(String session,long sequence,String decision) {}
    record Receipt(String reportSha,Key key,boolean rollback,State after) {}
    private record Outcome(String message,Receipt receipt) {}

    final HistoricalCalculations rules;

    HistoricalHeightStore(SchemaJdbc db,TransactionTemplate transactions,HistoricalCalculations rules) {
        this.rules=rules;
        this.db=db;
        this.transactions=transactions;
        runs=new RunDataStore(db);
    }

    Map<String,Object> draft(Scope scope) {
        var target=target(scope,false);
        var configurations=new PlcPublishedConfigurationStore(db.jdbc,db.mapper,null);
        var current=configurations.current(configurations.source(scope.systemId(),scope.sourceId()));
        if (current.definition()==null||!Objects.equals(current.definition().device().getConfigurationVersion(),scope.oldMappingVersion()))
            throw new IllegalArgumentException("该柜当前点表已经变化，请根据最新映射另行核对标定");
        var old=current.definition().device();
        var calibration=HistoricalHeightEvidence.Calibration.fromDevice(old);
        if (scope.rule()==HistoricalHeightEvidence.Rule.VERIFIED_LOWEST_100) {
            if (!scope.slots().equals(HistoricalHeightEvidence.CONFIRMED_LOWEST.keySet())
                    || !HistoricalHeightEvidence.matchesVerifiedLowest(calibration,false)
                    && !HistoricalHeightEvidence.matchesVerifiedLowest(calibration,true))
                throw new IllegalArgumentException("当前点表与核准的新旧四台标定均不一致");
            old.setVerifiedLowestEncoderCounts(new TreeMap<>(HistoricalHeightEvidence.CONFIRMED_LOWEST));
            var policy = directSpeedPoints(old,current.definition().policy(),target.winches());
            return row("expectedVersion",current.version(),"note","14号方案确认四台最低位标定与D85至D88只读速度",
                    "definition",new PlcPublishedConfigurationStore.Definition(old,policy));
        }
        var affected=new TreeSet<>(calibration.referenceCounts().keySet());
        affected.removeIf(slot->calibration.verifiedLowestCounts().containsKey(slot)
                &&calibration.verifiedLowestCounts().get(slot).signum()!=0);
        if (!affected.equals(scope.slots())||!HistoricalHeightPlanning.matchesOldReference(calibration,affected))
            throw new IllegalArgumentException("所选旧点表和设备槽位无法证明使用本次 1.20 米参考标定");
        old.setEncoderReferenceHeight(new java.math.BigDecimal("1.00"));
        return row("expectedVersion",current.version(),"note","同一编码器参考点由 1.20 米校正为 1.00 米",
                "definition",new PlcPublishedConfigurationStore.Definition(old,current.definition().policy()));
    }

    static PlcCollectionPolicy directSpeedPoints(Device device,PlcCollectionPolicy original,Map<Integer,String> winches) {
        original=original.bind(device);
        var points=new ArrayList<>(device.getPoints());
        var ids=new LinkedHashSet<>(original.group(PlcReadGroup.HEIGHT_SPEED).pointIds());
        if (!original.group(PlcReadGroup.HEIGHT_SPEED).enabled()) throw new IllegalArgumentException("高度与速度采集组已停用");
        for (int slot : new TreeSet<>(HistoricalHeightEvidence.CONFIRMED_LOWEST.keySet())) {
            int address=84+slot;
            var existing=points.stream().filter(p->
                    p.getAddress()!=null && p.getFunctionCode()==3 && p.getAddress()<=address
                    && p.getAddress()+(p.getDataType()==null?1:p.getDataType().words())>address
                    || ("winchSpeed-"+slot).equals(p.getId())
                    || p.getIndex()==slot && "winchSpeed".equals(p.getField())).toList();
            if (!existing.isEmpty()) {
                var point=existing.get(0);
                if (existing.size()!=1 || !point.isEnabled() || point.getIndex()!=slot
                        || !Objects.equals(point.getAddress(),address) || !"winchSpeed".equals(point.getField())
                        || !winches.get(slot).equals(point.getWinchId()) || point.getFunctionCode()!=3
                        || point.getDataType()!=PlcAccessProperties.DataType.INT16 || !"m/min".equals(point.getUnit())
                        || point.getReadGroupKey()!=PlcReadGroup.HEIGHT_SPEED
                        || point.getScale().compareTo(java.math.BigDecimal.ONE)!=0 || point.getOffset().signum()!=0)
                    throw new IllegalArgumentException("速度点D"+address+"与现有点位或读组冲突");
                ids.add(point.getId());
                continue;
            }
            var point=new PlcAccessProperties.Point();
            point.setId("winchSpeed-"+slot);
            point.setSymbol("D"+address);
            point.setField("winchSpeed");
            point.setReadGroupKey(PlcReadGroup.HEIGHT_SPEED);
            point.setIndex(slot);
            point.setEnabled(true);
            point.setAddress(address);
            point.setFunctionCode(3);
            point.setDataType(PlcAccessProperties.DataType.INT16);
            point.setUnit("m/min");
            point.setRawUnit("m/min");
            point.setWinchId(winches.get(slot));
            points.add(point);
            ids.add(point.getId());
        }
        device.setPoints(points);
        return new PlcCollectionPolicy(original.runtimeIntervalMs(),original.alarmIntervalMs(),original.controlIdleIntervalMs(),
                original.controlVerifyIntervalMs(),original.requestTimeoutMs(),original.groups().stream().map(group ->
                    group.groupKey()!=PlcReadGroup.HEIGHT_SPEED?group:new PlcCollectionPolicy.GroupConfig(
                            group.groupKey(),group.category(),true,group.intervalMs(),List.copyOf(ids))).toList()).bind(device);
    }

    Report plan(Scope scope) {
        var target=target(scope,true);
        var planning=new HistoricalHeightPlanning(db,scope,target,rules.compression());
        var units=new ArrayList<Unit>();
        for (var key:keys(scope)) {
            var before=read(scope,key,false);
            units.add(planning.plan(key,before));
        }
        var unitReasons=new TreeMap<String,Long>();
        var frameDecisions=new TreeMap<String,Long>();
        long plannedCorrectedFrames=0;
        for (var unit:units) {
            unitReasons.merge(unit.reason(),1L,Long::sum);
            var byDecision=new HashSet<DecisionKey>();
            var correctedFrames=new HashSet<DecisionKey>();
            for (var item:unit.findings()) {
                if (byDecision.add(new DecisionKey(item.session(),item.sequence(),item.decision())))
                    frameDecisions.merge(item.decision(),1L,Long::sum);
                if ("READY".equals(unit.reason()) && ("CORRECTED_FROM_RAW".equals(item.decision())
                        || "CORRECTED_FROM_STORED".equals(item.decision())))
                    correctedFrames.add(new DecisionKey(item.session(),item.sequence(),"READY"));
            }
            plannedCorrectedFrames+=correctedFrames.size();
        }
        return new Report(FORMAT,UUID.randomUUID().toString(),Instant.now(),scope,target.database(),digest(target),
                List.copyOf(units),unitReasons,frameDecisions,plannedCorrectedFrames,
                units.stream().mapToLong(unit->unit.sampleChanges().size()).sum(),
                units.stream().mapToLong(unit->unit.totalChanges().size()).sum());
    }

    void execute(Report report,Path reportPath,String sha,boolean rollback) {
        if (report.format()!=FORMAT || !report.database().equals(database()))
            throw new IllegalArgumentException("清单格式或数据库实例与回算目标不符");
        if (db.id("""
                SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
                AND table_name='period_run_summary' AND column_name='actual_height_rebuild_pending'
                """,args())!=1) throw new IllegalStateException("请先在核准的库版本应用历史高度周期重算迁移");
        Path receipts=HistoricalHeightFiles.receipts(reportPath);
        try { Files.createDirectories(receipts); }
        catch (IOException failure) { throw new UncheckedIOException(failure); }
        for (var unit:report.units()) {
            if (!"READY".equals(unit.reason())) continue;
            var outcome=transactions.execute(status -> {
                db.lockSite(report.scope().systemId());
                if (db.id("SELECT trend_history_importing FROM site_system WHERE id=:site",
                        args("site",report.scope().systemId()))!=0)
                    throw new IllegalStateException("当前系统正在导入历史数据，高度回算已暂停");
                if (!report.calibrationDigest().equals(digest(target(report.scope(),true))))
                    throw new IllegalStateException("已发布点表或设备绑定变更，回算已暂停");
                var current=read(report.scope(),unit.key(),true);
                var prior=new ArrayList<>(databaseReceipts(sha,unit.key()));
                if (prior.isEmpty() && report.scope().rule()==HistoricalHeightEvidence.Rule.REFERENCE_120_TO_100)
                    prior.addAll(priorReceipts(receipts,sha,unit.key()));
                String currentHash=HistoricalHeightFiles.digest(db.mapper,current);
                String beforeHash=HistoricalHeightFiles.digest(db.mapper,unit.before());
                if (rollback && currentHash.equals(beforeHash)) return new Outcome("无需回退",null);
                var match=prior.stream().filter(r->HistoricalHeightFiles.digest(db.mapper,r.after()).equals(currentHash)).findFirst();
                if (match.isPresent()) {
                    if (rollback==match.get().rollback()) return new Outcome("已完成",match.get());
                    if (!rollback) throw new IllegalStateException("该批已回退。重新生成差异清单后才能再应用");
                }
                if (rollback) {
                    if (match.isEmpty()) throw new IllegalStateException("当前后像与本批回执不符，暂停回退 " + unit.key());
                    restore(unit,match.get().after());
                } else {
                    if (!currentHash.equals(beforeHash)) throw new IllegalStateException("当前前像与差异清单不符，暂停回算 " + unit.key());
                    apply(report.scope(),unit);
                }
                if (unit.key().runId()!=null)
                    new SummaryDataStore(db,runs).markHistoricalHeightDays(report.scope().systemId(),unit.days());
                var after=read(report.scope(),unit.key(),true);
                var receipt=new Receipt(sha,unit.key(),rollback,after);
                insertHeightReceipt(report.scope(),receipt);
                return new Outcome(rollback?"已回退":"已应用",receipt);
            });
            if (outcome.receipt()!=null) HistoricalHeightFiles.write(receipts.resolve(
                    receiptPrefix(unit.key())+UUID.randomUUID()+".json"),db.mapper,outcome.receipt());
            System.out.println(outcome.message()+" "+unit.key());
        }
    }

    private static String receiptCode(String sha,Key key,boolean rollback) {
        var identity=sha+"/"+key.runId()+"/"+key.sourceSession()+"/"+key.sequence()+"/"+rollback;
        return "HHT-"+UUID.nameUUIDFromBytes(identity.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private List<Receipt> databaseReceipts(String sha,Key key) {
        return db.jdbc.query("""
                SELECT after_value FROM operation_record
                WHERE operation_code IN (:apply,:rollback) AND operation_type='HISTORICAL_HEIGHT_REPAIR'
                """,args("apply",receiptCode(sha,key,false),"rollback",receiptCode(sha,key,true)),
                (r,n)->db.read(r.getString(1),Receipt.class));
    }

    private void insertHeightReceipt(Scope scope,Receipt receipt) {
        insertRepairAudit(db,scope,receiptCode(receipt.reportSha(),receipt.key(),receipt.rollback()),
                "HISTORICAL_HEIGHT_REPAIR",receipt.reportSha(),receipt.rollback(),
                receipt.key().runId(),receipt);
    }

    static void insertRepairAudit(SchemaJdbc db,Scope scope,String code,String type,String sha,boolean rollback,
                                  Long run,Object receipt) {
        db.jdbc.update("""
                INSERT INTO operation_record(operation_code,system_id,source_id,origin,operation_type,target_type,
                  target_id,requested_value,after_value,requested_at,confirmed_at,status,execution_state,
                  result_code,updated_at)
                VALUES(:code,:system,:source,'ADMIN',:type,:target,:id,:request,:receipt,UTC_TIMESTAMP(3),
                  UTC_TIMESTAMP(3),'CONFIRMED','NOT_APPLICABLE',:result,UTC_TIMESTAMP(3))
                """,args("code",code,"system",scope.systemId(),"source",scope.sourceId(),"type",type,
                "target",run==null?"SOURCE":"RUN","id",run==null?scope.sourceId():run,
                "request",db.json(row("planSha256",sha,"rollback",rollback)),"receipt",db.json(receipt),
                "result",rollback?"ROLLED_BACK":"APPLIED"));
    }

    private void apply(Scope scope,Unit unit) {
        unit.sampleChanges().forEach(change->update(SAMPLE,change.id(),change.values(),SAMPLE_FIELDS));
        unit.totalChanges().forEach(change->update(TOTAL,change.id(),change.values(),Set.of("height_m")));
        if (unit.key().runId()==null) return;
        long runId=unit.key().runId();
        var run=db.read(unit.before().runs().get(0).get("runtime_snapshot"),Run.class);
        var originals=new ArrayList<SavedFrame>();
        var rebuilt=new ArrayList<SavedFrame>();
        var changesById=new HashMap<Long,Change>();
        unit.sampleChanges().forEach(change->changesById.put(change.id(),change));
        for (var original:unit.before().samples()) {
            String json=original.get("batch_snapshot");
            if (json==null) continue;
            originals.add(db.read(json,SavedFrame.class));
            var change=changesById.get(original.id());
            String updated=change==null?null:change.values().get("batch_snapshot");
            rebuilt.add(updated==null?originals.get(originals.size()-1):db.read(updated,SavedFrame.class));
        }
        if (scope.rule()==HistoricalHeightEvidence.Rule.VERIFIED_LOWEST_100) {
            db.jdbc.update("DELETE FROM run_force_representative WHERE run_id=:id",args("id",runId));
            runs.saveRepresentatives(run);
        }
        new HistoricalHeightRunSummaries(db,runs,rules.summaries()).repair(scope.systemId(),runId,run,originals,rebuilt);
    }

    private void restore(Unit unit,State after) {
        restoreRows(SAMPLE,unit.before().samples(),after.samples(),SAMPLE_FIELDS);
        restoreRows(TOTAL,unit.before().totals(),after.totals(),Set.of("height_m"));
        if (unit.key().runId()==null) return;
        restoreRows(RUN,unit.before().runs(),after.runs(),RUN_FIELDS);
        restoreSummaries(HEIGHT,unit.before().heights(),after.heights());
        restoreSummaries(METRIC,unit.before().metrics(),after.metrics());
        if (!unit.before().representatives().equals(after.representatives())) {
            db.jdbc.update("DELETE FROM run_force_representative WHERE run_id=:id",args("id",unit.key().runId()));
            for (var original:unit.before().representatives()) {
                db.jdbc.update("""
                        INSERT INTO run_force_representative(run_id,device_id,component_id,representative_height_m,
                            source_sample_id,actual_height_m,display_kg,speed_mpm,sampled_at)
                        VALUES(:run_id,:device_id,:component_id,:representative_height_m,:sample,
                            :actual_height_m,:display_kg,:speed_mpm,:sampled_at)
                        """,new MapSqlParameterSource(original.fields()).addValue("sample",original.id()));
            }
        }
        db.jdbc.update("UPDATE run_record SET summary_version=summary_version+1 WHERE id=:id",args("id",unit.key().runId()));
    }

    void restoreRows(String table,List<Row> before,List<Row> after,Set<String> fields) {
        var oldById=index(before);
        for (var current:after) {
            var original=oldById.get(current.id());
            if (original==null) throw new IllegalStateException("回退发现未登记的行");
            var values=new TreeMap<String,String>();
            for (String field:fields) if (!Objects.equals(original.get(field),current.get(field))) values.put(field,original.get(field));
            if (!values.isEmpty()) update(table,current.id(),values,fields);
        }
    }

    private void restoreSummaries(String table,List<Row> before,List<Row> after) {
        var oldById=index(before);
        var newById=index(after);
        for (var current:after) if (!current.equals(oldById.get(current.id())))
            db.jdbc.update("DELETE FROM " + table + " WHERE id=:id",args("id",current.id()));
        for (var original:before) if (!original.equals(newById.get(original.id()))) {
            var fields=new TreeMap<String,Object>(original.fields());
            fields.put("id",original.id());
            if (fields.keySet().stream().anyMatch(name->!name.matches("[a-z_][a-z0-9_]*")))
                throw new IllegalStateException("无法恢复汇总中的未知字段");
            String columns=fields.keySet().stream().map(name->"`"+name+"`")
                    .collect(java.util.stream.Collectors.joining(","));
            String bindings=fields.keySet().stream().map(name->":"+name)
                    .collect(java.util.stream.Collectors.joining(","));
            db.jdbc.update("INSERT INTO "+table+" ("+columns+") VALUES ("+bindings+")",
                    new MapSqlParameterSource(fields));
        }
    }

    private static Map<Long,Row> index(List<Row> rows) {
        var result=new HashMap<Long,Row>();
        rows.forEach(row->result.put(row.id(),row));
        return result;
    }

    private void update(String table,long id,Map<String,String> values,Set<String> fields) {
        if (values.isEmpty() || !fields.containsAll(values.keySet()))
            throw new IllegalStateException("回算清单包含不允许修改的字段");
        var params=new MapSqlParameterSource(new TreeMap<>(values)).addValue("id",id);
        String set=params.getValues().keySet().stream().filter(key->!"id".equals(key))
                .map(key->key+"=:"+key).collect(java.util.stream.Collectors.joining(","));
        db.jdbc.update("UPDATE "+table+" SET "+set+" WHERE id=:id",params);
    }

    State read(Scope scope,Key key,boolean lock) {
        var p=sourceArgs(scope).addValue("run",key.runId()).addValue("session",key.sourceSession()).addValue("seq",key.sequence());
        String tail=" ORDER BY t.id" + (lock?" FOR UPDATE":"");
        String source=" t.system_id=:system AND t.source_id=:source";
        String keyMatch=key.runId()==null
                ? " AND t.run_id IS NULL AND t.source_session=:session AND t.sample_seq=:seq"
                : " AND t.run_id=:run";
        if (key.runId()==null)
            return new State(List.of(),rows("SELECT t.* FROM "+SAMPLE+" t WHERE "+source+keyMatch+tail,p),
                    rows("SELECT t.* FROM "+TOTAL+" t WHERE "+source+keyMatch+tail,p),List.of(),List.of(),List.of(),List.of());
        var selected=rows("SELECT t.* FROM "+SAMPLE+" t WHERE t.run_id=:run"+tail,p);
        var totals=rows("""
                SELECT t.* FROM device_force_total t WHERE t.system_id=:system AND t.source_id=:source
                  AND (t.run_id=:run OR EXISTS (
                    SELECT 1 FROM component_sample p WHERE p.run_id=:run AND p.system_id=t.system_id
                    AND p.source_id=t.source_id AND p.source_session=t.source_session AND p.sample_seq=t.sample_seq
                    AND p.device_id=t.device_id AND p.sample_origin='MEASURED'))
                """+tail,p);
        var references=rows("""
                SELECT t.* FROM component_sample t
                WHERE t.system_id=:system AND t.sample_origin='REFERENCE'
                  AND JSON_UNQUOTE(JSON_EXTRACT(t.origin_snapshot,'$.runId'))=CAST(:run AS CHAR)
                """+tail,p);
        var representatives = scope.rule()==HistoricalHeightEvidence.Rule.VERIFIED_LOWEST_100 ? rows("""
                SELECT t.source_sample_id AS id,t.run_id,t.device_id,t.component_id,t.representative_height_m,
                       t.actual_height_m,t.display_kg,t.speed_mpm,t.sampled_at
                FROM run_force_representative t WHERE t.run_id=:run ORDER BY t.source_sample_id
                """+(lock?" FOR UPDATE":""),p):List.<Row>of();
        return new State(rows("SELECT t.* FROM "+RUN+" t WHERE t.id=:run AND "+source+tail,p),selected,totals,
                rows("SELECT t.* FROM "+HEIGHT+" t WHERE t.run_id=:run"+tail,p),
                rows("SELECT t.* FROM "+METRIC+" t WHERE t.run_id=:run"+tail,p),references,representatives);
    }

    List<Row> rows(String sql,MapSqlParameterSource p) {
        return db.jdbc.query(sql,p,(rs,i)-> {
            var fields=new TreeMap<String,String>();
            var meta=rs.getMetaData();
            for (int column=1;column<=meta.getColumnCount();column++) {
                String name=meta.getColumnLabel(column);
                if (!"id".equals(name)) fields.put(name,rs.getString(column));
            }
            return new Row(rs.getLong("id"),fields);
        });
    }

    private List<Key> keys(Scope scope) {
        var p=sourceArgs(scope).addValue("from",time(scope.from())).addValue("to",time(scope.to()));
        return db.jdbc.query("""
                SELECT DISTINCT run_id,IF(run_id IS NULL,source_session,NULL) AS session_key,
                                IF(run_id IS NULL,sample_seq,NULL) AS sequence_key
                FROM component_sample
                WHERE system_id=:system AND source_id=:source AND sampled_at>=:from AND sampled_at<:to
                  AND sample_origin='MEASURED'
                ORDER BY run_id,session_key,sequence_key
                """,p,(rs,i)->new Key(rs.getObject("run_id",Long.class),rs.getString("session_key"),
                rs.getObject("sequence_key",Long.class)));
    }

    static boolean protectedDate(LocalDate day) { return !day.isBefore(PROTECTED_FIRST)&&day.isBefore(PROTECTED_END); }

    Target target(Scope scope,boolean requireNew) {
        var display=database();
        if (!scope.database().equals(display.name())) throw new IllegalArgumentException("数据库名与回算范围不符");
        var identity=db.jdbc.queryForObject("""
                SELECT d.source_code,s.system_code FROM data_source d JOIN site_system s ON s.id=d.system_id
                WHERE d.id=:source AND d.system_id=:system AND d.deleted=0 AND s.deleted=0 AND d.protocol='MODBUS_TCP'
                """,sourceArgs(scope),(row,index)->new SourceIdentity(row.getString(1),row.getString(2)));
        var code=identity.sourceCode();
        if (scope.rule()==HistoricalHeightEvidence.Rule.VERIFIED_LOWEST_100
                && (!"plc-001".equals(code) || !"ZQJ-01".equals(identity.systemCode())
                    || !scope.slots().equals(HistoricalHeightEvidence.CONFIRMED_LOWEST.keySet())))
            throw new IllegalArgumentException("四台最低位回算仅适用于核准的 ZQJ-01 / plc-001 全部四个槽位");
        var old=mapping(scope,code,scope.oldMappingVersion());
        Mapping corrected=null;
        if (requireNew) {
            if (scope.targetMappingVersion()==null) throw new IllegalArgumentException("回算需要已发布的目标点表版本");
            corrected=mapping(scope,code,scope.targetMappingVersion());
            if (scope.to().isAfter(corrected.publishedAt()))
                throw new IllegalArgumentException("历史区间的结束时刻不得晚于目标版本发布时刻");
        }
        var winches=new TreeMap<Integer,String>();
        db.jdbc.query("""
                SELECT slot_no,runtime_key FROM power_device WHERE system_id=:system AND deleted=0 AND runtime_key IS NOT NULL
                """,sourceArgs(scope),(org.springframework.jdbc.core.RowCallbackHandler) row->winches.put(row.getInt(1),row.getString(2)));
        if (!winches.keySet().containsAll(scope.slots()))
            throw new IllegalArgumentException("所选动力槽位没有可核对的稳定设备身份");
        return new Target(display,code,old,corrected,winches);
    }

    private Mapping mapping(Scope scope,String code,long version) {
        return db.jdbc.queryForObject("""
                SELECT config_json,published_at FROM system_config_version
                WHERE system_id=:system AND version_no=:version AND status='PUBLISHED'
                """,sourceArgs(scope).addValue("version",version),(rs,i)-> {
            var config=db.map(rs.getString(1));
            if (!(config.get("plcSources") instanceof Map<?,?> sources)||sources.get(Long.toString(scope.sourceId()))==null)
                throw new IllegalArgumentException("指定版本没有可核对的柜点表 " + version);
            var device=db.mapper.convertValue(sources.get(Long.toString(scope.sourceId())),Device.class);
            if (!code.equals(device.getId())||!Objects.equals(device.getConfigurationVersion(),version))
                throw new IllegalArgumentException("柜点表身份或映射版本不符 " + version);
            return new Mapping(device,instant(rs.getObject(2,java.time.LocalDateTime.class)));
        });
    }

    Database database() {
        return db.jdbc.queryForObject("SELECT DATABASE(),@@server_uuid",args(),(rs,i)->new Database(rs.getString(1),rs.getString(2)));
    }

    String digest(Target target) { return HistoricalHeightFiles.digest(db.mapper,target); }

    private static MapSqlParameterSource sourceArgs(Scope scope) { return args("system",scope.systemId(),"source",scope.sourceId()); }

    private static String receiptPrefix(Key key) {
        return key.runId()!=null?"run-"+key.runId()+"-":"sample-"+Integer.toUnsignedString(key.sourceSession().hashCode())
                +"-"+key.sequence()+"-";
    }

    private List<Receipt> priorReceipts(Path path,String sha,Key key) {
        try (var files=Files.newDirectoryStream(path,receiptPrefix(key)+"*.json")) {
            var matches=new ArrayList<Receipt>();
            for (var file:files) {
                var receipt=HistoricalHeightFiles.read(file,db.mapper,Receipt.class,null);
                if (sha.equals(receipt.reportSha())&&key.equals(receipt.key())) matches.add(receipt);
            }
            return matches;
        } catch (IOException failure) { throw new UncheckedIOException(failure); }
    }
}
