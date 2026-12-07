package com.example.langchain4j.auth.security;

import com.example.langchain4j.common.exception.BizException;
import com.example.langchain4j.common.exception.ErrorCode;

import com.example.langchain4j.space.SpaceType;

/**
 * 当前登录用户上下文（ThreadLocal）。
 *
 * 生命周期：
 *
 * - HTTP 线程：{@code JwtAuthFilter} 解析 Token 后写入，请求结束清理；
 * - 异步线程：{@code AsyncConfig} 的 TaskDecorator 随任务透传（图执行线程池内的检索
 *       按当前用户做知识库隔离）；
 * - 无上下文场景（定时任务等）：{@link #get()} 返回 null，调用方按“匿名仅见公共数据”降级。
 *
 */
public final class UserContext {

    private static final ThreadLocal<String> CURRENT_USER = new ThreadLocal<>();
    private static final ThreadLocal<String> CURRENT_ACTOR = new ThreadLocal<>();
    private static final ThreadLocal<String> CURRENT_ROLE = new ThreadLocal<>();
    private static final ThreadLocal<String> CURRENT_TENANT = new ThreadLocal<>();
    private static final ThreadLocal<String> CURRENT_SPACE_TYPE = new ThreadLocal<>();

    private UserContext() {
    }

    /**
     * 兼容旧调用：写入空间作用域主体和角色，同时把主体视为个人空间 actor。
     */
    public static void set(String subjectId, String role) {
        set(subjectId, subjectId, role,
                "personal:" + subjectId, SpaceType.PERSONAL.name());
    }

    /**
     * 写入当前空间完整身份。
     *
     * subjectId 是业务表 user_id 的实际作用域值：个人空间使用原用户名，
     * 企业空间使用 b:tenantCode:actor，保证所有既有 user_id 隔离逻辑继续生效。
     */
    public static void set(String subjectId, String actorId, String role,
                           String tenantCode, String spaceType) {
        CURRENT_USER.set(subjectId);
        CURRENT_ACTOR.set(actorId);
        CURRENT_ROLE.set(role);
        CURRENT_TENANT.set(tenantCode);
        CURRENT_SPACE_TYPE.set(spaceType);
    }

    /** 读取当前用户；无认证上下文返回 null（调用方按匿名降级，勿在此抛异常） */
    public static String get() {
        return CURRENT_USER.get();
    }

    /** 读取真实登录用户，企业空间下用于成员、部门和授权查询。 */
    public static String actorId() {
        String actor = CURRENT_ACTOR.get();
        return actor == null || actor.isBlank() ? CURRENT_USER.get() : actor;
    }

    /** 读取当前空间编码；旧调用默认 personal:{subject}。 */
    public static String tenantId() {
        String tenant = CURRENT_TENANT.get();
        if (tenant != null && !tenant.isBlank()) {
            return tenant;
        }
        String user = CURRENT_USER.get();
        return user == null ? "" : "personal:" + user;
    }

    /** 读取当前空间类型；旧调用默认 PERSONAL。 */
    public static String spaceType() {
        String type = CURRENT_SPACE_TYPE.get();
        return type == null || type.isBlank() ? SpaceType.PERSONAL.name() : type;
    }

    /** 读取当前角色；无认证上下文返回 null（RBAC 拦截器据此拒绝管理接口） */
    public static String role() {
        return CURRENT_ROLE.get();
    }

    /** 读取当前用户；无认证上下文抛 401（用于必须身份的业务入口的防御兜底） */
    public static String require() {
        String userId = CURRENT_USER.get();
        if (userId == null || userId.isBlank()) {
            throw new BizException(ErrorCode.UNAUTHORIZED, "未认证，请先登录");
        }
        return userId;
    }

    /** 清理（过滤器 finally 调用，防止线程池复用导致身份串号） */
    public static void clear() {
        CURRENT_USER.remove();
        CURRENT_ACTOR.remove();
        CURRENT_ROLE.remove();
        CURRENT_TENANT.remove();
        CURRENT_SPACE_TYPE.remove();
    }
}
