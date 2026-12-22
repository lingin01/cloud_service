package com.company.project.cleaning;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.company.project.controller.AuthController;
import com.company.project.controller.ReadOnlyUserController;
import com.company.project.domain.Result;
import com.company.project.domain.AccountProjections.DirectoryAccount;
import com.company.project.domain.AccountProjections.SessionAccount;
import com.company.project.service.account.*;
import com.company.project.domain.bo.page.PageSystemBo;
import com.company.project.domain.exception.PageApiException;
import com.company.project.dto.account.AccountRequests.*;
import com.company.project.presentation.web.AccountWebPresentation;
import com.company.project.security.JwtTokenProvider;
import com.company.project.security.RolePermissionService;
import com.company.project.service.CleaningLobbyService;
import com.company.project.service.UserService;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 验证页面实用契约：账号状态、秒单位、真实权限、默认分页和未知登录事实。 */
class AccountPageControllerTest {
    private UserService users;
    private JwtTokenProvider tokens;
    private CleaningLobbyService lobby;
    private AccountWebPresentation presentation;
    private MockMvc mvc;
    private final UsernamePasswordAuthenticationToken authentication =
            new UsernamePasswordAuthenticationToken("alice", null,
                    List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_NORMAL")));

    @BeforeEach void setUp() {
        users = mock(UserService.class);
        tokens = mock(JwtTokenProvider.class);
        lobby = mock(CleaningLobbyService.class);
        presentation = new AccountWebPresentation(users, tokens, new RolePermissionService(), lobby);
        var mapper = Jackson2ObjectMapperBuilder.json()
                .serializationInclusion(JsonInclude.Include.NON_NULL)
                .featuresToDisable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .build();
        var validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        var directory = new AccountDirectoryQuery(users);
        mvc = MockMvcBuilders.standaloneSetup(new AuthController(presentation),
                        new ReadOnlyUserController(new NormalAccountQueryService(directory),
                                new AdvancedAccountQueryService(directory), new SuperAccountQueryService(directory)))
                .setValidator(validator)
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper)).build();
        when(tokens.getExpiration()).thenReturn(3_600_000L);
    }

    @Test void loginUsesSecondsAndRejectsMissingPasswordBeforeService() throws Exception {
        when(users.login("alice", "password")).thenReturn("access");
        when(tokens.generateRefreshToken("alice")).thenReturn("refresh");
        mvc.perform(post("/api/auth/login").contentType("application/json")
                        .content("{\"username\":\"alice\",\"password\":\"password\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.expiresIn").value(3600))
                .andExpect(jsonPath("$.data.expiresInUnit").value("SECONDS"));
        clearInvocations(users);
        mvc.perform(post("/api/auth/login").contentType("application/json")
                        .content("{\"username\":\"alice\"}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(users);
    }

    @Test void refreshRechecksAccountAndDoesNotPretendToRotateRefreshCredential() throws Exception {
        when(tokens.validateToken("refresh")).thenReturn(true);
        when(tokens.isRefreshToken("refresh")).thenReturn(true);
        when(tokens.getUsername("refresh")).thenReturn("alice");
        SessionAccount user = user("NORMAL");
        when(users.findSessionAccountByUsername("alice")).thenReturn(user);
        when(tokens.generateToken("alice", "NORMAL")).thenReturn("new-access");
        mvc.perform(post("/api/auth/refresh").contentType("application/json")
                        .content("{\"refreshToken\":\"refresh\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.token").value("new-access"))
                .andExpect(jsonPath("$.data.expiresIn").value(3600))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("\"refreshToken\":null")));
        when(users.findSessionAccountByUsername("alice"))
                .thenReturn(new SessionAccount(user.id(), user.username(), user.role(), 0));
        clearInvocations(tokens);
        assertThrows(PageApiException.class, () -> presentation.refresh(new RefreshRequest("refresh")));
        verify(tokens, never()).generateToken(anyString(), anyString());
    }

    @Test void accessTokenCannotBeUsedAsRefreshCredential() {
        when(tokens.validateToken("access")).thenReturn(true);
        when(tokens.isRefreshToken("access")).thenReturn(false);
        assertThrows(PageApiException.class, () -> presentation.refresh(new RefreshRequest("access")));
        verifyNoInteractions(users);
    }

    @Test void userInfoUsesAuthorizedSystemAndOmitsPersonalFields() throws Exception {
        when(users.findSessionAccountByUsername("alice")).thenReturn(user("VIEWER"));
        PageSystemBo system = mock(PageSystemBo.class);
        when(system.systemCode()).thenReturn("site-actual");
        when(system.systemName()).thenReturn("现场系统");
        when(lobby.pageSystems(any())).thenReturn(List.of(system));
        mvc.perform(get("/api/auth/user-info").principal(authentication))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value("42"))
                .andExpect(jsonPath("$.data.currentSystemCode").value("site-actual"))
                .andExpect(jsonPath("$.data.systems[0].systemName").value("现场系统"))
                .andExpect(jsonPath("$.data.avatar").doesNotHaveJsonPath())
                .andExpect(jsonPath("$.data.nickname").doesNotHaveJsonPath())
                .andExpect(jsonPath("$.data.email").doesNotHaveJsonPath())
                .andExpect(jsonPath("$.data.phone").doesNotHaveJsonPath())
                .andExpect(jsonPath("$.data.roleNames").doesNotHaveJsonPath());
        verify(lobby).pageSystems(argThat(context -> "alice".equals(context.operatorId())
                && context.permissions().contains("device:read")));
    }

    @Test void usersDefaultsAndExplicitUnknownLoginDoNotLeakCredential() throws Exception {
        DirectoryAccount row = new DirectoryAccount(42L, "alice", "现场人员", null,
                LocalDateTime.of(2026, 10, 26, 0, 30));
        when(users.pageDirectory(1, 10, "管理员"))
                .thenReturn(new Page<DirectoryAccount>(1, 10, 31).setRecords(List.of(row)));
        mvc.perform(get("/api/users").param("keyword", " 管理员 ").principal(authentication))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.page").value(1))
                .andExpect(jsonPath("$.data.pageSize").value(10)).andExpect(jsonPath("$.data.total").value(31))
                .andExpect(jsonPath("$.data.list[0].lastLoginState").value("UNKNOWN"))
                .andExpect(jsonPath("$.data.list[0].createdAt").value("2026-10-26T08:30:00+08:00"))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("\"lastLoginAt\":null")))
                .andExpect(jsonPath("$.data.list[0].password").doesNotHaveJsonPath());
    }

    @Test void userListRejectsOversizedPage() throws Exception {
        mvc.perform(get("/api/normal/users").param("pageSize", "101").principal(authentication))
                .andExpect(status().isBadRequest());
        verify(users, never()).pageDirectory(anyInt(), anyInt(), any());
    }

    @Test void logoutRequiresActualEnabledAccountAndDescribesLimitedScope() {
        assertThrows(PageApiException.class, () -> presentation.logout(null));
        SessionAccount user = user("SUPER");
        when(users.findSessionAccountByUsername("alice")).thenReturn(user);
        Result<Void> result = presentation.logout(authentication);
        assertEquals(200, result.getCode());
        assertNull(result.getData());
        assertTrue(result.getMessage().contains("到期前仍有效"));
        when(users.findSessionAccountByUsername("alice"))
                .thenReturn(new SessionAccount(user.id(), user.username(), user.role(), 0));
        assertThrows(PageApiException.class, () -> presentation.logout(authentication));
    }

    private SessionAccount user(String role) {
        return new SessionAccount(42L, "alice", role, 1);
    }
}
