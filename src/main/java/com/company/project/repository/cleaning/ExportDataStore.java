package com.company.project.repository.cleaning;
import com.company.project.domain.bo.ExportTaskBo;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Page;
import com.company.project.domain.exception.PageApiException;
import java.time.*;
import java.util.*;
import static com.company.project.repository.cleaning.SchemaJdbc.*;

/** 只关联新账号、系统的导出任务，不读取旧任务表。 */
final class ExportDataStore {
    final SchemaJdbc db;final CommandDataStore commands;
    private final ForceManagementData management;

    ExportDataStore(SchemaJdbc db,CommandDataStore commands) {
        this(db, commands, new ForceManagementData(db));
    }

    ExportDataStore(SchemaJdbc db, CommandDataStore commands, ForceManagementData management) {
        this.db = db;
        this.commands = commands;
        this.management = management;
    }

    ExportTaskBo create(ExportTaskBo task){
        long site=db.site(task.deviceId());
        // 同一系统的所有来源按唯一键顺序锁定同一条来源档案，仅覆盖建单事务。
        // 采集入库使用 site_system 行锁，读取来源档案时不需要这把排队锁。
        db.id("SELECT id FROM data_source WHERE system_id=:s ORDER BY source_code LIMIT 1 FOR UPDATE",args("s",site));
        long owner=db.id("SELECT id FROM user_account WHERE username=:u AND deleted=0 AND enabled=1 FOR UPDATE",args("u",task.operatorId()));
        String hash=commands.hash(List.of(task.exportType(),task.unit(),task.filters()));var p=args("s",site,"owner",owner,"request",task.requestId());
        var old=db.jdbc.queryForList("SELECT request_hash,runtime_snapshot FROM export_task WHERE system_id=:s AND creator_user_id=:owner AND request_id=:request",p);
        boolean managementType = ExportTaskBo.isForceManagementType(task.exportType());
        if (!old.isEmpty()) {
            if (!hash.equals(old.get(0).get("request_hash"))) {
                if (managementType) throw new PageApiException(409, "REQUEST_ID_CONFLICT", "导出请求号已用于其他条件");
                throw new IllegalArgumentException("导出请求号已用于其他条件");
            }
            return db.read((String)old.get(0).get("runtime_snapshot"),ExportTaskBo.class);
        }
        String content = task.exportContent();
        if (managementType) {
            var selection = task.filters();
            var filter = management.validateRange(task.deviceId(), selection.startTime(), selection.endTime(),
                    selection.deviceId(), selection.sourceKey(), "DEVICE_FORCE_TOTALS".equals(task.exportType()));
            content = management.exportLabel(task.deviceId(), filter, "DEVICE_FORCE_TOTALS".equals(task.exportType()));
        }
        if(db.id("SELECT COUNT(*) FROM export_task WHERE creator_user_id=:owner AND deleted=0 AND status IN ('QUEUED','RUNNING')",p)>0)throw new PageApiException(429,"EXPORT_USER_BUSY","当前账号已有未完成的导出任务");
        if(db.id("SELECT COUNT(*) FROM export_task WHERE system_id=:s AND deleted=0 AND status IN ('QUEUED','RUNNING')",p)>=32)throw new PageApiException(429,"EXPORT_QUEUE_FULL","导出队列已满");
        var saved=task.toBuilder().systemId(db.systemKey(task.deviceId())).creatorUserId(owner).exportContent(content).build();
        db.put("export_task",row("task_code",task.taskCode(),"request_id",task.requestId(),"request_hash",hash,"creator_user_id",owner,"system_id",site,"export_type",task.exportType(),"status","QUEUED","phase","QUEUED","runtime_snapshot",db.json(saved),"created_at",time(saved.createdAt()),"updated_at",time(Instant.now())));return saved;
    }
    private String from(){return " FROM export_task e JOIN data_source d ON d.system_id=e.system_id JOIN user_account u ON u.id=e.creator_user_id WHERE e.deleted=0 AND d.source_code=:d AND u.username=:u AND u.deleted=0 AND u.enabled=1";}
    Page<ExportTaskBo> list(String source,String user,String type,String state,int offset,int limit){String where=from()+(type==null?"":" AND e.export_type=:type")+(state==null?"":" AND e.status=:state");var p=args("d",source,"u",user,"type",type,"state",state,"offset",offset,"limit",limit);return new Page<>(db.list("SELECT e.runtime_snapshot"+where+" ORDER BY e.created_at DESC,e.id DESC LIMIT :limit OFFSET :offset",p,ExportTaskBo.class),db.id("SELECT COUNT(*)"+where,p));}
    Page<ExportTaskBo> listForTypes(String source, String user, List<String> types, String state, int offset, int limit) {
        if (types.isEmpty()) return new Page<>(List.of(), 0);
        String where = from() + " AND e.export_type IN (:types)" + (state == null ? "" : " AND e.status=:state");
        var p = args("d", source, "u", user, "types", types, "state", state, "offset", offset, "limit", limit);
        return new Page<>(db.list("SELECT e.runtime_snapshot" + where
                + " ORDER BY e.created_at DESC,e.id DESC LIMIT :limit OFFSET :offset", p, ExportTaskBo.class),
                db.id("SELECT COUNT(*)" + where, p));
    }
    Optional<ExportTaskBo> get(String source,String user,String code){return db.one("SELECT e.runtime_snapshot"+from()+" AND e.task_code=:code",args("d",source,"u",user,"code",code),ExportTaskBo.class);}
    Optional<ExportTaskBo> claim(String store){var list=db.list("SELECT runtime_snapshot FROM export_task WHERE deleted=0 AND status='QUEUED' ORDER BY CASE WHEN phase='WAITING_STATISTICS' THEN 1 ELSE 0 END,created_at,id LIMIT 1 FOR UPDATE SKIP LOCKED",args(),ExportTaskBo.class);if(list.isEmpty())return Optional.empty();var task=list.get(0).toBuilder().state("RUNNING").phase("PREPARING").startedAt(Instant.now()).storeId(store).build();update(task);return Optional.of(task);}
    void update(ExportTaskBo task){db.jdbc.update("UPDATE export_task SET status=:state,phase=:phase,store_id=:store,runtime_snapshot=:payload,updated_at=:at WHERE task_code=:code",args("state",task.state(),"phase",task.phase(),"store",task.storeId(),"payload",db.json(task),"at",time(Instant.now()),"code",task.taskCode()));}
    void retryResult(ExportTaskBo result) {
        var current=db.one("""
                SELECT runtime_snapshot FROM export_task
                WHERE task_code=:code AND store_id=:store AND status='RUNNING' AND deleted=0 FOR UPDATE
                """,args("code",result.taskCode(),"store",result.storeId()),ExportTaskBo.class);
        // 事务已经提交、任务已取消或其他实例接管时，不允许再次覆盖状态。
        if (current.isPresent() && Objects.equals(current.get().startedAt(),result.startedAt())) update(result);
    }
    void recover(String store,Instant at){for(var task:db.list("SELECT runtime_snapshot FROM export_task WHERE status='RUNNING' AND store_id=:s",args("s",store),ExportTaskBo.class))update(task.toBuilder().state("FAILED").phase("FAILED").finishedAt(at).files(List.of()).errorCode("BACKEND_RESTART").errorMessage("后台重启，未发布文件，请重新导出").build());}
}
