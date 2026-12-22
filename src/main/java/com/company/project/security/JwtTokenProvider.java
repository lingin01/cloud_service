package com.company.project.security;

import io.jsonwebtoken.*;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.Map;
import java.util.UUID;

/** 签发和校验 JWT，并读取认证流程需要的令牌字段。 */
@Component
public class JwtTokenProvider {

    private final SecretKey key;
    private final long expiration;
    private final long refreshExpiration;

    /** 用配置中的密钥初始化签名，并加载两种令牌的有效时长（毫秒）。 */
    public JwtTokenProvider(@Value("${jwt.secret}") String secret,
                            @Value("${jwt.expiration}") long expiration,
                            @Value("${jwt.refresh-expiration:604800000}") long refreshExpiration) {
        this.key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        this.expiration = expiration;
        this.refreshExpiration = refreshExpiration;
    }

    /** 签发访问令牌，供客户端调用需要登录的接口。 */
    public String generateToken(String username, String roleCode) {
        Date now = new Date();
        Date expiryDate = new Date(now.getTime() + expiration);

        return Jwts.builder()
                .subject(username)
                .claims(Map.of("role", roleCode, "type", "access"))
                .id(UUID.randomUUID().toString())
                .issuedAt(now)
                .expiration(expiryDate)
                .signWith(key)
                .compact();
    }

    /** 签发刷新令牌，供客户端换取新的访问令牌。 */
    public String generateRefreshToken(String username) {
        Date now = new Date();
        Date expiryDate = new Date(now.getTime() + refreshExpiration);

        return Jwts.builder()
                .subject(username)
                .claims(Map.of("type", "refresh"))
                .issuedAt(now)
                .expiration(expiryDate)
                .signWith(key)
                .compact();
    }

    /** 解析令牌，读取其中记录的用户名。 */
    public String getUsername(String token) {
        return parseClaims(token).getSubject();
    }

    /** 读取访问令牌中的角色编码。 */
    public String getRole(String token) {
        return parseClaims(token).get("role", String.class);
    }

    /** 解析令牌并检查类型是否为 refresh。 */
    public boolean isRefreshToken(String token) {
        return "refresh".equals(parseClaims(token).get("type", String.class));
    }

    /** 参数页解锁令牌只用于设置接口，并随数据库密码摘要变化而失效。 */
    public String generateParameterAccess(String username, String device, String passwordVersion) {
        var now = java.time.Instant.now();
        return Jwts.builder().subject(username).claim("type", "parameter-access")
                .claim("device", device).claim("version", passwordVersion)
                .issuedAt(Date.from(now)).expiration(Date.from(now.plusSeconds(1800))).signWith(key).compact();
    }

    public boolean matchesParameterAccess(String token, String username, String device, String passwordVersion) {
        if (token == null || token.isBlank()) return false;
        try {
            var claims = parseClaims(token);
            return "parameter-access".equals(claims.get("type", String.class))
                    && username.equals(claims.getSubject()) && device.equals(claims.get("device", String.class))
                    && passwordVersion.equals(claims.get("version", String.class));
        } catch (JwtException | IllegalArgumentException invalid) {
            return false;
        }
    }

    public boolean isParameterAccessToken(String token) {
        return "parameter-access".equals(parseClaims(token).get("type", String.class));
    }

    /** 检查令牌格式、签名及有效期，校验失败时返回 false。 */
    public boolean validateToken(String token) {
        try {
            parseClaims(token);
            return true;
        } catch (JwtException | IllegalArgumentException e) {
            return false;
        }
    }

    /** 返回配置的访问令牌有效时长，单位为毫秒。 */
    public long getExpiration() {
        return expiration;
    }

    /** 读取这枚令牌的具体到期时间。 */
    public java.time.Instant getExpiresAt(String token) { return parseClaims(token).getExpiration().toInstant(); }

    /** 使用配置密钥校验签名和有效期，解析失败由调用方决定如何处理。 */
    private Claims parseClaims(String token) {
        return Jwts.parser()
                .verifyWith(key)
                .build()
                .parseSignedClaims(token)
                .getPayload();
    }
}
