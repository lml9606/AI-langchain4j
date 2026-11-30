package com.example.langchain4j.common.trace;

import io.micrometer.observation.Observation;
import org.slf4j.MDC;

/**
 * 一个已启动的 span 句柄。
 *
 * 封装两件必须成对的操作：start + openScope，以及 scope.close + stop。
 * 只调 start/stop 不会把 span 设为“当前”，子节点就拿不到父 ID，会全部退化成新根；
 * 这是 Micrometer 和常见 trace API 最容易踩的区别。
 *
 * 用法：try (TraceSpan span = traceSupport.startSpan("xxx")) { ... }
 */
public final class TraceSpan implements AutoCloseable {

    private final Observation observation;
    private final Observation.Scope scope;
    /** 进入本 span 之前的 MDC spanId，退出时原样恢复，防止嵌套和线程复用串号。 */
    private final String previousSpanId;

    /** 启动 span 并进入其作用域；构造后当前线程的 Observation 就是它。 */
    TraceSpan(Observation observation) {
        this.observation = observation;
        this.observation.start();
        this.scope = this.observation.openScope();
        // spanId 写进 MDC，日志 pattern 才能把每一行对应到树上的节点；
        // NOOP span 没有上下文，不修改 MDC，避免清掉外层已有值
        Object spanId = observation.getContextView() instanceof Observation.Context context
                ? context.get(TraceKeys.SPAN_ID) : null;
        this.previousSpanId = MDC.get(TraceKeys.MDC_SPAN_ID);
        if (spanId instanceof String value) {
            MDC.put(TraceKeys.MDC_SPAN_ID, value);
        }
    }

    /** 设置低基数标签（有限取值，如 model、tool、node）。 */
    public TraceSpan tag(String key, String value) {
        observation.lowCardinalityKeyValue(key, value);
        return this;
    }

    /** 设置高基数标签（可能有很多取值，如 token 数、命中数）。 */
    public TraceSpan tagHigh(String key, String value) {
        observation.highCardinalityKeyValue(key, value);
        return this;
    }

    /** 标记异常；耗时和落记录仍由 close 统一处理。 */
    public TraceSpan error(Throwable error) {
        observation.error(error);
        return this;
    }

    /** 先退出作用域恢复父 span，再结束当前 span，保证父子的开始/结束顺序正确。 */
    @Override
    public void close() {
        // 先恢复日志上下文，再退出 span 作用域，保证退出过程中的日志仍归属当前节点
        if (previousSpanId == null) {
            MDC.remove(TraceKeys.MDC_SPAN_ID);
        } else {
            MDC.put(TraceKeys.MDC_SPAN_ID, previousSpanId);
        }
        scope.close();
        observation.stop();
    }
}
