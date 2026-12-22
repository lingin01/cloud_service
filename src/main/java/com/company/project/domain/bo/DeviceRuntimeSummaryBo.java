package com.company.project.domain.bo;

/** 按系统保存的当日完成数和已经确认的工作累计。 */
public record DeviceRuntimeSummaryBo(long todayCompletedCount, long motionMillis, boolean hasWorkEvidence) {
    public DeviceRuntimeSummaryBo(long todayCompletedCount, long motionMillis) {
        this(todayCompletedCount,motionMillis,true);
    }
}
