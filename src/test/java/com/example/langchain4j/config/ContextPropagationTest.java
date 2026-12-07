package com.example.langchain4j.config;

import com.example.langchain4j.auth.security.UserContext;
import io.micrometer.context.ContextRegistry;
import io.micrometer.context.ContextSnapshot;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 跨线程上下文传播单测：验证 MDC 与登录用户能通过 ContextSnapshot 带到工作线程。
 *
 * 这两类上下文是图执行线程池里的必需品：MDC 决定日志能不能追到同一条请求，
 * 用户上下文决定知识库按用户隔离时会不会越权。用真实线程池验证，避免只在同线程里“看起来对”。
 */
class ContextPropagationTest {

    /** 每个用例后清理线程本地状态，避免测试之间互相污染。 */
    @AfterEach
    void clearContext() {
        UserContext.clear();
        MDC.clear();
    }

    /** 快照包裹的 Callable 在另一线程执行时，应能读到提交线程的 traceId 和用户身份。 */
    @Test
    void propagatesMdcAndUserContextToWorkerThread() throws Exception {
        ContextRegistry registry = new ContextPropagationConfig()
                .contextRegistry(ObservationRegistry.create());

        UserContext.set("b:acme:user-1", "user-1", "ADMIN", "acme", "BUSINESS");
        MDC.put("traceId", "trc-test-1");
        ContextSnapshot snapshot = ContextSnapshot.captureAll(registry);

        // 模拟请求线程结束：清空本地上下文，确认工作线程读到的不是“残留值”
        UserContext.clear();
        MDC.clear();

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<String> future = pool.submit(snapshot.wrap(
                    () -> UserContext.get() + "|" + UserContext.actorId() + "|"
                            + UserContext.role() + "|" + UserContext.tenantId() + "|"
                            + UserContext.spaceType() + "|" + MDC.get("traceId")));
            assertThat(future.get())
                    .isEqualTo("b:acme:user-1|user-1|ADMIN|acme|BUSINESS|trc-test-1");
        } finally {
            pool.shutdownNow();
        }
    }

    /** 未被快照包裹的任务不应继承任何上下文，防止线程复用时串号。 */
    @Test
    void plainTaskDoesNotInheritContext() throws Exception {
        UserContext.set("user-2", "USER");
        MDC.put("traceId", "trc-test-2");

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<String> future = pool.submit(
                    () -> String.valueOf(UserContext.get()) + "|" + String.valueOf(MDC.get("traceId")));
            assertThat(future.get()).isEqualTo("null|null");
        } finally {
            pool.shutdownNow();
        }
    }
}
