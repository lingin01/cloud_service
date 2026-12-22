package com.company.project.presentation.web;

import com.company.project.repository.cleaning.ForceDataQueries;
import com.company.project.repository.cleaning.ForceDataQueries.ForceDiagnosticRow;
import com.company.project.presentation.web.ForceDisplayQueryService.ForceQuery;
import com.company.project.presentation.web.ForceDisplayQueryService.Paged;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SuperForceDiagnosticService {
    private final PageAccess access;
    private final ForceDataQueries data;

    public SuperForceDiagnosticService(PageAccess access, ForceDataQueries data) {
        this.access = access;
        this.data = data;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Paged<ForceDiagnosticRow> pageForces(ForceQuery query, Authentication auth) {
        String device = access.resolve(query.getSystemCode(), null, "diagnostics:read", auth).context().deviceId();
        return ForceDisplayQueryService.paged(query,
                data.forceDiagnostics(device, ForceDisplayQueryService.filter(query), query.offset(), query.getPageSize()));
    }
}
