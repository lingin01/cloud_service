package com.company.project.service.cleaning;

import com.company.project.domain.bo.plc.NextStartReading;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 只保留每个系统及 PLC 来源最后一次确认的排程，供首页掉线后回显。 */
final class NextStartReadings {
    private static final Logger LOG = LoggerFactory.getLogger(NextStartReadings.class);
    private final Map<String, Optional<LocalDateTime>> readings = new HashMap<>();
    private final Map<String, Instant> retryAfter = new HashMap<>();
    private final ForceDetailSpool storage;

    NextStartReadings(ForceDetailSpool storage) { this.storage = storage; }

    synchronized Optional<NextStartReading> retained(String scope) {
        return readings.computeIfAbsent(scope, this::restore).map(time -> new NextStartReading(time, true));
    }

    private Optional<LocalDateTime> restore(String scope) {
        try {
            return Optional.ofNullable(storage == null ? null : storage.loadNextStart(scope));
        } catch (UncheckedIOException failure) {
            LOG.warn("读取上次启动排程失败，范围 {}", scope, failure);
            return Optional.empty();
        }
    }

    synchronized void remember(String scope, LocalDateTime scheduledFor, Instant now) {
        var previous = readings.computeIfAbsent(scope, this::restore);
        var retry = retryAfter.get(scope);
        if (previous.filter(scheduledFor::equals).isPresent() && (retry == null || now.isBefore(retry))) return;
        readings.put(scope, Optional.of(scheduledFor));
        if (storage == null) return;
        try {
            storage.saveNextStart(scope, scheduledFor);
            retryAfter.remove(scope);
        } catch (UncheckedIOException failure) {
            retryAfter.put(scope, now.plusSeconds(60));
            LOG.warn("上次启动排程暂未保存，将在后续采集重试，范围 {}", scope, failure);
        }
    }
}
