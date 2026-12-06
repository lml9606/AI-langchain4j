package com.example.langchain4j.common.concurrent;

/**
 * 请求级 deadline：一次对话允许占用的总时长，向下传递给模型和工具调用。
 *
 * 解决的问题：每个调用都有自己的超时，但“每个都合法”不等于“整体合法”。
 * 10 次调用各 20 秒，加起来就是 200 秒。deadline 把剩余预算传给下游，
 * 让靠后的调用自动收紧，避免总耗时超出用户可接受范围。
 *
 * 线程边界：deadline 只在“处理本轮请求的线程”上有效，不注册到 ContextRegistry，
 * 因此不会被异步任务（摘要、记忆抽取）继承；那些后台任务有自己的节奏，不应被请求预算截断。
 */
public final class RequestDeadline {

    private static final ThreadLocal<Long> DEADLINE_MILLIS = new ThreadLocal<>();

    private RequestDeadline() {
    }

    /** 设置本轮请求的绝对截止时间（System.currentTimeMillis 口径）。 */
    public static void set(long deadlineMillis) {
        DEADLINE_MILLIS.set(deadlineMillis);
    }

    /** 清理线程本地 deadline；必须在 finally 调用，防止线程复用串预算。 */
    public static void clear() {
        DEADLINE_MILLIS.remove();
    }

    /**
     * 计算本次调用可用的超时。
     *
     * 未设置 deadline（定时任务、单测）时直接返回 fallback；
     * 已设置时取“配置值”和“剩余预算”的较小者。
     *
     * @param fallbackMs 该调用自身配置的超时
     * @return 实际可用超时；可能 <= 0，表示预算已耗尽，调用方应直接失败
     */
    public static long remainingMs(long fallbackMs) {
        Long deadline = DEADLINE_MILLIS.get();
        if (deadline == null) {
            return Math.max(1, fallbackMs);
        }
        return Math.min(fallbackMs, deadline - System.currentTimeMillis());
    }
}
