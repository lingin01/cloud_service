package com.company.project.presentation.web;

import com.company.project.domain.exception.PageApiException;
import com.company.project.dto.page.PageRequests.EventHistoryQuery;
import com.company.project.vo.page.PageResponses.EventDetailResponse;
import com.company.project.vo.page.PageResponses.EventHistoryResponse;
import com.company.project.repository.cleaning.ForceDataQueries;
import com.company.project.repository.cleaning.ForceDataQueries.BehaviorRow;
import com.company.project.presentation.web.ForceDisplayQueryService.BehaviorQuery;
import com.company.project.service.CleaningStatisticsService;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;

import java.util.List;

import static com.company.project.repository.cleaning.ForceDataQueries.behaviorHistoryRetired;

@Service
public class SuperBehaviorLogQueryService {
    private final PageAccess access;

    // 保留原构造签名，停用的查询不再读取历史或当前采集设置。
    public SuperBehaviorLogQueryService(PageAccess access, ForceDataQueries data, CleaningStatisticsService statistics) {
        this.access = access;
    }

    public record BehaviorPage(List<BehaviorRow> entries, long total, int page, int pageSize, String forceUnit,
                               @JsonInclude(JsonInclude.Include.ALWAYS) Boolean fieldLogEnabled,
                               boolean fieldLogConfirmed) {}

    private PageAccess.Resolved authorize(String systemCode, Authentication auth) {
        requireSuper(auth);
        return access.resolve(systemCode, null, "field-log:read", auth);
    }

    public BehaviorPage pageLogs(BehaviorQuery query, Authentication auth) {
        var resolved = authorize(query.getSystemCode(), auth);
        checkSource(resolved.context().deviceId(), query.getSourceCode());
        throw behaviorHistoryRetired();
    }

    public ForceDataQueries.BehaviorDetail detail(String system,long id,com.company.project.domain.bo.plc.PlcReadGroup group,
                                                  Authentication auth) {
        authorize(system, auth);
        throw behaviorHistoryRetired();
    }

    static void checkSource(String resolved,String requested) {
        if (requested!=null && !requested.equals(resolved))
            throw new PageApiException(404,"SOURCE_NOT_FOUND","未找到该系统的采集来源");
    }

    static void requireSuper(Authentication auth) {
        if (!com.company.project.domain.AccountRoles.SUPER.equals(com.company.project.security.CurrentAccountRole.require(auth)))
            throw new PageApiException(403,"FORBIDDEN","当前账号没有相应权限");
    }

    public EventHistoryResponse pageEvents(EventHistoryQuery query, Authentication auth) {
        var resolved = authorize(query.getSystemCode(), auth);
        if (query.getDeviceCode() != null) access.winch(resolved.system(), query.getDeviceCode());
        throw behaviorHistoryRetired();
    }

    public EventDetailResponse event(String systemCode, String eventCode, Authentication auth) {
        authorize(systemCode, auth);
        throw behaviorHistoryRetired();
    }
}
