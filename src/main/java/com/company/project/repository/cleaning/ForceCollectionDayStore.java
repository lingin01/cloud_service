package com.company.project.repository.cleaning;

import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.*;
import java.util.*;
import static com.company.project.repository.cleaning.SchemaJdbc.*;

/** 日期与业务写入同事务提交；同一事务按系统／采集日去重，禁止在首屏扫描全期样本。 */
final class ForceCollectionDayStore {
    private final SchemaJdbc db;
    ForceCollectionDayStore(SchemaJdbc db) { this.db=db; }
    static String kind(boolean totals) { return totals ? "DEVICE_FORCE_TOTALS" : "FORCE_READINGS"; }
    private record TransactionKey(Object dataSource) { }
    private record Change(long system,LocalDate day) implements Comparable<Change> {
        @Override public int compareTo(Change other) {
            int site=Long.compare(system,other.system); return site!=0?site:day.compareTo(other.day);
        }
    }

    void changed(long system,Collection<LocalDate> days) {
        if (days.isEmpty()) return;
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.isSynchronizationActive()) {
            // 手动工具必须自行持有系统锁及写入事务；无事务调用仅用于明确的维护／测试。
            refresh(system,days);
            return;
        }
        var key=new TransactionKey(db.jdbc.getJdbcTemplate().getDataSource());
        @SuppressWarnings("unchecked")
        var pending=(SortedSet<Change>)TransactionSynchronizationManager.getResource(key);
        if (pending==null) {
            pending=new TreeSet<>();
            var changes=pending;
            TransactionSynchronizationManager.bindResource(key,changes);
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void suspend() { TransactionSynchronizationManager.unbindResourceIfPossible(key); }
                @Override public void resume() { TransactionSynchronizationManager.bindResource(key,changes); }
                @Override public void beforeCommit(boolean readOnly) {
                    if (readOnly) throw new IllegalStateException("只读事务不能登记采集日期");
                    for (var change:changes) refresh(change.system(),List.of(change.day()));
                }
                @Override public void afterCompletion(int status) {
                    TransactionSynchronizationManager.unbindResourceIfPossible(key);
                }
            });
        }
        for (var day:days) pending.add(new Change(system,day));
    }

    void frameChanged(long system,Instant... times) {
        var days=new TreeSet<LocalDate>();
        for (var at:times) if (at!=null) {
            days.add(at.atZone(BUSINESS_ZONE).toLocalDate());
            // DATETIME(3) 可把零点前不足一毫秒的输入舍入到次日；最终按存储行的存在性决定登记。
            days.add(at.plusMillis(1).atZone(BUSINESS_ZONE).toLocalDate());
        }
        changed(system,days);
    }

    Set<LocalDate> runDays(long system,long run) {
        var days=new TreeSet<LocalDate>();
        for (String table:List.of("component_sample","device_force_total"))
            db.jdbc.query("SELECT sampled_at FROM "+table+" WHERE system_id=:system AND run_id=:run FOR UPDATE",
                    args("system",system,"run",run),(org.springframework.jdbc.core.RowCallbackHandler)r ->
                        days.add(instant(r.getObject(1,LocalDateTime.class)).atZone(BUSINESS_ZONE).toLocalDate()));
        return days;
    }
    void runChanged(long system,long run) { changed(system,runDays(system,run)); }

    void refresh(long system,Collection<LocalDate> days) {
        for (LocalDate day:new TreeSet<>(days)) for (boolean totals:new boolean[]{false,true}) {
            var p=args("system",system,"kind",kind(totals),"day",day,
                    "from",time(day.atStartOfDay(BUSINESS_ZONE).toInstant()),
                    "to",time(day.plusDays(1).atStartOfDay(BUSINESS_ZONE).toInstant()));
            // Use a current locking read: a transaction may have opened an older RR snapshot
            // before waiting for the shared system lock. Never erase a predecessor's new day.
            boolean exists=!db.jdbc.query("SELECT p.id "+ForceManagementData.collectionRowsForSystem(totals)
                    +" AND p.sampled_at>=:from AND p.sampled_at<:to LIMIT 1 FOR UPDATE",p,(r,n) -> r.getLong(1)).isEmpty();
            if (exists) db.jdbc.update("""
                    INSERT INTO force_collection_day(system_id,list_kind,collection_day) VALUES(:system,:kind,:day)
                    ON DUPLICATE KEY UPDATE collection_day=VALUES(collection_day)
                    """,p);
            else db.jdbc.update("DELETE FROM force_collection_day WHERE system_id=:system AND list_kind=:kind AND collection_day=:day",p);
        }
    }

    /** 在调用方已取得系统行锁的同一事务内回填／修正；包括来源可见性及旧、新采样日。 */
    void rebuild(long system) {
        db.lockSite(system);
        var p=args("system",system);
        db.jdbc.update("DELETE FROM force_collection_day WHERE system_id=:system",p);
        for (boolean totals:new boolean[]{false,true}) {
            db.jdbc.update("INSERT INTO force_collection_day(system_id,list_kind,collection_day) "
                    +"SELECT DISTINCT p.system_id,:kind,CAST(p.sampled_at + INTERVAL '8' HOUR AS DATE) "
                    +ForceManagementData.collectionRowsForSystem(totals),args("system",system,"kind",kind(totals)));
        }
    }
}
