package com.example.langchain4j.common.trace;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import org.springframework.stereotype.Component;

/**
 * span 结束处理器：把 Observation 的生命周期事件转成树节点。
 *
 * 只处理带 spanId 的上下文，避免把 Spring 自己创建的 HTTP/JDBC 观测混进业务树；
 * 异常在 onError 里标记状态，在 onStop 里统一落记录，保证失败和成功走同一条路径。
 */
@Component
public class TraceSpanHandler implements ObservationHandler<Observation.Context> {

    private final TraceCollector collector;

    /**
     * 创建业务 span 处理器。
     *
     * Spring Boot 构建 ObservationRegistry 时会自动收集并注册 ObservationHandler Bean；
     * 这里不再反向注入注册表，避免处理器与注册表形成循环依赖。
     *
     * @param collector span 结束后负责记录数据的收集器
     */
    public TraceSpanHandler(TraceCollector collector) {
        this.collector = collector;
    }

    /** 只处理本系统创建的 span；外部观测没有 spanId，交给它们自己的处理器。 */
    @Override
    public boolean supportsContext(Observation.Context context) {
        return context.get(TraceKeys.SPAN_ID) != null;
    }

    /** 标记失败状态；异常对象已由 Observation 放进上下文，耗时和落库仍由 onStop 统一处理。 */
    @Override
    public void onError(Observation.Context context) {
        context.put(TraceKeys.STATUS, "ERROR");
    }

    /** span 结束时写入收集器，请求结束后由 TraceCollector.flush 打树。 */
    @Override
    public void onStop(Observation.Context context) {
        collector.record(context);
    }
}
