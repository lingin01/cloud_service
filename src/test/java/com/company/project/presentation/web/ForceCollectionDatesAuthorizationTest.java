package com.company.project.presentation.web;

import com.company.project.domain.exception.PageApiException;
import com.company.project.domain.param.cleaning.CleaningOperationContext;
import com.company.project.repository.cleaning.ForceDataQueries;
import com.company.project.repository.cleaning.ForceManagementData;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.Authentication;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ForceCollectionDatesAuthorizationTest {
    @Test void authorizationResolvesPublicSystemToItsTrustedSourceBeforeAnyQuery() {
        var access=mock(PageAccess.class);
        var data=mock(ForceDataQueries.class);
        var management=mock(ForceManagementData.class);
        var auth=mock(Authentication.class);
        var query=new ForceDisplayQueryService.Scope(); query.setSystemCode("ZQJ-01");
        var service=new ForceDisplayQueryService(access,data);
        when(access.resolve("ZQJ-01",null,"device:read",auth))
                .thenThrow(new PageApiException(403,"FORBIDDEN","拒绝"));
        assertThrows(PageApiException.class,() -> service.managementDates(query,auth,false));
        verifyNoInteractions(data);
        assertThrows(PageApiException.class,() -> service.managementFilterOptions(query,auth,true));
        verifyNoInteractions(data);
        doReturn(new PageAccess.Resolved(null,
                new CleaningOperationContext(null,"trusted-plc","user",Set.of("device:read"))))
                .when(access).resolve("ZQJ-01",null,"device:read",auth);
        when(data.management()).thenReturn(management);
        when(management.collectionDates("trusted-plc",true)).thenReturn(List.of(LocalDate.of(2026,11,23)));
        assertEquals(List.of(LocalDate.of(2026,11,23)),service.managementDates(query,auth,true).dates());
        verify(management).collectionDates("trusted-plc",true);
        var device=new ForceDataQueries.DeviceChoice("1","动力一号");
        var detail=new ForceManagementData.SourceChoice("1","ROPE_1","钢绳1-1");
        var total=new ForceManagementData.SourceChoice("1","SENSOR_TOTAL","总拉力");
        when(management.options("trusted-plc")).thenReturn(new ForceManagementData.Options(List.of(device),List.of(detail),List.of(total)));
        var options=service.managementFilterOptions(query,auth,true);
        assertEquals(LocalDate.of(2026,11,23),options.latestDate());
        assertEquals(List.of(total),options.sources());
    }
}
