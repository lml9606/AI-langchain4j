package com.example.langchain4j.common.trace;

import com.example.langchain4j.common.util.TraceIdUtil;
import com.example.langchain4j.config.AgentProperties;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * span 创建入口。
 *
 * 业务和框架层只调这里，不直接接触 ObservationRegistry，也不手写 spanId 规则：
 * 1. 根 span 记为 0，请求内其余根（异步孤儿）记为 0-r2、0-r3；
 * 2. 子 span 记为“父 ID + 序号”，例如 0.4、0.4.1；
 * 3. 关闭 trace 时返回 Observation.NOOP，调用方不需要判空。
 *
 * 线程安全：span 上下文存在 Observation.Context 里，随 ThreadLocal 走；
 * 子序号用 AtomicInteger，避免并行分支拿到重复 ID。
 */
@Component
public class TraceSupport {

    private final ObservationRegistry registry;
    private final TraceCollector collector;
    private final AgentProperties properties;

    /** 注入观测注册表、收集器与开关配置。 */
    public TraceSupport(ObservationRegistry registry, TraceCollector collector,
                        AgentProperties properties) {
        this.registry = registry;
        this.collector = collector;
        this.properties = properties;
    }

    /**
     * 创建一个未启动的 span。
     *
     * @param name span 名，必须是低基数值（如 graph.node.generate），不能拼参数
     * @return 已启动并进入作用域的 span 句柄；trace 关闭或无请求上下文时返回空操作句柄
     */
    public TraceSpan startSpan(String name) {
        if (!properties.getTrace().isEnabled()) {
            return new TraceSpan(Observation.NOOP);
        }
        String traceId = TraceIdUtil.get();
        if (traceId == null || traceId.isBlank()) {
            // 没有请求上下文（启动、定时任务）时不建树，避免生成无法归属的孤儿 span
            return new TraceSpan(Observation.NOOP);
        }

        Observation parent = registry.getCurrentObservation();
        Observation.Context parentContext = parent == null ? null
                : parent.getContextView() instanceof Observation.Context context ? context : null;

        Observation.Context context = new Observation.Context();
        context.put(TraceKeys.TRACE_ID, traceId);
        context.put(TraceKeys.START_NANOS, System.nanoTime());
        context.put(TraceKeys.STATUS, "OK");

        // 步骤1：有父上下文就按“父 ID.序号”生成，父子关系直接可读
        if (parentContext != null && parentContext.get(TraceKeys.SPAN_ID) instanceof String parentSpanId) {
            AtomicInteger sequence = (AtomicInteger) parentContext.computeIfAbsent(
                    TraceKeys.CHILD_SEQ, key -> new AtomicInteger());
            context.put(TraceKeys.SPAN_ID, parentSpanId + "." + sequence.incrementAndGet());
            context.put(TraceKeys.PARENT_SPAN_ID, parentSpanId);
        } else {
            // 步骤2：没有父上下文视为根；同一 trace 出现多个根时加后缀，便于识别孤儿
            context.put(TraceKeys.SPAN_ID, collector.nextRootSpanId(traceId));
        }
        return new TraceSpan(Observation.createNotStarted(name, () -> context, registry));
    }
}
