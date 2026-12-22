package com.company.project.service.cleaning;

import com.company.project.repository.cleaning.HistoricalCalculations;
import com.company.project.service.statistics.PeriodStatistics;

/** 高度与工时离线回放复用运行模块的算法。 */
public final class HistoricalReplayRules {
    private HistoricalReplayRules() {}
    public static HistoricalCalculations heights() {
        return new HistoricalCalculations(HeightWindowCompression::replay,
                PeriodStatistics::historicalRunHeights, HistoricalRunReplay::confirm);
    }

    public static HistoricalCalculations.Work work() {
        return new HistoricalCalculations.Work(HistoricalWorkEvidence::new, HistoricalWorkEvidence.ManualReplay::new);
    }
}
