package com.example.langchain4j.auth.security;

/**
 * JWT 解析出的认证主体：用户身份 + 角色。
 *
 * 载荷最小化：只放 username（业务隔离维度）与 role（授权维度），
 * 不放密码、邮箱等敏感信息（JWT 可被 base64 解码，只是不可篡改）。
 */
public record AuthUser(
        /** 登录名（即各业务表的 user_id 维度） */
        String userId,
        /** 真实登录账号，企业空间授权和成员关系使用。 */
        String actorId,
        /** 角色（USER/SUPPORT/ADMIN，签发时取自 ai_user.role） */
        String role,
        /** 当前空间编码。 */
        String tenantId,
        /** PERSONAL / BUSINESS。 */
        String spaceType) {

    /** 兼容旧 Token/测试：只提供主体和角色时视为个人空间。 */
    public AuthUser(String userId, String role) {
        this(userId, userId, role, "personal:" + userId, "PERSONAL");
    }
}
