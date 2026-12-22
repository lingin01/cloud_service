package com.company.project.service.statistics;

import com.company.project.repository.cleaning.RuntimeHistoryDao;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;

/** 在隔离集成库模拟样本日之后的晚间调度，避免依赖运行测试时的系统时钟。 */
public final class ReportTestWindow {
    private ReportTestWindow() {}

    public static void runEvening(RuntimeHistoryDao dao,Instant through) {
        var zone=ZoneId.of("Asia/Shanghai");
        var at=through.atZone(zone).toLocalDate().plusDays(1).atTime(22,0).atZone(zone).toInstant();
        var jobs=new HistoryMaintenance(dao,new PeriodStatistics(dao),Clock.fixed(at,zone));
        for(int i=0;i<3;i++) jobs.statistics((instant,daily)->true);
    }
}
