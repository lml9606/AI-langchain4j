package com.example.langchain4j.common.concurrent;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 条带锁单测：验证同一 key 串行、不同 key 可以并行。
 *
 * 这两个性质是摘要/记忆多线程化的前提：吞吐上去的同时，同一业务键不能并发。
 */
class StripedExecutorTest {

    /** 同一个 key 的多个任务不能同时执行。 */
    @Test
    void serializesSameKey() throws Exception {
        StripedExecutor striped = new StripedExecutor(16);
        AtomicInteger running = new AtomicInteger();
        AtomicInteger maxRunning = new AtomicInteger();
        Runnable task = () -> {
            maxRunning.accumulateAndGet(running.incrementAndGet(), Math::max);
            try {
                Thread.sleep(60);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                running.decrementAndGet();
            }
        };

        ExecutorService pool = Executors.newFixedThreadPool(5);
        try {
            List<? extends Future<?>> futures = IntStream.range(0, 5)
                    .mapToObj(i -> pool.submit(() -> striped.run("same-key", task)))
                    .toList();
            for (Future<?> future : futures) {
                future.get(5, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(maxRunning.get()).isEqualTo(1);
    }

    /** 不同 key 落在不同条带时可以并行执行。 */
    @Test
    void allowsDifferentKeysToRunConcurrently() throws Exception {
        StripedExecutor striped = new StripedExecutor(16);
        CountDownLatch bothStarted = new CountDownLatch(2);
        AtomicBoolean overlapped = new AtomicBoolean(false);
        Runnable task = () -> {
            bothStarted.countDown();
            try {
                if (bothStarted.await(2, TimeUnit.SECONDS)) {
                    overlapped.set(true);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> first = pool.submit(() -> striped.run("key-a", task));
            Future<?> second = pool.submit(() -> striped.run("key-b", task));
            first.get(5, TimeUnit.SECONDS);
            second.get(5, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertThat(overlapped).isTrue();
    }
}
