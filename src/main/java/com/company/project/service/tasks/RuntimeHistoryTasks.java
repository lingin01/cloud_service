package com.company.project.service.tasks;
import com.company.project.info.thread.core.BackgroundWorkerRegistrar;
import com.company.project.service.CleaningStatisticsService;
import com.company.project.service.CleaningService;
import jakarta.annotation.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import java.time.Duration;

/** 为正式历史保存、北京时间日统计和文件导出分别登记后台任务。 */
@Component
@ConditionalOnProperty(prefix="cleaning.history",name="runtime-enabled",havingValue="true")
public class RuntimeHistoryTasks {
    private final BackgroundWorkerRegistrar workers;
    private final CleaningStatisticsService statistics;
    private final CleaningStatisticsService.ReportWindow reports;
    public RuntimeHistoryTasks(BackgroundWorkerRegistrar workers,CleaningStatisticsService statistics,CleaningService cleaning) {
        this.workers=workers;this.statistics=statistics;this.reports=cleaning::allowsReports;
    }
    /** 周期统计独立消费待算队列。PLC 事件长期保留。 */
    @PostConstruct public void start() {
        if(!workers.registerDedicatedPeriodic("cleaning-runtime-persistence",statistics::runPersistenceCycle,Duration.ofSeconds(1)))
            throw new IllegalStateException("正式历史保存任务重复");
        try {
            if(!workers.registerDedicatedPeriodic("cleaning-height-history",statistics::recoverHeightCycle,Duration.ofSeconds(1)))
                throw new IllegalStateException("历史高度恢复任务重复");
            if(!workers.registerDedicatedPeriodic("cleaning-runtime-configuration",statistics::retryRuntimeConfigurations,Duration.ofSeconds(5)))
                throw new IllegalStateException("运行配置加载任务重复");
            if(!workers.registerDedicatedPeriodic("cleaning-operation-audit",statistics::runAuditCycle,Duration.ofSeconds(1)))
                throw new IllegalStateException("操作审计任务重复");
            if(!workers.registerDedicatedPeriodic("cleaning-period-statistics",()->statistics.runPeriodCycle(reports),Duration.ofSeconds(1)))
                throw new IllegalStateException("周期统计任务重复");
            if(!workers.registerDedicatedPeriodic("cleaning-export-jobs",statistics::runExportCycle,Duration.ofSeconds(2)))
                throw new IllegalStateException("导出任务重复");
        } catch(RuntimeException failure) {
            workers.unregister("cleaning-height-history");
            workers.unregister("cleaning-runtime-configuration");
            workers.unregister("cleaning-operation-audit");
            workers.unregister("cleaning-export-jobs");workers.unregister("cleaning-period-statistics");
            workers.unregister("cleaning-runtime-persistence");throw failure;
        }
    }
    /** 撤销周期任务，退出前按批次排空内存历史，磁盘审计仍可跨进程恢复。 */
    @PreDestroy public void stop() {
        workers.unregister("cleaning-height-history");
        workers.unregister("cleaning-runtime-configuration");
        workers.unregister("cleaning-operation-audit");
        workers.unregister("cleaning-export-jobs");
        workers.unregister("cleaning-period-statistics");workers.unregister("cleaning-runtime-persistence");
        statistics.flushPersistence();
        statistics.runAuditCycle();
    }
}
