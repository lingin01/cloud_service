package com.company.project;

import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.joran.JoranConfigurator;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.util.LogbackMDCAdapter;
import ch.qos.logback.core.rolling.RollingFileAppender;
import ch.qos.logback.core.rolling.TimeBasedRollingPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DatedApplicationLogTest {
    @TempDir Path logs;

    @Test void readableFilesStayTogetherAndSeparate() throws Exception {
        var c=new LoggerContext();c.setMDCAdapter(new LogbackMDCAdapter());
        c.putProperty("SMARTWASH_LOG_DIR",logs.toString());
        var config=new JoranConfigurator();config.setContext(c);
        var names=java.util.Map.of("field","现场行为","business","业务处理","system","系统运行","page","页面操作");
        var day=LocalDate.now(ZoneId.of("Asia/Shanghai")).toString();
        try{
            config.doConfigure(getClass().getResource("/logback-spring.xml"));
            c.getLogger("smartwash.read.pipe").info("intake-summary");
            for(var group:List.of("field","page","system"))
                c.getLogger("smartwash.detail."+group).info("2026-12-17 23:59:59.000 test-"+group+"\nCookie: secret-value");
            names.forEach((key,title)->c.getLogger("smartwash.read."+key).info("only-"+key));
        }finally{c.stop();}
        for(var group:List.of("field","page","system")){
            String detail=Files.readString(logs.resolve("技术资料").resolve(day).resolve(day+"_"+names.get(group)+"明细.0.log"));
            assertTrue(detail.contains("2026-12-17 23:59:59.000 test-"+group));
            assertFalse(detail.contains("secret-value"));
            assertEquals("system".equals(group),detail.contains("intake-summary"));
            assertEquals("system".equals(group)?3:1,detail.lines().count());
        }
        for(var item:names.entrySet()){
            String text=Files.readString(logs.resolve("运行资料").resolve(day).resolve(day+"_"+item.getValue()+".0.log"));
            assertTrue(text.contains("only-"+item.getKey()));
            assertFalse(text.contains("intake-summary"));
            assertEquals(1,text.lines().count());
        }
    }

    @Test void pageActivityUsesBoundedNonBlockingDedicatedFiles() throws Exception {
        var context=new LoggerContext();
        context.setMDCAdapter(new LogbackMDCAdapter());
        context.putProperty("SMARTWASH_LOG_DIR",logs.toString());
        try {
            var config=new JoranConfigurator();
            config.setContext(context);
            config.doConfigure(getClass().getResource("/logback-spring.xml"));
            var logger=context.getLogger("smartwash.page.activity");
            assertFalse(logger.isAdditive());
            for (var name:List.of("PAGE_DISK_QUEUE","PAGE_JOURNAL_QUEUE")) {
                var queue=(ch.qos.logback.classic.AsyncAppender)logger.getAppender(name);
                assertTrue(queue.isStarted() && queue.isNeverBlock());
                assertEquals(2048,queue.getQueueSize());
            }
            logger.info("PAGE user=test action=query");
        } finally {context.stop();}
        try(var files=Files.list(logs)) {
            var page=files.filter(p->p.getFileName().toString().startsWith("page-activity-")).findFirst().orElseThrow();
            assertTrue(Files.readString(page).contains("PAGE user=test action=query"));
        }
    }

    @Test void activeFilesUseBeijingDateAndRollAtLocalMidnight() throws Exception {
        var beijing = ZoneId.of("Asia/Shanghai");
        var context = new LoggerContext();
        context.setMDCAdapter(new LogbackMDCAdapter());
        context.putProperty("SMARTWASH_LOG_DIR", logs.toString());
        try {
            var configurator = new JoranConfigurator();
            configurator.setContext(context);
            configurator.doConfigure(getClass().getResource("/logback-spring.xml"));
            var root = context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
            var general = (RollingFileAppender<ILoggingEvent>) root.getAppender("FILE");
            var error = (RollingFileAppender<ILoggingEvent>) root.getAppender("ERROR_FILE");
            var today = LocalDate.now(beijing);
            var tomorrow = today.plusDays(1);
            var midnight = tomorrow.atStartOfDay(beijing).toInstant().toEpochMilli();
            for (var appender : List.of(general, error)) {
                assertTrue(appender.isStarted());
                var policy = (TimeBasedRollingPolicy<?>) appender.getRollingPolicy();
                policy.getTimeBasedFileNamingAndTriggeringPolicy().setCurrentTime(midnight - 1);
            }
            root.warn("before-midnight");
            root.error("first-error");
            assertTrue(Files.readString(logs.resolve("iot-platform-" + today + ".0.log")).contains("before-midnight"));
            assertFalse(Files.readString(logs.resolve("iot-platform-error-" + today + ".0.log")).contains("before-midnight"));
            for (var appender : List.of(general, error)) {
                var policy = (TimeBasedRollingPolicy<?>) appender.getRollingPolicy();
                policy.getTimeBasedFileNamingAndTriggeringPolicy().setCurrentTime(midnight);
            }
            root.error("after-midnight");
            for (String prefix : List.of("iot-platform-", "iot-platform-error-")) {
                assertTrue(Files.readString(logs.resolve(prefix + today + ".0.log")).contains("first-error"));
                assertFalse(Files.readString(logs.resolve(prefix + today + ".0.log")).contains("after-midnight"));
                assertTrue(Files.readString(logs.resolve(prefix + tomorrow + ".0.log")).contains("after-midnight"));
            }
            assertFalse(Files.exists(logs.resolve("iot-platform.log")));
            assertFalse(Files.exists(logs.resolve("iot-platform-error.log")));
        } finally {
            context.stop();
        }
    }

    @Test void physicalRollStartsWithOneRunHeading() throws Exception {
        var c=new LoggerContext();c.setMDCAdapter(new LogbackMDCAdapter());
        c.putProperty("SMARTWASH_LOG_DIR",logs.toString());
        var config=new JoranConfigurator();config.setContext(c);
        var day=LocalDate.now(ZoneId.of("Asia/Shanghai")).toString();
        Path path=logs.resolve("运行资料").resolve(day).resolve(day+"_现场行为.1.log");
        try(var resource=getClass().getResourceAsStream("/logback-spring.xml")){
            var xml=new String(resource.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8)
                    .replace("<maxFileSize>10MB</maxFileSize>","<maxFileSize>1KB</maxFileSize>");
            config.doConfigure(new java.io.ByteArrayInputStream(xml.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            var logger=c.getLogger("smartwash.read.field");
            var async=(ch.qos.logback.classic.AsyncAppender)logger.getAppender("READ_FIELD");
            var file=(RollingFileAppender<?>)async.getAppender("READ_FIELD_FILE");
            var policy=(TimeBasedRollingPolicy<?>)file.getRollingPolicy();
            var clock=policy.getTimeBasedFileNamingAndTriggeringPolicy();
            long midnight=LocalDate.parse(day).atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();
            clock.setCurrentTime(midnight+1000);
            logger.info("【启动】"+"X".repeat(1300));
            var original=path.resolveSibling(day+"_现场行为.0.log");
            for(int i=0;i<100&&(!Files.exists(original)||Files.size(original)<1024);i++)Thread.sleep(20);
            assertTrue(Files.size(original)>1024);
            // Logback 的文件大小检查有 60 秒间隔，仅推进测试策略时钟。
            clock.setCurrentTime(midnight+65000);
            logger.atInfo().addKeyValue("runStart","2026-12-18 07:46:12.345").log("【状态】上限位");
            logger.atInfo().addKeyValue("runStart","2026-12-18 07:46:12.345").log("【恢复】测试");
        }finally{c.stop();}
        var lines=Files.readAllLines(path);
        assertTrue(lines.get(0).contains("【续记】2026-12-18 07:46:12.345 启动"),lines.toString());
        assertEquals(1,lines.stream().filter(s->s.contains("【续记】")).count());
        assertTrue(lines.stream().anyMatch(s->s.contains("【状态】上限位")));
    }
}
