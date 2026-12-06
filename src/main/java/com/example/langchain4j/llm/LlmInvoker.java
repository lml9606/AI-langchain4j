package com.example.langchain4j.llm;

import com.example.langchain4j.common.concurrent.BoundedCall;
import com.example.langchain4j.common.concurrent.RequestDeadline;
import com.example.langchain4j.common.exception.BizException;
import com.example.langchain4j.common.exception.ErrorCode;
import com.example.langchain4j.common.metrics.AgentMetrics;
import com.example.langchain4j.common.trace.TraceSpan;
import com.example.langchain4j.common.trace.TraceSupport;
import com.example.langchain4j.common.util.Throwables;
import com.example.langchain4j.config.AgentProperties;
import com.example.langchain4j.guard.RateLimiter;
import com.example.langchain4j.llm.model.LlmResult;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.request.ResponseFormat;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.FinishReason;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.List;

/**
 * LLM 单次逻辑调用执行器：模型路由 → 熔断检查 → 模型级限流 → 超时调用 → 重试 → 熔断计数。
 *
 * 限流维度是“模型”而不是“用户”：入口限流保护服务，模型级限流保护上游配额，
 * 两者职责不同，不能互相替代。
 */
@Slf4j
@Component
public class LlmInvoker {

    /** 模型注册表：模型名 → ChatModel，按请求路由。 */
    private final ModelRegistry modelRegistry;
    /** LLM 专用线程池：与图线程隔离，避免互相等待。 */
    private final Executor llmExecutor;
    /** 限流器：按模型维度控制调用速率。 */
    private final RateLimiter rateLimiter;
    /** 熔断器：按模型维护失败计数，避免单模型故障拖垮全部调用。 */
    private final LlmCircuitBreaker circuitBreaker;
    /** 全局配置：重试次数、默认输出上限、退避时间等。 */
    private final AgentProperties properties;
    /** 指标：记录调用耗时、成功率和 token 用量。 */
    private final AgentMetrics metrics;
    /** 链路追踪：每次模型调用生成一个 span，覆盖全部重试。 */
    private final TraceSupport traceSupport;

    public LlmInvoker(ModelRegistry modelRegistry,
                      @Qualifier("llmExecutor") Executor llmExecutor,
                      RateLimiter rateLimiter,
                      LlmCircuitBreaker circuitBreaker,
                      AgentProperties properties,
                      AgentMetrics metrics,
                      TraceSupport traceSupport) {
        this.modelRegistry = modelRegistry;
        this.llmExecutor = llmExecutor;
        this.rateLimiter = rateLimiter;
        this.circuitBreaker = circuitBreaker;
        this.properties = properties;
        this.metrics = metrics;
        this.traceSupport = traceSupport;
    }

    /**
     * 执行一次带重试与防护的 LLM 调用。
     *
     * @param maxOutputTokens 本次输出 token 上限；null 时使用全局上限
     */
    public LlmResult invoke(String modelName, List<ChatMessage> messages,
                            ResponseFormat responseFormat, Integer maxOutputTokens) {
        // 一次 span 覆盖全部重试：重试次数体现在结果属性里，避免把一次调用拆成多个孤立节点
        try (TraceSpan span = traceSupport.startSpan("llm.generate")) {
            span.tag("model", modelName == null ? "" : modelName)
                    .tag("format", responseFormat == null ? "text" : "json");
            try {
                LlmResult result = invokeInternal(modelName, messages, responseFormat, maxOutputTokens);
                if (result != null) {
                    span.tagHigh("input.tokens", tokenText(result.inputTokens()))
                            .tagHigh("output.tokens", tokenText(result.outputTokens()))
                            .tag("truncated", String.valueOf(result.truncated()));
                }
                return result;
            } catch (RuntimeException e) {
                span.error(e);
                throw e;
            }
        }
    }

    /** 实际的重试、熔断、限流与调用逻辑；span 生命周期由外层 invoke 统一管理。 */
    private LlmResult invokeInternal(String modelName, List<ChatMessage> messages,
                                     ResponseFormat responseFormat, Integer maxOutputTokens) {
        if (messages == null || messages.isEmpty()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "LLM 调用消息不能为空");
        }
        int maxRetries = Math.max(1, properties.getLlm().getMaxRetries());
        long configuredMs = Math.max(1, properties.getLlm().getTimeoutSeconds()) * 1000L;
        Exception lastFailure = null;
        long start = System.currentTimeMillis();

        for (int attempt = 0; attempt < maxRetries; attempt++) {
            // 每次尝试都重新计算预算：前面的重试和上游节点花掉的时间会挤占本次可用额度
            long timeoutMs = RequestDeadline.remainingMs(configuredMs);
            if (timeoutMs <= 0) {
                metrics.recordLlmCall(modelName, false, System.currentTimeMillis() - start);
                log.warn("[llm] request deadline exhausted, model={}, attempt={}", modelName, attempt + 1);
                throw new BizException(ErrorCode.AGENT_EXECUTION_FAILED,
                        "本轮对话已超过整体超时预算，请重试");
            }
            if (circuitBreaker.isOpen(modelName)) {
                metrics.recordLlmCall(modelName, false, System.currentTimeMillis() - start);
                throw new BizException(ErrorCode.AGENT_LLM_UNAVAILABLE, "大模型服务熔断中，请稍后重试");
            }
            if (!allowModelCall(modelName)) {
                metrics.recordLlmCall(modelName, false, System.currentTimeMillis() - start);
                throw new BizException(ErrorCode.AGENT_RATE_LIMITED, "模型调用过于频繁，请稍后重试");
            }
            try {
                LlmResult result = invokeOnce(modelName, messages, responseFormat, maxOutputTokens,
                        timeoutMs);
                circuitBreaker.onSuccess(modelName);
                metrics.recordLlmCall(modelName, true, System.currentTimeMillis() - start);
                return result;
            } catch (BizException e) {
                metrics.recordLlmCall(modelName, false, System.currentTimeMillis() - start);
                throw e;
            } catch (Exception e) {
                lastFailure = e;
                log.warn("[llm] attempt {}/{} failed, model={}: {}", attempt + 1, maxRetries,
                        modelName, e.getMessage());
                if (attempt < maxRetries - 1) {
                    sleepWithBackoff(attempt);
                }
            }
        }
        circuitBreaker.onFailure(modelName);
        metrics.recordLlmCall(modelName, false, System.currentTimeMillis() - start);
        log.error("[llm] all attempts failed, model={}", modelName, lastFailure);
        throw new BizException(ErrorCode.AGENT_LLM_UNAVAILABLE, "大模型服务暂时不可用", lastFailure);
    }

    /** token 数可能为空（部分模型不返回用量），统一转成字符串占位，避免日志出现裸 null。 */
    private String tokenText(Integer tokens) {
        return tokens == null ? "unknown" : String.valueOf(tokens);
    }

    /** 模型级固定窗口限流：多实例共享计数，只限制真正发往模型的调用。 */
    private boolean allowModelCall(String modelName) {
        return rateLimiter.tryAcquire("llm:" + modelName, properties.getLlm().getMaxCallsPerMinute());
    }

    /**
     * 单次模型调用：所有请求统一设置输出上限，避免某些调用绕过全局 token 防护。
     *
     * 超时、取消和异常归一复用 {@link BoundedCall}；这里只负责把通用结果翻译成
     * 模型调用语义，不再重复实现 FutureTask/get/cancel 模板。
     */
    private LlmResult invokeOnce(String modelName, List<ChatMessage> messages,
                                 ResponseFormat responseFormat, Integer maxOutputTokens,
                                 long timeoutMs) throws Exception {
        ChatModel chatModel = modelRegistry.chatModel(modelName);
        ChatRequest request = buildRequest(messages, responseFormat, resolveOutputLimit(maxOutputTokens));
        BoundedCall.Outcome<ChatResponse> outcome = BoundedCall.execute(
                () -> chatModel.chat(request), llmExecutor, timeoutMs);
        return switch (outcome.status()) {
            case SUCCESS -> toResult(modelName, outcome.value());
            case TIMEOUT -> throw new IllegalStateException(
                    "模型调用超时（" + timeoutMs + "ms）", outcome.error());
            case INTERRUPTED -> throw new IllegalStateException("模型调用被中断", outcome.error());
            case REJECTED -> throw new IllegalStateException("模型调用线程池已满", outcome.error());
            case FAILED -> throw new IllegalStateException(
                    "模型调用执行失败: " + Throwables.rootMessage(outcome.error()), outcome.error());
        };
    }

    /** 响应解包：空响应、token 统计和截断指标统一在这里处理。 */
    private LlmResult toResult(String modelName, ChatResponse response) {
        if (response == null || response.aiMessage() == null || response.aiMessage().text() == null) {
            throw new IllegalStateException("模型返回空响应");
        }
        Integer tokens = response.tokenUsage() != null ? response.tokenUsage().totalTokenCount() : null;
        Integer inputTokens = response.tokenUsage() != null ? response.tokenUsage().inputTokenCount() : null;
        Integer outputTokens = response.tokenUsage() != null ? response.tokenUsage().outputTokenCount() : null;
        // token 用量只做成本观测：供应商不返回时留空，不影响本次生成结果
        metrics.recordLlmTokens(modelName, inputTokens, outputTokens);
        FinishReason finishReason = response.finishReason();
        if (FinishReason.LENGTH.equals(finishReason)) {
            log.warn("[llm] output truncated by maxOutputTokens, model={}", modelName);
            metrics.recordLlmTruncated(modelName);
        }
        return LlmResult.of(response.aiMessage().text(), tokens, finishReason, inputTokens, outputTokens);
    }

    /** 构建统一 ChatRequest：无论是否 JSON、是否显式传预算，都带 maxOutputTokens。 */
    private ChatRequest buildRequest(List<ChatMessage> messages, ResponseFormat responseFormat, int outputLimit) {
        var parameters = ChatRequestParameters.builder().maxOutputTokens(outputLimit);
        if (responseFormat != null) {
            parameters.responseFormat(responseFormat);
        }
        return ChatRequest.builder().messages(messages).parameters(parameters.build()).build();
    }

    /** 输出上限归一：null/非正数回退全局上限。 */
    private int resolveOutputLimit(Integer maxOutputTokens) {
        if (maxOutputTokens != null && maxOutputTokens > 0) {
            return maxOutputTokens;
        }
        return Math.max(1, properties.getLlm().getMaxOutputTokens());
    }

    /** 指数退避 + 抖动，避免多实例同时重试。 */
    private void sleepWithBackoff(int attempt) {
        long jitter = ThreadLocalRandom.current().nextLong(Math.max(1, properties.getLlm().getBackoffJitterMs()));
        long sleepMs = properties.getLlm().getBackoffBaseMs() * (1L << attempt) + jitter;
        try {
            TimeUnit.MILLISECONDS.sleep(sleepMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

}
