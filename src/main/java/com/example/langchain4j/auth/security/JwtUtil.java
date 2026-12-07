package com.example.langchain4j.auth.security;

import com.example.langchain4j.config.AuthProperties;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.Optional;
import javax.crypto.SecretKey;

/**
 * JWT 签发与校验（HS256 对称签名）。
 *
 * Token 载荷只放 userId（subject）与 role（claim），不放任何敏感信息（JWT 可被解码，只是不可篡改）。
 * 校验失败（签名不符/过期/格式错误/缺少 role）统一返回 empty，由过滤器转 401。
 *
 * 权衡说明：角色签在 Token 里，角色变更需重新登录才生效（最长 expireHours）；
 * 企业级若要求即时撤销管理员，可改为每次请求查 ai_user 或在网关层做角色下发。
 */
@Component
public class JwtUtil {

    private static final String ROLE_CLAIM = "role";
    private static final String ACTOR_CLAIM = "actor";
    private static final String TENANT_CLAIM = "tenant";
    private static final String SPACE_CLAIM = "spaceType";

    private final SecretKey key;
    private final int expireHours;

    public JwtUtil(AuthProperties properties) {
        // HS256 要求密钥 >= 256 bit；secret 过短会抛 WeakKeyException（启动即失败，避免带病运行）
        this.key = Keys.hmacShaKeyFor(properties.getSecret().getBytes(StandardCharsets.UTF_8));
        this.expireHours = properties.getExpireHours();
    }

    /** 为指定用户签发 Token（携带角色，供 RBAC 授权校验） */
    public String issue(String userId, String role) {
        return issue(userId, userId, role, "personal:" + userId, "PERSONAL");
    }

    /**
     * 为指定空间签发 Token。
     *
     * @param subjectId 业务数据隔离主体
     * @param actorId 真实登录账号
     * @param role 当前空间生效角色
     * @param tenantCode 当前空间编码
     * @param spaceType PERSONAL/BUSINESS
     * @return 签名 Token
     */
    public String issue(String subjectId, String actorId, String role,
                        String tenantCode, String spaceType) {
        Instant now = Instant.now();
        return Jwts.builder()
                .subject(subjectId)
                .claim(ACTOR_CLAIM, actorId)
                .claim(ROLE_CLAIM, role)
                .claim(TENANT_CLAIM, tenantCode)
                .claim(SPACE_CLAIM, spaceType)
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plus(expireHours, ChronoUnit.HOURS)))
                .signWith(key)
                .compact();
    }

    /**
     * 校验并解析 Token，返回其中的认证主体（userId + role）。
     *
     * @return 合法 Token 携带的 {@link AuthUser}；签名不符/已过期/格式错误/缺少 role 返回 empty
     */
    public Optional<AuthUser> parse(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        try {
            Claims claims = Jwts.parser()
                    .verifyWith(key)
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();
            String subject = claims.getSubject();
            String role = claims.get(ROLE_CLAIM, String.class);
            if (subject == null || subject.isBlank() || role == null || role.isBlank()) {
                return Optional.empty();
            }
            String actor = claims.get(ACTOR_CLAIM, String.class);
            String tenant = claims.get(TENANT_CLAIM, String.class);
            String spaceType = claims.get(SPACE_CLAIM, String.class);
            return Optional.of(new AuthUser(
                    subject,
                    actor == null || actor.isBlank() ? subject : actor,
                    role,
                    tenant == null || tenant.isBlank() ? "personal:" + subject : tenant,
                    spaceType == null || spaceType.isBlank() ? "PERSONAL" : spaceType));
        } catch (JwtException | IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
