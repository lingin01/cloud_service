package com.company.project.service.statistics;

import com.company.project.domain.bo.telemetry.HistoryTimingDisplay;
import com.company.project.domain.bo.telemetry.RunHistoryBo;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Properties;

/** 仅补齐现场逐轮确认过的报表空值。原始回读、计时和结算状态保持不变。 */
final class HistoricalExportValues {
    private static final Properties DOWN = load("run-down-speed.properties");
    private static final Properties WAIT = load("run-wait-seconds.properties");

    private HistoricalExportValues() {}

    static HistoryTimingDisplay.Values timing(String system, RunHistoryBo.Run run) {
        var original = HistoryTimingDisplay.resolve(run);
        if (original.waiting().seconds() != null || run.endedAt() == null) return original;
        String seconds = WAIT.getProperty(system + "/" + RunHistoryBo.storedRunKey(run.recordCode()));
        if (seconds == null) return original;
        return new HistoryTimingDisplay.Values(original.motion(),
                HistoryTimingDisplay.Value.reviewed(Long.parseLong(seconds)));
    }

    static BigDecimal down(String system, String key, BigDecimal up, BigDecimal recorded, boolean independent) {
        if (recorded != null) return recorded;
        String rule = DOWN.getProperty(system + "/" + RunHistoryBo.storedRunKey(key));
        if (rule == null) return null;
        if ("SHARED".equals(rule)) return independent ? null : up;
        return new BigDecimal(rule);
    }

    private static Properties load(String name) {
        var rules = new Properties();
        try (var stream = HistoricalExportValues.class.getResourceAsStream("/history/" + name)) {
            if (stream == null) throw new IllegalStateException("缺少历史报表核对文件 " + name);
            rules.load(new InputStreamReader(stream, StandardCharsets.UTF_8));
            return rules;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
