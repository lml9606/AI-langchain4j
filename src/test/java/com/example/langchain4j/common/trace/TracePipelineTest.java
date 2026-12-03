package com.example.langchain4j.common.trace;

import com.example.langchain4j.config.AgentProperties;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 链路冒烟测试：验证 span 创建、父子嵌套、结束收集和树输出整条管线不抛异常。
 *
 * 这里不解析日志文本，只验证“机制能跑通”：ID 分配、Observation 生命周期、
 * 处理器注册、收集与 flush 的调用顺序，任何一环写错都会在这里暴露。
 */
class TracePipelineTest {

    /** 清理 MDC，避免污染同一 JVM 的其他测试。 */
    @AfterEach
    void tearDown() {
        MDC.clear();
    }

    /** 根 span + 子 span + 异步晚到 span 的完整流程不应抛异常。 */
    @Test
    void recordsNestedSpansAndLateSpan() {
        AgentProperties properties = new AgentProperties();
        ObservationRegistry registry = ObservationRegistry.create();
        TraceCollector collector = new TraceCollector(properties);
        // Spring Boot 会自动收集 ObservationHandler Bean 并注册；单测里手动注册等价
        registry.observationConfig().observationHandler(new TraceSpanHandler(collector));
        TraceSupport traceSupport = new TraceSupport(registry, collector, properties);

        MDC.put("traceId", "trc-pipeline-1");
        collector.open("trc-pipeline-1");

        List<String> spanIds = new ArrayList<>();
        assertThatCode(() -> {
            try (TraceSpan root = traceSupport.startSpan("agent.chat")) {
                root.tag("http.method", "POST");
                spanIds.add(String.valueOf(MDC.get("spanId")));
                try (TraceSpan child = traceSupport.startSpan("graph.node.generate")) {
                    child.tag("node", "generate");
                    spanIds.add(String.valueOf(MDC.get("spanId")));
                }
                spanIds.add(String.valueOf(MDC.get("spanId")));
            }
            spanIds.add(String.valueOf(MDC.get("spanId")));
            collector.flush("trc-pipeline-1");

            // 请求已 flush 后结束的异步 span 应走 late 分支，而不是重新建树
            try (TraceSpan late = traceSupport.startSpan("memory.extract")) {
                late.tag("async", "true");
            }
        }).doesNotThrowAnyException();

        // 进入根/子节点时 MDC 切到对应 spanId，退出后逐层恢复，最外层清空
        assertThat(spanIds).containsExactly("0", "0.1", "0", "null");
    }
}
