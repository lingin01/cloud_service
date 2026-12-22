package com.company.project.repository.cleaning;

import java.util.EnumSet;
import java.util.Map;
import java.util.WeakHashMap;
import javax.sql.DataSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 仅用于唤醒后台任务。待算版本、未确认轮次和导出任务仍以数据库为准。
 * 同一数据源下的结轮和补档共用通知，不在提交线程执行查询或统计。
 */
public final class HistoryChanges {
    public enum Task { INSPECT, PERIODS, WORK, CLEANUP, EXPORT }

    private static final Map<DataSource,HistoryChanges> SOURCES=new WeakHashMap<>();
    private final EnumSet<Task> pending=EnumSet.noneOf(Task.class);

    static synchronized HistoryChanges forJdbc(NamedParameterJdbcTemplate jdbc) {
        var template=jdbc==null?null:jdbc.getJdbcTemplate();
        var source=template==null?null:template.getDataSource();
        return source==null?new HistoryChanges():SOURCES.computeIfAbsent(source,ignored->new HistoryChanges());
    }

    public synchronized void request(Task task) { pending.add(task); }

    /** 任务开始前取走通知，执行过程中再到达的通知留在下一轮。 */
    public synchronized boolean take(Task task) { return pending.remove(task); }

    void afterCommit(Task task) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()
                || !TransactionSynchronizationManager.isActualTransactionActive()) {
            request(task);
            return;
        }
        for (var callback:TransactionSynchronizationManager.getSynchronizations())
            if (callback instanceof Notice notice && notice.owner==this) {
                notice.tasks.add(task);
                return;
            }
        var notice=new Notice(this);
        notice.tasks.add(task);
        TransactionSynchronizationManager.registerSynchronization(notice);
    }

    private static final class Notice implements TransactionSynchronization {
        final HistoryChanges owner;
        final EnumSet<Task> tasks=EnumSet.noneOf(Task.class);
        Notice(HistoryChanges owner) { this.owner=owner; }
        @Override public void afterCommit() { tasks.forEach(owner::request); }
    }
}
