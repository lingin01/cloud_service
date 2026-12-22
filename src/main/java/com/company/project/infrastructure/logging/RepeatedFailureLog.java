package com.company.project.infrastructure.logging;

import java.sql.SQLException;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.slf4j.Logger;

/** 首次失败由调用方输出原始诊断。仅合并日志，不持有异常、文件或待写任务。 */
public final class RepeatedFailureLog {
    private static final int LIMIT = 64;
    private record Key(String source, String error) {}
    private static final Key OTHER = new Key("其他来源", "超过分类上限");
    private static final class Counts {
        Instant last;
        long repeats;
        Counts(Instant now) { last = now; }
    }

    private final Logger logger;
    private final String operation;
    private final Map<Key,Counts> groups = new HashMap<>();
    private Instant nextSummary = Instant.MIN;

    public RepeatedFailureLog(Logger logger, String operation) {
        this.logger = logger;
        this.operation = operation;
    }

    /** 在事务结束后也结算已到期的统计，恢复后不必等下一次故障。 */
    public synchronized void flushDue(Instant now) {
        if (!now.isBefore(nextSummary)) {
            groups.forEach(this::summarize);
            var cutoff = now.minusSeconds(180);
            groups.values().removeIf(counts -> counts.last.isBefore(cutoff));
            nextSummary = now.plusSeconds(60);
        }
    }

    /** SQL 按错误码和状态区分。文件序号、请求、SQL 文本和异常消息均不参与分组。 */
    public synchronized boolean first(Instant now, String source, RuntimeException failure) {
        flushDue(now);
        var key = new Key(source, reason(failure));
        if (groups.size() >= LIMIT - 1 && !groups.containsKey(key)) key = OTHER;
        var counts = groups.get(key);
        if (counts == null) {
            groups.put(key, new Counts(now));
            return true;
        }
        counts.last = now;
        counts.repeats++;
        return false;
    }

    private static String reason(Throwable cause) {
        for (int depth=0; depth<16; depth++) {
            if (cause instanceof SQLException sql)
                return sql.getClass().getSimpleName()+"/"+sql.getErrorCode()+"/"+sql.getSQLState();
            if (cause.getCause()==null) break;
            cause = cause.getCause();
        }
        return cause.getClass().getName();
    }

    private void summarize(Key key, Counts counts) {
        if (counts.repeats==0) return;
        logger.warn("{}重复失败，来源={}，原因={}，本段合并 {} 次，最近一次={}",
                operation, key.source(), key.error(), counts.repeats, MaintenanceLog.time(counts.last));
        counts.repeats = 0;
    }

    public synchronized boolean active() { return !groups.isEmpty(); }

    public synchronized void drained() {
        if (groups.isEmpty()) return;
        groups.forEach(this::summarize);
        groups.clear();
        nextSummary = Instant.MIN;
        logger.info("{}队列已清空", operation);
    }
}
