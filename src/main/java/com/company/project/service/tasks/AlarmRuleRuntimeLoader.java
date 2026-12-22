package com.company.project.service.tasks;

import com.company.project.config.PlcAccessProperties;
import com.company.project.info.thread.core.BackgroundWorkerRegistrar;
import com.company.project.repository.cleaning.AlarmRuleStore;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Duration;

/** 独立加载规则，采集线程始终读取最后一次成功采用的内存配置。 */
@Component
@ConditionalOnProperty(prefix="cleaning.plc",name="database-configuration",havingValue="true")
public class AlarmRuleRuntimeLoader {
    private static final String NAME="cleaning-alarm-rules";
    private static final Logger log=LoggerFactory.getLogger(AlarmRuleRuntimeLoader.class);
    private final AlarmRuleStore rules;
    private final PlcAccessProperties plc;
    private final BackgroundWorkerRegistrar workers;
    private boolean initialDraftsReady;
    private boolean reloadFailed;
    private boolean initializationFailed;

    public AlarmRuleRuntimeLoader(AlarmRuleStore rules,PlcAccessProperties plc,BackgroundWorkerRegistrar workers) {
        this.rules=rules;
        this.plc=plc;
        this.workers=workers;
    }

    @PostConstruct
    public void start() {
        if (!workers.registerDedicatedPeriodic(NAME,this::refresh,Duration.ofSeconds(1)))
            throw new IllegalStateException("告警资料加载任务重复");
    }

    public void refresh() {
        try {
            rules.reload(plc);
            reloadFailed=false;
        } catch (RuntimeException unavailable) {
            rules.recordLoadFailure();
            if (!reloadFailed) log.warn("告警资料刷新失败，将重试现有版本",unavailable);
            reloadFailed=true;
        }
        if (!initialDraftsReady) {
            try {
                rules.initializeExisting();
                initialDraftsReady=true;
            } catch (RuntimeException unavailable) {
                if (!initializationFailed) log.warn("共享告警资料草稿初始化失败，将重试",unavailable);
                initializationFailed=true;
            }
        }
    }

    @PreDestroy
    public void stop() { workers.unregister(NAME); }
}
