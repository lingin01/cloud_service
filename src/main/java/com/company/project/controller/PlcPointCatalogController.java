package com.company.project.controller;

import com.company.project.domain.AccountRoles;
import com.company.project.domain.Result;
import com.company.project.domain.exception.PageApiException;
import com.company.project.presentation.web.PageAccess;
import com.company.project.repository.cleaning.PlcCollectionPolicyStore;
import com.company.project.repository.cleaning.PlcPublishedConfigurationStore;
import com.company.project.repository.cleaning.PlcPublishedConfigurationStore.PointCatalog;
import com.company.project.security.CurrentAccountRole;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** 只公开当前系统已发布的读取点位，供设置页面选点。 */
@RestController
public class PlcPointCatalogController {
    private final PlcCollectionPolicyStore sources;
    private final PlcPublishedConfigurationStore configurations;
    private final PageAccess access;

    public PlcPointCatalogController(PlcCollectionPolicyStore sources, PlcPublishedConfigurationStore configurations,
                                     PageAccess access) {
        this.sources = sources;
        this.configurations = configurations;
        this.access = access;
    }

    @GetMapping("/api/super/systems/{systemId}/sources/{sourceId}/point-catalog")
    public Result<PointCatalog> points(@PathVariable String systemId, @PathVariable String sourceId,
                                      Authentication auth) {
        if (!AccountRoles.SUPER.equals(CurrentAccountRole.require(auth)))
            throw new PageApiException(403, "FORBIDDEN", "只有超级管理员可以查看已发布点位目录");
        var source = sources.binding(systemId, sourceId);
        access.resolve(source.systemCode(), null, "admin:read", auth);
        return Result.success(configurations.pointCatalog(source.systemId(), source.sourceId()));
    }
}
