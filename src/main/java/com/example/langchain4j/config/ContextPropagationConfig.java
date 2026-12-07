package com.example.langchain4j.config;

import com.example.langchain4j.auth.security.UserContext;
import io.micrometer.context.ContextRegistry;
import io.micrometer.context.ThreadLocalAccessor;
import io.micrometer.context.integration.Slf4jThreadLocalAccessor;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 跨线程上下文传播配置。
 *
 * 解决的问题：线程池复用时，请求线程上的 TraceId、Observation、登录用户不会自动带到工作线程。
 * 这里把三类上下文注册成 ThreadLocalAccessor，交给 Spring 的 ContextPropagatingTaskDecorator
 * 和 ContextSnapshot 统一抓取与还原，业务代码不需要手写 ThreadLocal 拷贝。
 *
 * 注册顺序不重要，但三类缺一不可：
 * - Observation：后续 trace 的父子关系依赖它；
 * - SLF4J MDC：日志里的 traceId / spanId；
 * - UserContext：图线程池按用户隔离知识库，丢了会导致越权或查不到私有数据。
 *
 * 线程安全：ContextRegistry 本身线程安全，注册只在启动期发生一次。
 */
@Configuration
public class ContextPropagationConfig {

    /**
     * 构建全局上下文注册表。
     *
     * @param observationRegistry Spring Boot 自动配置的观测注册表
     * @return 包含 Observation、MDC、用户上下文三类访问器的注册表
     */
    @Bean
    public ContextRegistry contextRegistry(ObservationRegistry observationRegistry) {
        ContextRegistry registry = new ContextRegistry();
        // 步骤1：Observation 上下文，决定 span 的父子关系
        registry.registerThreadLocalAccessor(new ObservationThreadLocalAccessor(observationRegistry));
        // 步骤2：MDC 整表复制，保证异步日志里 traceId 和入口一致
        registry.registerThreadLocalAccessor(new Slf4jThreadLocalAccessor());
        // 步骤3：登录用户与角色，图线程池做数据隔离时依赖
        registry.registerThreadLocalAccessor(new UserContextAccessor());
        return registry;
    }

    /** 用户空间上下文的不可变快照；所有字段必须一起传播，避免空间身份半更新。 */
    private record UserSnapshot(String subjectId, String actorId, String role,
                                String tenantId, String spaceType) {
    }

    /**
     * UserContext 的 ThreadLocalAccessor 适配器。
     *
     * UserContext 内部是两个独立 ThreadLocal，而 ThreadLocalAccessor 只能承载一个值，
     * 所以用快照记录后整体读写，避免出现“用户有了、角色丢了”的半更新状态。
     */
    private static final class UserContextAccessor implements ThreadLocalAccessor<UserSnapshot> {

        private static final String KEY = "userContext";

        @Override
        public Object key() {
            return KEY;
        }

        @Override
        public UserSnapshot getValue() {
            String userId = UserContext.get();
            String actorId = UserContext.actorId();
            String role = UserContext.role();
            String tenantId = UserContext.tenantId();
            String spaceType = UserContext.spaceType();
            return userId == null && role == null ? null
                    : new UserSnapshot(userId, actorId, role, tenantId, spaceType);
        }

        @Override
        public void setValue(UserSnapshot value) {
            if (value == null) {
                UserContext.clear();
            } else {
                UserContext.set(value.subjectId(), value.actorId(), value.role(),
                        value.tenantId(), value.spaceType());
            }
        }

        @Override
        public void setValue() {
            UserContext.clear();
        }

        @Override
        public void restore(UserSnapshot value) {
            setValue(value);
        }

        @Override
        public void restore() {
            UserContext.clear();
        }
    }
}
