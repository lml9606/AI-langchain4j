package com.example.langchain4j.common.concurrent;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 请求级 deadline 单测：验证“取配置与剩余预算的较小值”和耗尽的判定。
 *
 * 这是超时分层的核心语义：每个调用自己的超时不能超过整轮剩余预算，
 * 否则前面的节点花多了，后面的调用仍然会跑满自己的配置。
 */
class RequestDeadlineTest {

    /** 每个用例后清理线程本地值，避免测试之间互相影响。 */
    @AfterEach
    void clear() {
        RequestDeadline.clear();
    }

    /** 未设置 deadline 时（定时任务、单测）直接使用调用方自己的配置。 */
    @Test
    void usesFallbackWhenNoDeadline() {
        assertThat(RequestDeadline.remainingMs(20_000)).isEqualTo(20_000);
    }

    /** 剩余预算小于配置值时，取剩余预算。 */
    @Test
    void shrinksToRemainingBudget() {
        RequestDeadline.set(System.currentTimeMillis() + 5_000);

        assertThat(RequestDeadline.remainingMs(20_000)).isBetween(1L, 5_000L);
    }

    /** 剩余预算大于配置值时，仍使用配置值，避免下游调用超出自己的安全上限。 */
    @Test
    void keepsConfiguredValueWhenBudgetIsLarger() {
        RequestDeadline.set(System.currentTimeMillis() + 60_000);

        assertThat(RequestDeadline.remainingMs(20_000)).isEqualTo(20_000);
    }

    /** 预算耗尽时返回非正数，调用方据此快速失败。 */
    @Test
    void returnsNonPositiveWhenExpired() {
        RequestDeadline.set(System.currentTimeMillis() - 1);

        assertThat(RequestDeadline.remainingMs(20_000)).isLessThanOrEqualTo(0);
    }

    /** 清理后恢复正常 fallback 语义，防止线程复用串预算。 */
    @Test
    void clearRestoresFallback() {
        RequestDeadline.set(System.currentTimeMillis() + 1_000);
        RequestDeadline.clear();

        assertThat(RequestDeadline.remainingMs(20_000)).isEqualTo(20_000);
    }
}
