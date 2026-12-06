package com.example.langchain4j.llm;

import com.example.langchain4j.common.concurrent.RequestDeadline;
import com.example.langchain4j.common.exception.BizException;
import com.example.langchain4j.common.metrics.AgentMetrics;
import com.example.langchain4j.common.trace.TraceCollector;
import com.example.langchain4j.common.trace.TraceSupport;
import com.example.langchain4j.config.AgentProperties;
import com.example.langchain4j.guard.RateLimiter;
import dev.langchain4j.data.message.UserMessage;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 模型调用 deadline 单测：整轮预算耗尽时，必须在调用模型之前快速失败。
 *
 * 这是超时分层的最后一道闸门：前面的节点已经把预算花完，后面的模型调用不应再发出去，
 * 否则会出现“每一步都合法、总耗时仍然超 SLA”的问题。
 */
class LlmInvokerDeadlineTest {

    /** 清理线程本地 deadline，避免影响其他测试。 */
    @AfterEach
    void clear() {
        RequestDeadline.clear();
    }

    /** 预算已耗尽时直接抛业务异常，并且不触发任何模型调用。 */
    @Test
    void failsFastBeforeCallingModelWhenDeadlineExpired() {
        AgentProperties properties = new AgentProperties();
        properties.getLlm().setTimeoutSeconds(30);
        properties.getLlm().setMaxRetries(3);

        ModelRegistry modelRegistry = mock(ModelRegistry.class);
        RateLimiter rateLimiter = mock(RateLimiter.class);
        LlmCircuitBreaker circuitBreaker = mock(LlmCircuitBreaker.class);
        AgentMetrics metrics = mock(AgentMetrics.class);
        TraceSupport traceSupport = new TraceSupport(ObservationRegistry.create(),
                new TraceCollector(properties), properties);
        LlmInvoker invoker = new LlmInvoker(modelRegistry, Runnable::run, rateLimiter,
                circuitBreaker, properties, metrics, traceSupport);

        RequestDeadline.set(System.currentTimeMillis() - 1);

        assertThatThrownBy(() -> invoker.invoke("deepseek-flash",
                List.of(UserMessage.from("hi")), null, 128))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("超时预算");
        verifyNoInteractions(modelRegistry);
    }
}
