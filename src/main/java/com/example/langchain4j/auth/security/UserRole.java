package com.example.langchain4j.auth.security;

/**
 * 最小角色模型：USER（普通用户）/ SUPPORT（客服）/ ADMIN（管理员）。
 *
 * 角色来源：注册默认 USER，客服与管理员由运维 SQL 指定（不提供注册提权通道）；
 * 角色随登录签入 JWT claim，随 {@link UserContext} 在请求链路内传递。
 */
public enum UserRole {

    /** 普通用户：仅可操作本人资源 */
    USER,

    /** 客服：在明确授权的商户范围内执行只读查询 */
    SUPPORT,

    /** 管理员：可访问 @RequireRole(ADMIN) 标记的管理类接口 */
    ADMIN;

    /**
     * 判断当前角色是否满足最低角色要求。
     *
     * 角色按 USER < SUPPORT < ADMIN 分层；未知角色不满足任何要求。
     *
     * @param actual 当前请求角色
     * @param required 接口要求的最低角色
     * @return true 表示当前角色权限不低于接口要求
     */
    public static boolean satisfies(String actual, UserRole required) {
        UserRole current = parse(actual);
        return current != null && required != null && current.ordinal() >= required.ordinal();
    }

    /**
     * 解析角色字符串；未知或空值返回 null。
     *
     * @param value JWT 或数据库中的角色文本
     * @return 合法角色；非法值返回 null
     */
    public static UserRole parse(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return valueOf(value.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
