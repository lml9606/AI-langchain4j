package com.example.langchain4j.common.trace;

/**
 * trace 上下文键常量。
 *
 * Observation.Context 本身是一个 Map，span 的标识、父子关系、状态和开始时间都放在这里，
 * 由日志处理器在 span 结束时统一取出，避免每个埋点各自维护一套字段。
 */
public final class TraceKeys {

    /** 本次请求的 traceId，与日志 MDC 中的值一致。 */
    public static final String TRACE_ID = "trace.id";
    /** 当前 span 的 ID，层级式（0、0.1、0.1.2），父子关系直接编码在字符串里。 */
    public static final String SPAN_ID = "span.id";
    /** 父 span 的 ID；根 span 没有该键。 */
    public static final String PARENT_SPAN_ID = "span.parent";
    /** 子 span 序号计数器，保证同一父节点下的兄弟 ID 不重复。 */
    public static final String CHILD_SEQ = "span.childSeq";
    /** span 状态：OK / ERROR。 */
    public static final String STATUS = "span.status";
    /** span 开始时间（System.nanoTime），结束时用于计算耗时。 */
    public static final String START_NANOS = "span.startNanos";
    /** 日志 MDC 里的 spanId 键名，日志 pattern 用 %X{spanId} 输出。 */
    public static final String MDC_SPAN_ID = "spanId";

    private TraceKeys() {
    }
}
