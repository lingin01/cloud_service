package com.company.project.controller;

import com.company.project.presentation.web.PageAccess;
import com.company.project.repository.cleaning.AlarmRuleStore;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class AlarmRuleControllerTest {
    @Test void onlyAuthorizedSuperMayPublish() {
        var access=mock(PageAccess.class);
        var store=mock(AlarmRuleStore.class);
        var controller=new AlarmRuleController(access,store);
        for (String role:List.of("NORMAL","ADVANCED")) {
            var user=new UsernamePasswordAuthenticationToken("operator","",List.of(new SimpleGrantedAuthority("ROLE_"+role)));
            assertThrows(AccessDeniedException.class,()->controller.publish("S",null,user));
        }
        verifyNoInteractions(access,store);
        var superUser=new UsernamePasswordAuthenticationToken("operator","",List.of(new SimpleGrantedAuthority("ROLE_SUPER")));
        when(access.resolve("OTHER",null,"admin:read",superUser)).thenThrow(new AccessDeniedException("other system"));
        assertThrows(AccessDeniedException.class,()->controller.publish("OTHER",null,superUser));
        verifyNoInteractions(store);
    }
}
