package com.example.langchain4j.common.filter;

import com.example.langchain4j.common.util.TraceIdUtil;
import com.example.langchain4j.common.trace.TraceCollector;
import com.example.langchain4j.common.trace.TraceSpan;
import com.example.langchain4j.common.trace.TraceSupport;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.ServletException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.annotation.Order;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * TraceId 过滤器：为每个 HTTP 请求生成/透传 traceId，并打一行请求访问日志。
 *
 * - 上游已带 X-Trace-Id 则透传（跨服务串联），否则新生成；
 * - 写入 SLF4J MDC，配合 logback pattern 中的 %X{traceId} 输出到每条日志；
 * - 响应头回写 X-Trace-Id，客户端报障时可凭此定位日志；
 * - 同时开启根 span：图线程通过上下文快照继承，所有节点挂在这棵树下；
 * - 请求结束打访问日志（方法/路径/状态/耗时），仅限 /api/ 前缀，探针与静态资源不产生噪音；
 * - 请求结束打印 span 树并清理 MDC，防止线程池复用导致 traceId 串号。
 *
 * 注意：MDC 是线程本地变量，图执行线程池中的日志由
 * {@code AsyncConfig} 的 TaskDecorator 负责传递 MDC 上下文。
 */
@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class TraceIdFilter extends OncePerRequestFilter {

    public static final String HEADER_TRACE_ID = "X-Trace-Id";

    /** 访问日志只打 API 请求：actuator 探针（每几十秒一次）与静态资源不刷屏 */
    private static final String API_PREFIX = "/api/";

    private final TraceSupport traceSupport;
    private final TraceCollector traceCollector;

    /** 注入 span 创建入口与收集器；过滤器本身无状态，可安全复用。 */
    public TraceIdFilter(TraceSupport traceSupport, TraceCollector traceCollector) {
        this.traceSupport = traceSupport;
        this.traceCollector = traceCollector;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain)
            throws ServletException, IOException {
        String incoming = request.getHeader(HEADER_TRACE_ID);
        String traceId = (incoming != null && !incoming.isBlank())
                ? incoming
                : TraceIdUtil.generate();
        TraceIdUtil.set(traceId);
        response.setHeader(HEADER_TRACE_ID, traceId);

        // 步骤1：只有 /api 请求建树；actuator 探针和静态资源不产生 trace 噪音
        boolean traced = request.getRequestURI().startsWith(API_PREFIX);
        if (traced) {
            traceCollector.open(traceId);
        }
        TraceSpan root = traced ? traceSupport.startSpan("agent.chat") : null;
        long start = System.currentTimeMillis();
        try {
            if (root != null) {
                root.tag("http.method", request.getMethod()).tag("http.uri", request.getRequestURI());
            }
            try {
                filterChain.doFilter(request, response);
            } catch (IOException | ServletException | RuntimeException e) {
                // 步骤2：请求失败也要落在树上，便于区分“业务失败”和“链路失败”
                if (root != null) {
                    root.error(e);
                }
                throw e;
            } finally {
                // 步骤3：先打访问日志（此时 MDC 还在），根 span 退出后统一输出整棵树
                if (traced) {
                    log.info("[http] {} {} status={} cost={}ms",
                            request.getMethod(), request.getRequestURI(),
                            response.getStatus(), System.currentTimeMillis() - start);
                }
            }
        } finally {
            // 根 span 关闭后再 flush，保证树里能拿到根节点
            if (root != null) {
                root.close();
            }
            if (traced) {
                traceCollector.flush(traceId);
            }
            TraceIdUtil.clear();
        }
    }
}
