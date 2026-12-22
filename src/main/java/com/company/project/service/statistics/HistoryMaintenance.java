package com.company.project.service.statistics;

import com.company.project.repository.cleaning.HistoryChanges;
import com.company.project.repository.cleaning.RuntimeHistoryDao;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import static com.company.project.repository.cleaning.HistoryChanges.Task.*;

/** 各任务仍在自己的后台线程执行。空闲时只看内存通知和时间，不打开数据库事务。 */
final class HistoryMaintenance {
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(HistoryMaintenance.class);
    private final RuntimeHistoryDao dao;
    private final PeriodStatistics periods;
    private volatile HistoryChanges changes;
    private final Clock clock;
    private static final ZoneId BEIJING=ZoneId.of("Asia/Shanghai");
    private static final int MORNING=8, EVENING=22;
    private final Job work=new Job(WORK,300);
    private final Job cleanup=new Job(CLEANUP,600);
    private final Job exports=new Job(EXPORT,60);
    private Instant lastWindow=Instant.MIN;
    private Instant retryAt=Instant.MIN;
    private boolean inspectPending, finished;
    private int retryDelay=5;

    HistoryMaintenance(RuntimeHistoryDao dao,PeriodStatistics periods,Clock clock) {
        this.dao=dao;
        this.periods=periods;
        this.clock=clock;
    }

    // 只有后台工作首次运行时才绑定通知。单纯打开历史查询视图不需要访问 DAO。
    private HistoryChanges changes() {
        var current=changes;
        if (current!=null) return current;
        synchronized (this) {
            if (changes==null) changes=Objects.requireNonNullElseGet(dao.historyChanges(),HistoryChanges::new);
            return changes;
        }
    }

    synchronized void statistics(com.company.project.service.CleaningStatisticsService.ReportWindow availability) {
        work.run(()->{ dao.refreshSystemWorkPeriods(); return true; });
        var now=clock.instant();
        var local=now.atZone(BEIJING);
        int hour=local.getHour();
        boolean dailyOnly=hour>=MORNING && hour<EVENING;
        var date=hour<MORNING ? local.toLocalDate().minusDays(1) : local.toLocalDate();
        var window=date.atTime(dailyOnly?MORNING:EVENING,0).atZone(BEIJING).toInstant();
        // 已登记的批次可在下个空闲间隙继续。白天启动和午夜本身不补开批次。
        if (!window.equals(lastWindow) && hour!=MORNING && hour<EVENING) return;
        if (window.isAfter(lastWindow)) {
            lastWindow=window;
            inspectPending=true;
            finished=false;
            retryAt=Instant.MIN;
            retryDelay=5;
        }
        if (!window.equals(lastWindow) || finished || now.isBefore(retryAt)) return;
        var until=(dailyOnly ? date.atTime(EVENING,0) : date.plusDays(1).atTime(MORNING,0))
                .atZone(BEIJING).toInstant();
        BooleanSupplier available=()->{
            var at=clock.instant();
            return at.isBefore(until) && availability.allows(at,dailyOnly);
        };
        try {
            if (!available.getAsBoolean()) return;
            if (inspectPending) {
                changes().take(INSPECT);
                if (!periods.inspect(now,available)) return;
                inspectPending=changes().take(INSPECT);
                if (inspectPending) return;
            }
            changes().take(PERIODS);
            var result=periods.calculate(now,dailyOnly,available);
            if (!result.failed()) {
                finished=!result.more();
                retryDelay=5;
                return;
            }
        } catch (RuntimeException failure) {
            log.warn("周期统计批次失败 window={} retrySeconds={}",window,retryDelay,failure);
        }
        retryAt=clock.instant().plusSeconds(retryDelay);
        retryDelay=Math.min(60,retryDelay*2);
    }

    void cleanup() { cleanup.run(()->{ dao.cleanupUnconfirmedRuns(); return true; }); }
    void requestCleanup() { changes().request(CLEANUP); }
    void exports(Runnable action) { exports.run(()->{ action.run(); return true; }); }

    private final class Job {
        private final HistoryChanges.Task task;
        private final int interval;
        private Instant nextCheck=Instant.MIN;
        private Instant nextAllowed=Instant.MIN;
        private int delay=5;

        Job(HistoryChanges.Task task,int interval) {
            this.task=task;
            this.interval=interval;
        }

        synchronized void run(BooleanSupplier action) {
            var now=clock.instant();
            // 同时处理系统时钟回拨，避免长时间不再巡检。
            if (nextCheck.isAfter(now.plusSeconds(interval))) {
                nextCheck=Instant.MIN;
                nextAllowed=Instant.MIN;
            }
            if (now.isBefore(nextAllowed)) return;
            boolean requested=changes().take(task);
            if (!requested && now.isBefore(nextCheck)) return;
            if (!now.isBefore(nextCheck)) nextCheck=now.plusSeconds(interval);
            try {
                if (action.getAsBoolean()) {
                    // 旧设备可能连续结算整机时长。保留期间的新通知，避免比原来的 30 秒更频繁汇总。
                    nextAllowed=task==WORK && requested ? clock.instant().plusSeconds(30) : Instant.MIN;
                    delay=5;
                    return;
                }
            } catch (RuntimeException failure) {
                log.warn("历史后台任务失败 task={} retrySeconds={}",task,delay,failure);
            }
            changes().request(task);
            nextAllowed=clock.instant().plusSeconds(delay);
            delay=Math.min(60,delay*2);
        }
    }
}
