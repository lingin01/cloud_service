package com.company.project.security;

import com.company.project.domain.exception.PageApiException;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ParameterPageAccessTest {
    @Test void forceConfirmationUsesOnlyItsIndependentCredential() {
        var jdbc = mock(JdbcTemplate.class);
        var encoder = new BCryptPasswordEncoder(4);
        var access = new ParameterPageAccess(jdbc, encoder, mock(JwtTokenProvider.class));
        assertEquals("FORCE_CONFIRMATION_NOT_CONFIGURED",
                assertThrows(PageApiException.class, () -> access.requireForceConfirmation("plc", "local-test")).errorCode());
        when(jdbc.queryForList(contains("s.force_confirmation_password_hash"), eq(String.class), eq("plc")))
                .thenReturn(List.of(encoder.encode("local-test")));
        assertEquals("FORCE_CONFIRMATION_INVALID",
                assertThrows(PageApiException.class, () -> access.requireForceConfirmation("plc", "bad-value")).errorCode());
        assertDoesNotThrow(() -> access.requireForceConfirmation("plc", "local-test"));
        verify(jdbc, never()).queryForList(contains("s.parameter_password_hash"), eq(String.class), eq("plc"));
    }
    @Test void passwordChangeInvalidatesTheOldTokenAndTheInitialPassword() {
        var jdbc = mock(JdbcTemplate.class);
        var encoder = new BCryptPasswordEncoder(4);
        var initialCode = Integer.toString(java.util.concurrent.ThreadLocalRandom.current().nextInt(1000, 9999));
        var changedCode = Integer.toString(Integer.parseInt(initialCode) + 1);
        var hash = new AtomicReference<>(encoder.encode(initialCode));
        when(jdbc.queryForList(anyString(), eq(String.class), eq("plc"))).thenAnswer(call -> List.of(hash.get()));
        when(jdbc.update(anyString(), anyString(), eq("plc"), anyString())).thenAnswer(call -> {
            hash.set(call.getArgument(1));
            return 1;
        });
        var jwt = new JwtTokenProvider(java.util.UUID.randomUUID().toString(), 60000, 60000);
        var access = new ParameterPageAccess(jdbc, encoder, jwt);
        var auth = new TestingAuthenticationToken("alice", null);
        assertThrows(PageApiException.class, () -> access.require("plc", auth, null));
        var token = access.unlock("plc", "alice", initialCode);
        assertTrue(jwt.isParameterAccessToken(token));
        assertDoesNotThrow(() -> access.require("plc", auth, token));
        assertThrows(PageApiException.class, () -> access.require("plc", new TestingAuthenticationToken("bob", null), token));
        access.changePassword("plc", auth, token, changedCode);
        assertThrows(PageApiException.class, () -> access.require("plc", auth, token));
        assertThrows(PageApiException.class, () -> access.unlock("plc", "alice", initialCode));
        assertDoesNotThrow(() -> access.require("plc", auth, access.unlock("plc", "alice", changedCode)));
    }
}
