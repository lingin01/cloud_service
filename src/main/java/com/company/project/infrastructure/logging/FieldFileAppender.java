package com.company.project.infrastructure.logging;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.core.rolling.RollingFileAppender;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import java.util.Objects;
import static com.company.project.infrastructure.logging.MaintenanceLog.time;

/** 由原有异步落盘线程处理真实切卷。只使用随事件入队的启动时间，不从采集端回查。 */
public final class FieldFileAppender extends RollingFileAppender<ILoggingEvent> {
    private boolean rolled;
    private final Set<String> announced=new HashSet<>();
    private String prior;
    @Override protected void writeOut(ILoggingEvent event) throws IOException {
        String path=getFile();
        if(prior!=null&&!Objects.equals(prior,path)){
            announced.clear();
            rolled=true;
        }
        prior=path;
        if(rolled&&event.getKeyValuePairs()!=null){
            for(var kv:event.getKeyValuePairs()){
                if(!"runStart".equals(kv.key)||!(kv.value instanceof String start))continue;
                String line=event.getFormattedMessage();
                if(announced.add(start)&&!line.contains("【启动】")&&!line.contains("【续记】")){
                    var note=new LoggingEvent();
                    note.setLoggerName(event.getLoggerName());
                    note.setLevel(event.getLevel());
                    note.setTimeStamp(event.getTimeStamp());
                    note.setMessage(time(event.getInstant())+" 【续记】"+start+" 启动，日志已切卷。");
                    super.writeOut(note);
                }
                if(line.contains("【小结】"))announced.remove(start);
                break;
            }
        }
        super.writeOut(event);
    }
}
