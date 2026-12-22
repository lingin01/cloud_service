package com.company.project.infrastructure.logging;

import ch.qos.logback.classic.pattern.ClassicConverter;
import ch.qos.logback.classic.spi.ILoggingEvent;
import java.time.Instant;
import java.util.regex.Pattern;

/** 日常文件和技术资料都不接受多行、请求正文或访问凭据。 */
public final class MaintenanceLine extends ClassicConverter {
    private static final Pattern SECRET=Pattern.compile(
            "(?i)(?:\\b(?:password|passwd|pwd|authorization|cookie|secret|token|access[_-]?token|refresh[_-]?token|api[_-]?key|private[_-]?key|request[_-]?body)\\b|口令|密码|令牌|密钥|请求体)[\"'\\s:=：]+.*|\\bBearer\\s+.*|://[^\\s/]+:[^\\s/]+@.*");
    private static final Pattern STAMP=Pattern.compile("^\\d{4}-\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d\\.\\d{3} ");
    public static String safe(String message) {
        return SECRET.matcher(MaintenanceLog.clean(message)).replaceAll("[敏感字段已省略]");
    }
    @Override public String convert(ILoggingEvent event) {
        String text=safe(event.getFormattedMessage());
        boolean stamped=STAMP.matcher(text).find();
        String stamp=stamped?text.substring(0,23):MaintenanceLog.time(Instant.ofEpochMilli(event.getTimeStamp()));
        String body=stamped?text.substring(24):text;
        String name=event.getLoggerName();
        if(!body.startsWith("【") && (name.equals("smartwash.read.system")||name.equals("smartwash.read.page")
                || name.equals("smartwash.read.pipe")&&event.getLevel().isGreaterOrEqual(ch.qos.logback.classic.Level.WARN))){
            String tag=event.getLevel().isGreaterOrEqual(ch.qos.logback.classic.Level.WARN)
                    ||body.contains("失败")||body.contains("超时")||body.contains("中断")?"异常":
                    body.contains("恢复")?"恢复":body.contains("待核对")||body.contains("待确认")?"提醒":"状态";
            body="【"+tag+"】"+body;
        }
        return stamp+" "+body;
    }
}
