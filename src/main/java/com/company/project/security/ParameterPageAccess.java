package com.company.project.security;

import com.company.project.domain.exception.PageApiException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

/** 设置页使用独立的数据库口令，账号登录和系统访问权限仍由现有流程校验。 */
@Service
public class ParameterPageAccess {
    public static final String HEADER = "X-Parameter-Access";
    private final JdbcTemplate jdbc;
    private final PasswordEncoder encoder;
    private final JwtTokenProvider tokens;

    public ParameterPageAccess(JdbcTemplate jdbc, PasswordEncoder encoder, JwtTokenProvider tokens) {
        this.jdbc = jdbc;
        this.encoder = encoder;
        this.tokens = tokens;
    }

    public String unlock(String device, String username, String password) {
        String hash = hash(device);
        if (password.getBytes(StandardCharsets.UTF_8).length > 72 || !encoder.matches(password, hash))
            throw new PageApiException(403, "PARAMETER_PASSWORD_INVALID", "设置密码错误");
        return tokens.generateParameterAccess(username, device, version(hash));
    }

    public void require(String device, Authentication auth, String token) {
        authorizedHash(device, auth, token);
    }

    public void requireForceConfirmation(String device, String confirmationPassword) {
        final java.util.List<String> values;
        try {
            values = jdbc.queryForList("""
                    SELECT s.force_confirmation_password_hash FROM site_system s
                    JOIN data_source d ON d.system_id=s.id WHERE d.source_code=? AND d.deleted=0 AND s.deleted=0
                    """, String.class, device);
        } catch (DataAccessException unavailable) {
            throw new PageApiException(503, "FORCE_CONFIRMATION_UNAVAILABLE", "暂时无法读取拉力确认密码配置");
        }
        if (values.isEmpty() || values.get(0) == null || values.get(0).isBlank())
            throw new PageApiException(503, "FORCE_CONFIRMATION_NOT_CONFIGURED", "拉力确认密码尚未配置");
        if (confirmationPassword.getBytes(StandardCharsets.UTF_8).length > 72
                || !encoder.matches(confirmationPassword, values.get(0)))
            throw new PageApiException(403, "FORCE_CONFIRMATION_INVALID", "拉力确认密码错误");
    }

    public void changePassword(String device, Authentication auth, String token, String password) {
        String previous = authorizedHash(device, auth, token);
        if (password.getBytes(StandardCharsets.UTF_8).length > 72)
            throw new PageApiException(400, "INVALID_PARAMETER_PASSWORD", "设置密码最多为 72 字节");
        int changed = jdbc.update("UPDATE site_system SET parameter_password_hash=? WHERE id=(SELECT system_id FROM data_source WHERE source_code=?) AND parameter_password_hash=?",
                encoder.encode(password), device, previous);
        if (changed != 1) throw new PageApiException(409, "PARAMETER_PASSWORD_CHANGED", "设置密码已变化，请重新解锁");
    }

    private String authorizedHash(String device, Authentication auth, String token) {
        if (auth == null || token == null || token.isBlank())
            throw new PageApiException(403, "PARAMETER_ACCESS_REQUIRED", "请输入设置密码");
        String hash = hash(device);
        if (!tokens.matchesParameterAccess(token, auth.getName(), device, version(hash)))
            throw new PageApiException(403, "PARAMETER_ACCESS_REQUIRED", "请输入设置密码");
        return hash;
    }

    private String hash(String device) {
        try {
            var values = jdbc.queryForList(
                    "SELECT s.parameter_password_hash FROM site_system s JOIN data_source d ON d.system_id=s.id WHERE d.source_code=? AND s.deleted=0", String.class, device);
            if (!values.isEmpty() && values.get(0) != null && !values.get(0).isBlank()) return values.get(0);
        } catch (DataAccessException unavailable) {
            throw new PageApiException(503, "PARAMETER_PASSWORD_UNAVAILABLE", "暂时无法读取设置密码配置");
        }
        throw new PageApiException(503, "PARAMETER_PASSWORD_NOT_CONFIGURED", "当前系统尚未配置设置密码");
    }

    private static String version(String hash) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(hash.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
