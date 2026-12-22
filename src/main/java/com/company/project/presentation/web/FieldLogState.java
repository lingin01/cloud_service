package com.company.project.presentation.web;

import com.company.project.service.CleaningStatisticsService;

/** 历史与实时诊断共用运行服务已经采用的日志开关。 */
record FieldLogState(Boolean enabled, boolean confirmed) {
    static FieldLogState current(CleaningStatisticsService statistics, String source) {
        var loaded = statistics.processingSettingsApplication(source).applied();
        return new FieldLogState(loaded == null ? null : loaded.values().fieldLog().enabled(), loaded != null);
    }
}
