package com.example.langchain4j.common.trace;

import com.example.langchain4j.config.AgentProperties;
import io.micrometer.common.KeyValue;
import io.micrometer.common.KeyValues;
import io.micrometer.observation.Observation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 单请求 span 收集与打印。
 *
 * 请求进来时 open，所有 span 结束时 record，请求结束时 flush 成一棵树。
 * 这样做的好处是不依赖外部存储和采集端：单机就能看到结构，后续换成 OTLP 导出时
 * 埋点代码不用动，只是把 record 换成 exporter。
 *
 * 边界：
 * - 单 trace 最多保留 maxSpansPerTrace 个 span，超出丢弃并计数，防止 ReAct 循环把内存打满；
 * - 请求结束后才结束的异步 span 不再入树，单独打一行 late span，避免树无限等待；
 * - 并发安全：traces 用 ConcurrentHashMap，单 trace 的列表只在 flush 时读取。
 */
@Slf4j
@Component
public class TraceCollector {

    /** 同时保留的 trace 上限，防止请求异常未 flush 导致内存泄漏。 */
    private static final int MAX_TRACES = 1024;

    private final AgentProperties properties;
    private final Map<String, TraceSpans> traces = new ConcurrentHashMap<>();

    /** 注入配置（开关、单 trace 上限、是否打印树）。 */
    public TraceCollector(AgentProperties properties) {
        this.properties = properties;
    }

    /** 标记一次请求开始；必须在创建根 span 之前调用，否则根 ID 会退化。 */
    public void open(String traceId) {
        if (!properties.getTrace().isEnabled() || traceId == null || traceId.isBlank()) {
            return;
        }
        if (traces.size() >= MAX_TRACES) {
            // 极端情况下（请求异常未 flush）强制淘汰一个，保证内存有上界
            traces.keySet().stream().findFirst().ifPresent(traces::remove);
        }
        traces.put(traceId, new TraceSpans());
    }

    /** 分配根 span ID：第一个根是 0，后续根加 r 后缀，便于识别异步孤儿。 */
    public String nextRootSpanId(String traceId) {
        TraceSpans spans = traces.get(traceId);
        if (spans == null) {
            return "0";
        }
        int sequence = spans.rootSequence.incrementAndGet();
        return sequence == 1 ? "0" : "0-r" + sequence;
    }

    /** 记录一个已结束的 span；请求已结束或超过上限时丢弃。 */
    public void record(Observation.Context context) {
        String traceId = asString(context.get(TraceKeys.TRACE_ID));
        String spanId = asString(context.get(TraceKeys.SPAN_ID));
        if (traceId.isBlank() || spanId.isBlank()) {
            return;
        }
        Object startValue = context.get(TraceKeys.START_NANOS);
        long startNanos = startValue instanceof Long value ? value : System.nanoTime();
        long durationNanos = Math.max(0, System.nanoTime() - startNanos);

        TraceSpans spans = traces.get(traceId);
        if (spans == null) {
            // 请求已 flush，属于晚到的异步 span；单独打一行，不污染主树
            log.info("[trace] late span trace={} span={} name={} cost={}ms",
                    traceId, spanId, context.getName(), durationNanos / 1_000_000);
            return;
        }
        SpanRecord record = new SpanRecord(spanId,
                asString(context.get(TraceKeys.PARENT_SPAN_ID)),
                context.getName(),
                durationNanos / 1_000_000,
                asString(context.get(TraceKeys.STATUS)),
                describe(context.getLowCardinalityKeyValues()));
        if (!spans.add(record, properties.getTrace().getMaxSpansPerTrace())) {
            return;
        }
    }

    /** 结束一次请求：移出收集表，按配置打印整棵树。 */
    public void flush(String traceId) {
        if (traceId == null || traceId.isBlank()) {
            return;
        }
        TraceSpans spans = traces.remove(traceId);
        if (spans == null || spans.records.isEmpty()) {
            return;
        }
        List<SpanRecord> records = spans.records;
        if (properties.getTrace().isLogTree()) {
            log.info(renderTree(traceId, records, spans.dropped.get()));
        } else {
            log.info("[trace] trace={} spans={} dropped={}",
                    traceId, records.size(), spans.dropped.get());
        }
    }

    /** 把扁平的 span 列表还原成缩进树；父节点缺失的记录按根处理，避免整棵树丢失。 */
    private String renderTree(String traceId, List<SpanRecord> records, int dropped) {
        Set<String> ids = new HashSet<>();
        for (SpanRecord record : records) {
            ids.add(record.spanId());
        }
        Map<String, List<SpanRecord>> children = new HashMap<>();
        List<SpanRecord> roots = new ArrayList<>();
        for (SpanRecord record : records) {
            if (record.parentSpanId().isBlank() || !ids.contains(record.parentSpanId())) {
                roots.add(record);
            } else {
                children.computeIfAbsent(record.parentSpanId(), key -> new ArrayList<>()).add(record);
            }
        }
        Comparator<SpanRecord> order = Comparator.comparing(SpanRecord::spanId);
        roots.sort(order);
        children.values().forEach(list -> list.sort(order));

        StringBuilder tree = new StringBuilder(256);
        tree.append("[trace] ").append(traceId)
                .append(" spans=").append(records.size());
        if (dropped > 0) {
            tree.append(" dropped=").append(dropped);
        }
        tree.append('\n');
        for (int i = 0; i < roots.size(); i++) {
            appendNode(tree, roots.get(i), children, "", i == roots.size() - 1);
        }
        return tree.toString();
    }

    /** 递归渲染一个节点及其子节点；isLast 决定用 └─ 还是 ├─。 */
    private void appendNode(StringBuilder tree, SpanRecord record,
                            Map<String, List<SpanRecord>> children, String prefix, boolean isLast) {
        tree.append(prefix).append(isLast ? "└─ " : "├─ ")
                .append(record.spanId()).append(' ').append(record.name())
                .append(' ').append(record.costMs()).append("ms ")
                .append(record.status());
        if (!record.attributes().isBlank()) {
            tree.append(" [").append(record.attributes()).append(']');
        }
        tree.append('\n');
        List<SpanRecord> next = children.getOrDefault(record.spanId(), List.of());
        String childPrefix = prefix + (isLast ? "   " : "│  ");
        for (int i = 0; i < next.size(); i++) {
            appendNode(tree, next.get(i), children, childPrefix, i == next.size() - 1);
        }
    }

    /** 只保留有限个属性，且跳过空值，避免日志行过长。 */
    private String describe(KeyValues keyValues) {
        if (keyValues == null) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        int count = 0;
        for (KeyValue keyValue : keyValues) {
            if (count++ >= 6) {
                text.append(",...");
                break;
            }
            if (!text.isEmpty()) {
                text.append(',');
            }
            text.append(keyValue.getKey()).append('=').append(keyValue.getValue());
        }
        return text.toString();
    }

    /** 类型安全的字符串读取，避免每个调用点重复判空。 */
    private String asString(Object value) {
        return value instanceof String text ? text : "";
    }

    /** 单次请求的收集容器。 */
    private static final class TraceSpans {
        private final List<SpanRecord> records = new ArrayList<>();
        private final AtomicInteger rootSequence = new AtomicInteger();
        private final AtomicInteger dropped = new AtomicInteger();

        /** 追加 span；超过上限返回 false 并计数，避免无界增长。 */
        private synchronized boolean add(SpanRecord record, int maxSpans) {
            if (records.size() >= maxSpans) {
                dropped.incrementAndGet();
                return false;
            }
            records.add(record);
            return true;
        }
    }

    /** 单个 span 的不可变记录，供树渲染使用。 */
    private record SpanRecord(String spanId, String parentSpanId, String name,
                              long costMs, String status, String attributes) {
    }
}
