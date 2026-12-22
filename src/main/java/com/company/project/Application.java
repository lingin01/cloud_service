package com.company.project;
import com.company.project.infrastructure.logging.MaintenanceLog;

import com.company.project.domain.exception.StartupCheckException;
import com.company.project.info.buffer.cleaning.DurableHistoryInbox;
import com.company.project.repository.cleaning.DeviceForceTotalBackfill;
import com.company.project.repository.cleaning.HistoricalHeightBackfill;
import com.company.project.service.cleaning.HistoricalReplayRules;
import com.company.project.repository.cleaning.SystemWorkBackfill;
import com.company.project.repository.cleaning.HistoricalWorkTimingBackfill;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.system.ApplicationHome;
import org.springframework.boot.web.server.PortInUseException;
import org.springframework.core.NestedExceptionUtils;

/** 后端启动入口，启动成功后记录实际监听端口。 */
@SpringBootApplication
public class Application {
    private static final Logger log = LoggerFactory.getLogger(Application.class);

    public static void main(String[] args) {
        if (args.length > 0 && DeviceForceTotalBackfill.COMMAND.equals(args[0])) {
            DeviceForceTotalBackfill.run(args);
            return;
        }
        if (args.length > 0 && SystemWorkBackfill.COMMAND.equals(args[0])) {
            SystemWorkBackfill.run(args);
            return;
        }
        if (args.length > 0 && HistoricalWorkTimingBackfill.COMMAND.equals(args[0])) {
            HistoricalWorkTimingBackfill.run(args, HistoricalReplayRules.work());
            return;
        }
        if (args.length > 0 && HistoricalHeightBackfill.COMMAND.equals(args[0])) {
            HistoricalHeightBackfill.run(args, HistoricalReplayRules.heights());
            return;
        }
        try {
            var process=ProcessHandle.current();
            log.info("后端构建 {}，进程 {}，启动时间 {}",buildIdentity(),process.pid(),process.info().startInstant().orElse(null));
            var application = new SpringApplication(Application.class);
            application.setLogStartupInfo(false);
            var environment = application.run(args).getEnvironment();
            MaintenanceLog.SYSTEM.info("服务启动完成，进程 {}，HTTP 端口 {}",process.pid(),environment.getProperty("local.server.port","未启用"));
            log.info("后端启动完成，HTTP 监听端口 {}", environment.getProperty("local.server.port", "未启用"));
        } catch (RuntimeException failure) {
            MaintenanceLog.SYSTEM.error("服务启动失败，{}",startupFailureSummary(failure));
            log.error("后端启动失败。{}", startupFailureSummary(failure));
            log.debug("后端启动异常详情", failure);
            System.exit(1);
        }
    }

    private static String buildIdentity() {
        var source=new ApplicationHome(Application.class).getSource();
        if (source==null || !source.isFile()) return "开发类目录";
        try (var input=java.nio.file.Files.newInputStream(source.toPath())) {
            var sha=java.security.MessageDigest.getInstance("SHA-256");
            byte[] buffer=new byte[64*1024];
            for (int count;(count=input.read(buffer))!=-1;) sha.update(buffer,0,count);
            return "SHA-256="+java.util.HexFormat.of().formatHex(sha.digest());
        } catch(java.io.IOException|java.security.NoSuchAlgorithmException unavailable) {
            log.warn("启动包摘要读取失败，包名 {}",source.getName(),unavailable);
            return "摘要不可用";
        }
    }

    /** 在错误日志中保留明确的校验提示，未知异常的详情写入调试日志。 */
    static String startupFailureSummary(RuntimeException failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof DurableHistoryInbox.DirectoryInUseException occupied) {
                return occupied.getMessage() + "。先停止已经运行的后端，再启动新实例。";
            }
            if (cause instanceof PortInUseException occupied) {
                return "HTTP 端口 " + occupied.getPort() + " 已被占用。先停止占用该端口的程序，再启动后端。";
            }
            if (cause instanceof StartupCheckException check) {
                return check.getMessage();
            }
            if (cause instanceof com.fasterxml.jackson.databind.exc.InvalidFormatException format) {
                // 仅报告模型字段与预期类型。动态键、原值、连接信息不得进入普通日志。
                var fields=new java.util.StringJoiner(".");
                for (var ref:format.getPath()) {
                    Object owner=ref.getFrom();
                    String name=ref.getFieldName();
                    Class<?> type=owner instanceof Class<?> c ? c : owner==null ? null : owner.getClass();
                    if (name==null || type==null) continue;
                    if (type.isRecord() && type.getName().startsWith("com.company.project.")
                            && java.util.Arrays.stream(type.getRecordComponents()).anyMatch(c->c.getName().equals(name)))
                        fields.add(name);
                    else if ("faultDetails".equals(fields.toString()) && ("start".equals(name)||"lastUnchanged".equals(name)))
                        fields.add(name);
                }
                String target=format.getTargetType()==null?"指定类型":format.getTargetType().getSimpleName();
                return "数据格式错误（InvalidFormatException），"+(fields.length()>0?"字段 "+fields+"，":"")
                        +"预期类型为 "+target+"。请核对启动时读取的配置或历史记录。";
            }
            if (cause.getCause() == cause) break;
        }
        var cause = NestedExceptionUtils.getMostSpecificCause(failure);
        return "异常类型为 " + cause.getClass().getSimpleName() + "。启用调试级别可查看详细原因。";
    }
}
