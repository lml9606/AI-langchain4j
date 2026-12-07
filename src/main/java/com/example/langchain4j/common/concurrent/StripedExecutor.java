package com.example.langchain4j.common.concurrent;

import java.util.concurrent.locks.ReentrantLock;

/**
 * 按 key 串行、不同 key 并行的条带锁执行器。
 *
 * 用途：后台任务（摘要、记忆抽取）需要多线程提高吞吐，但同一个业务键不能并发。
 * 例如同一个话题段的摘要不能同时跑两份，否则会重复压缩、互相覆盖锚点；
 * 同一个用户的记忆抽取不能并发，否则合并逻辑会出现读-改-写竞争。
 *
 * 实现用固定数量的条带锁：同一个 key 永远映射到同一把锁，不同 key 大概率不冲突。
 * 极端情况下两个无关 key 落在同一条带会短暂互等，这是用简单换精确的取舍。
 *
 * 线程安全：本身无状态，锁数组在构造后只读。
 */
public final class StripedExecutor {

    private final ReentrantLock[] locks;

    /** 构建指定条带数的执行器；条带越多冲突越少，内存开销可忽略。 */
    public StripedExecutor(int stripes) {
        int size = Math.max(1, stripes);
        this.locks = new ReentrantLock[size];
        for (int i = 0; i < size; i++) {
            this.locks[i] = new ReentrantLock();
        }
    }

    /**
     * 按 key 串行执行任务。
     *
     * @param key  业务键（对话段、用户 ID 等）；null 按 0 处理
     * @param task 待执行任务
     */
    public void run(String key, Runnable task) {
        ReentrantLock lock = lockFor(key);
        lock.lock();
        try {
            task.run();
        } finally {
            lock.unlock();
        }
    }

    /** 同一 key 的哈希稳定，保证总是落到同一把锁。 */
    private ReentrantLock lockFor(String key) {
        int hash = key == null ? 0 : key.hashCode();
        return locks[Math.floorMod(hash, locks.length)];
    }
}
