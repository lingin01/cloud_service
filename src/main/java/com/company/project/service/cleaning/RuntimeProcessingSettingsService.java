package com.company.project.service.cleaning;

import com.company.project.domain.AccountRoles;
import com.company.project.domain.bo.RuntimeProcessingConfiguration;
import com.company.project.domain.bo.RuntimeProcessingConfiguration.FieldLog;
import com.company.project.domain.bo.RuntimeProcessingConfiguration.Retention;
import com.company.project.domain.exception.PageApiException;
import com.company.project.security.OperationAccess;
import com.company.project.repository.cleaning.RuntimeProcessingSettingsStore;
import com.company.project.repository.cleaning.RuntimeProcessingSettingsStore.Settings;
import com.company.project.security.CurrentAccountRole;
import com.company.project.security.ParameterPageAccess;
import com.company.project.service.CleaningStatisticsService;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;

@Service
public class RuntimeProcessingSettingsService {
    private final RuntimeProcessingSettingsStore store;
    private final OperationAccess access;
    private final ParameterPageAccess password;
    private final CleaningStatisticsService statistics;

    public RuntimeProcessingSettingsService(RuntimeProcessingSettingsStore store,OperationAccess access,
                                            ParameterPageAccess password,CleaningStatisticsService statistics) {
        this.store=store;this.access=access;this.password=password;this.statistics=statistics;
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record View(long version, Retention runRetention, FieldLog fieldLog, RuntimeProcessingConfiguration effective,
                       Application application) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Application(long savedVersion, Long appliedVersion, Instant appliedAt, String state,
                              String source, String reason) { }

    public View current(String system,Authentication auth) {
        requireSuper(auth);
        String source = access.resolve(system,null,"admin:read",auth).context().deviceId();
        return view(source,store.current(source),store.activeSources(source));
    }

    public View save(String system,Authentication auth,String unlock,String requestId,long version,
                         Retention retention,FieldLog fieldLog) {
        requireSuper(auth);
        var context=access.resolve(system,requestId,"parameter:write",auth).context();
        password.require(context.deviceId(),auth,unlock);
        String source = context.deviceId();
        var sources=store.activeSources(source);
        Settings saved;
        try {
            saved=store.save(source,context.operatorId(),requestId,version,retention,fieldLog);
        } catch (DuplicateKeyException conflict) {
            throw new PageApiException(409,"REQUEST_ID_REUSED","该请求编号已用于其他操作");
        }
        for (String active : sources) {
            try { statistics.refreshRuntimeConfiguration(active); }
            catch (RuntimeException unavailable) { /* 数据已提交，运行服务保留旧配置并重试。 */ }
        }
        return view(source,saved,sources);
    }

    private View view(String source, Settings saved, List<String> sources) {
        var status = statistics.processingSettingsApplication(source);
        var applied = status.applied();
        var savedValues = saved.values();
        boolean ready = !sources.isEmpty();
        boolean failed = false;
        Instant adoptedAt = null;
        for (String active : sources) {
            var current = source.equals(active) ? status : statistics.processingSettingsApplication(active);
            boolean adopted = current.applied() != null && current.applied().version() == saved.revision()
                    && current.applied().values().equals(savedValues);
            ready &= adopted;
            failed |= !adopted && current.loadFailed();
            if (adopted && (adoptedAt == null || current.applied().appliedAt().isAfter(adoptedAt)))
                adoptedAt = current.applied().appliedAt();
        }
        String state = ready ? "APPLIED" : failed ? "FAILED" : "PENDING";
        String reason = failed ? "运行配置加载失败，服务正在重试" : !statistics.runtimeEnabled()
                ? "运行处理服务未启用" : sources.isEmpty() ? "当前系统没有启用的采集来源"
                : applied != null && applied.version() > saved.revision() ? "运行服务已应用更新的配置" : null;
        Long appliedVersion = applied == null ? null : applied.version();
        if (ready) appliedVersion = saved.revision();
        Instant appliedAt = ready ? adoptedAt : applied == null ? null : applied.appliedAt();
        var application = new Application(saved.revision(),appliedVersion,appliedAt,state,saved.source(),reason);
        var effective = ready ? savedValues : applied == null ? null : applied.values();
        return new View(saved.version(),saved.runRetention(),saved.fieldLog(),effective,application);
    }

    private static void requireSuper(Authentication auth) {
        if (!AccountRoles.SUPER.equals(CurrentAccountRole.require(auth)))
            throw new AccessDeniedException("处理设置只允许超级管理员访问");
    }
}
