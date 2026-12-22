package com.company.project.vo.cleaning;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
/** 当前进程的设备采样统计，按测点给出有效次数和测量摘要。 */
public record CleaningStatisticsVo(String deviceId,String scope,long acceptedSamples,
        Instant firstSampleAt,Instant lastSampleAt,List<MetricVo> metrics) {
    public record MetricVo(String metric,String targetId,String unit,long validSamples,
            BigDecimal minimum,BigDecimal maximum,BigDecimal sampleAverage) { }
}
