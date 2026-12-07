package com.example.langchain4j.config;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.context.ContextRegistry;
import io.micrometer.context.ContextSnapshotFactory;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.TaskDecorator;
import org.springframework.core.task.support.ContextPropagatingTaskDecorator;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * 线程池配置：按用途隔离 agentExecutor、llmExecutor、knowledgeImportExecutor、
 * toolExecutorPool 和 summaryExecutor。
 *
 * 隔离原因：
 *
 * - agentExecutor 与 HTTP 线程池隔离，图执行慢任务不拖垮 Web 层；
 * - llmExecutor 与 agentExecutor 隔离：图线程会同步等待 LLM 结果（带超时控制），
 *       共用一池时高并发下两者相互等待形成准死锁（详见 llmExecutor Bean 注释）；
 * - summaryExecutor 单线程：摘要任务不阻塞主链路、可丢弃，下轮装配按幂等锚点续跑。
 *
 * 共性：有界队列 + 拒绝策略（防内存打爆）、优雅停机（配合 server.shutdown=graceful）、
 * 上下文传递（ContextPropagatingTaskDecorator 统一复制 MDC、Observation 和登录用户上下文）、
 * 容量 Gauge（供告警规则监测线程池饱和）。
 */
@Slf4j
@Configuration
public class AsyncConfig {

    /** 上下文快照工厂：由 ContextRegistry 构建，供所有线程池共享。 */
    private final ContextSnapshotFactory contextSnapshotFactory;

    /**
     * 注入跨线程上下文注册表，构建快照工厂。
     *
     * 工厂在启动期构建一次即可，内部线程安全；每次提交任务时用它抓取当前线程快照。
     */
    public AsyncConfig(ContextRegistry contextRegistry) {
        this.contextSnapshotFactory = ContextSnapshotFactory.builder()
                .contextRegistry(contextRegistry)
                .build();
    }

    @Bean("agentExecutor")
    public ThreadPoolTaskExecutor agentExecutor(AgentProperties properties, MeterRegistry registry) {
        AgentProperties.Executor exec = properties.getExecutor();
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(exec.getCorePoolSize());
        executor.setMaxPoolSize(exec.getMaxPoolSize());
        executor.setQueueCapacity(exec.getQueueCapacity());
        executor.setKeepAliveSeconds(exec.getKeepAliveSeconds());
        executor.setThreadNamePrefix("agent-exec-");
        executor.setTaskDecorator(contextTaskDecorator());
        // 拒绝策略：队列满抛异常 → service 捕获转业务错误码，而不是无限等待
        executor.setRejectedExecutionHandler(abortPolicy("agent executor overloaded, queue full"));
        // 优雅停机：等待在途任务收尾
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        executor.initialize();
        registerExecutorMetrics("agent", executor, registry);
        return executor;
    }

    /**
     * LLM 调用专用线程池：与图执行线程池隔离。
     *
     * 隔离原因：图执行线程会同步等待 LLM 结果（LlmGateway 的调用超时控制），
     * 若 LLM 任务与图执行共用同一池，高并发下图线程占满线程池、LLM 任务在队列排队，
     * 两者相互等待形成准死锁，只能靠超时兜底；独立池后图线程等待不影响 LLM 任务执行。
     * 合理并发数 ≈ LLM 配额(QPS) × 平均响应秒数（利特尔法则），按实际配额调优。
     */
    @Bean("llmExecutor")
    public ThreadPoolTaskExecutor llmExecutor(AgentProperties properties, MeterRegistry registry) {
        AgentProperties.LlmExecutor exec = properties.getLlmExecutor();
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(exec.getCorePoolSize());
        executor.setMaxPoolSize(exec.getMaxPoolSize());
        executor.setQueueCapacity(exec.getQueueCapacity());
        executor.setKeepAliveSeconds(exec.getKeepAliveSeconds());
        executor.setThreadNamePrefix("llm-exec-");
        executor.setTaskDecorator(contextTaskDecorator());
        // 拒绝策略：队列满抛异常 → LlmGateway 重试/熔断兜底
        executor.setRejectedExecutionHandler(abortPolicy("llm executor overloaded, queue full"));
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        executor.initialize();
        registerExecutorMetrics("llm", executor, registry);
        return executor;
    }

    /**
     * 知识导入线程池：批量导入逐篇并行执行专用，与图执行/LLM/摘要池隔离。
     *
     * 隔离原因：导入任务含切分 + 逐块嵌入（本地 Ollama）+ 批量落库，单篇可耗时数秒到数十秒，
     * 若与图执行共用池会挤占对话链路；独立池后批量导入只受自身队列约束。
     * 拒绝策略：队列满抛异常转业务错误（用户可重试），不静默丢弃。
     */
    @Bean("knowledgeImportExecutor")
    public ThreadPoolTaskExecutor knowledgeImportExecutor(AgentProperties properties, MeterRegistry registry) {
        AgentProperties.KnowledgeImport exec = properties.getKnowledgeImport();
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(exec.getCorePoolSize());
        executor.setMaxPoolSize(exec.getMaxPoolSize());
        executor.setQueueCapacity(exec.getQueueCapacity());
        executor.setKeepAliveSeconds(exec.getKeepAliveSeconds());
        executor.setThreadNamePrefix("knowledge-import-");
        executor.setTaskDecorator(contextTaskDecorator());
        executor.setRejectedExecutionHandler(abortPolicy("knowledge import executor overloaded, queue full"));
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        executor.initialize();
        registerExecutorMetrics("knowledgeImport", executor, registry);
        return executor;
    }

    /**
     * 工具执行线程池：隔离工具调用（HTTP/DB）与图执行线程。
     * 工具超时由 ToolExecutor 控制，队列满抛异常转为结构化失败结果。
     * bean 名带 Pool 后缀：toolExecutor 已被 {@code ToolExecutor} 业务类占用（@Service 默认 bean 名）。
     */
    @Bean("toolExecutorPool")
    public ThreadPoolTaskExecutor toolExecutorPool(AgentProperties properties, MeterRegistry registry) {
        AgentProperties.Tool.ExecutorConfig exec = properties.getTool().getExecutor();
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(exec.getCorePoolSize());
        executor.setMaxPoolSize(exec.getMaxPoolSize());
        executor.setQueueCapacity(exec.getQueueCapacity());
        executor.setKeepAliveSeconds(exec.getKeepAliveSeconds());
        executor.setThreadNamePrefix("tool-exec-");
        executor.setTaskDecorator(contextTaskDecorator());
        executor.setRejectedExecutionHandler(abortPolicy("tool executor overloaded, queue full"));
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        executor.initialize();
        registerExecutorMetrics("tool", executor, registry);
        return executor;
    }

    /**
     * 上下文传递装饰器：HTTP 线程的 traceId（MDC）与登录身份（UserContext）随任务带入工作线程。
     * 身份透传的必要性：图执行线程池内的知识检索按当前用户做数据隔离，
     * 不透传时图内检索会退化为“匿名仅见公共库”。
     */
    /**
     * 跨线程上下文装饰器。
     *
     * 交给 Spring 的 ContextPropagatingTaskDecorator 统一处理：
     * MDC（日志 traceId）、Observation（span 父子）、UserContext（用户隔离）
     * 都由 ContextRegistry 里注册的访问器负责抓取与还原，避免每个线程池各写一份拷贝逻辑。
     *
     * 注意：它只在 execute() 路径生效；submit() 会绕过装饰器，需要在提交处用
     * ContextSnapshot 手动包裹。
     */
    private TaskDecorator contextTaskDecorator() {
        return new ContextPropagatingTaskDecorator(contextSnapshotFactory);
    }

    /** 拒绝策略：队列满抛异常（带自定义信息），由调用方捕获转业务错误码，而不是无限等待 */
    private RejectedExecutionHandler abortPolicy(String message) {
        return new ThreadPoolExecutor.AbortPolicy() {
            @Override
            public void rejectedExecution(Runnable r, ThreadPoolExecutor e) {
                throw new RejectedExecutionException(message);
            }
        };
    }

    /**
     * 摘要线程池：段摘要异步生成专用，与图执行线程池隔离。
     *
     * 多线程提高跨会话吞吐；同一话题段的串行由 SummaryService 的 StripedExecutor 保证。
     * 任务可丢弃：队列满时计数并丢弃，下轮靠 covered_message_id 幂等续跑。
     */
    @Bean("summaryExecutor")
    public ThreadPoolTaskExecutor summaryExecutor(AgentProperties properties, MeterRegistry registry) {
        return backgroundExecutor("summary", properties.getSummaryExecutor(), registry);
    }

    /**
     * 长期记忆抽取线程池：与摘要任务分开，避免两类后台 LLM 调用互相排队。
     *
     * 多线程提高每轮抽取的吞吐；同一用户的串行由 UserMemoryService 的 StripedExecutor 保证。
     */
    @Bean("memoryExecutor")
    public ThreadPoolTaskExecutor memoryExecutor(AgentProperties properties, MeterRegistry registry) {
        return backgroundExecutor("memory", properties.getMemoryExecutor(), registry);
    }

    /**
     * 后台任务池公共装配：配置化线程数、上下文透传、丢弃计数。
     *
     * 与对话链路一致地带 TaskDecorator，保证摘要日志也有 traceId；
     * 队列满时计数而不是静默丢弃，便于观察后台积压。
     */
    private ThreadPoolTaskExecutor backgroundExecutor(String name,
                                                      AgentProperties.BackgroundExecutor config,
                                                      MeterRegistry registry) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(config.getCorePoolSize());
        executor.setMaxPoolSize(config.getMaxPoolSize());
        executor.setQueueCapacity(config.getQueueCapacity());
        executor.setKeepAliveSeconds(config.getKeepAliveSeconds());
        executor.setThreadNamePrefix(name + "-exec-");
        executor.setTaskDecorator(contextTaskDecorator());
        executor.setRejectedExecutionHandler((r, e) -> {
            registry.counter("agent.executor.rejected", "pool", name).increment();
            log.warn("[{}] executor overloaded, drop task", name);
        });
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        executor.initialize();
        registerExecutorMetrics(name, executor, registry);
        return executor;
    }

    /** 注册线程池容量指标（initialize 之后 ThreadPoolExecutor 才可用）；prefix 区分不同线程池的指标名 */
    private void registerExecutorMetrics(String prefix, ThreadPoolTaskExecutor executor, MeterRegistry registry) {
        Gauge.builder(prefix + ".executor.queue.depth", executor,
                        e -> e.getThreadPoolExecutor().getQueue().size())
                .description("线程池队列中等待的任务数")
                .register(registry);
        Gauge.builder(prefix + ".executor.active.threads", executor,
                        e -> e.getThreadPoolExecutor().getActiveCount())
                .description("线程池活跃线程数")
                .register(registry);
        Gauge.builder(prefix + ".executor.pool.size", executor,
                        e -> e.getThreadPoolExecutor().getPoolSize())
                .description("线程池当前线程数")
                .register(registry);
        // 队列容量是静态配置值，注册为常量 Gauge 供告警规则计算饱和度
        Gauge.builder(prefix + ".executor.queue.capacity", executor,
                        e -> e.getThreadPoolExecutor().getQueue().remainingCapacity()
                                + e.getThreadPoolExecutor().getQueue().size())
                .description("线程池队列容量")
                .register(registry);
    }
}
