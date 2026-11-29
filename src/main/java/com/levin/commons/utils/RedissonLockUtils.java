package com.levin.commons.utils;

import lombok.SneakyThrows;
import org.redisson.api.RLock;

import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;


/**
 * @author llw
 */
public abstract class RedissonLockUtils {

    /**
     * 锁定并执行任务, 如果任务没有执行，返回 null
     *
     * @param lock
     * @param maxTimeout
     * @param task
     * @param <R>
     * @return 如果没有执行，返回 null
     * @throws Exception
     */
    public static <R> R tryLockAndDoTask(RLock lock, long maxTimeout, Callable<R> task) throws Exception {

        if (task == null) {
            return null;
        }

        //Redisson 自动续租看门狗机制
//        lockWatchdogTimeout（监控锁的看门狗超时，单位：毫秒）
//        默认值：30000
//        监控锁的看门狗超时时间单位为毫秒。该参数只适用于分布式锁的加锁请求中未明确使用leaseTimeout参数的情况。

        //分布式锁，不设定租借时间，由看门狗超机制自动续租

        // 每次调用都必须实际获取一次，包括当前线程已持有锁的重入情况。
        boolean acquired;
        try {
            acquired = maxTimeout > 0
                    ? lock.tryLock(maxTimeout, TimeUnit.MILLISECONDS)
                    : lock.tryLock();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        }
        if (!acquired) {
            return null;
        }

        try {
            return task.call();
        } finally {
            // Redisson 同步调用会响应已设置的中断标志；清理后再释放，并恢复中断状态。
            boolean interrupted = Thread.interrupted();
            try {
                // 锁可能已过期，只释放当前线程仍持有的锁。
                if (lock.isHeldByCurrentThread()) {
                    lock.unlock();
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }

    public static <R> R tryLockAndDoTask(final RLock lock, Callable<R> task) throws Exception {
        return tryLockAndDoTask(lock, 0, task);
    }

    /**
     * 尝试锁定并执行任务
     * <p>
     * 如果没有得到锁则立刻返回，放弃执行任务
     *
     * @param lock
     * @param task
     * @return Boolean true 表示获锁并执行任务, false 或是 null 表示没有获锁
     */
    @SneakyThrows
    public static Boolean tryLockAndDoTask(final RLock lock, Runnable task) {
        return tryLockAndDoTask(lock, () -> {
            task.run();
            return true;
        });
    }

    @SneakyThrows
    public static Boolean tryLockAndDoTask(final RLock lock, long maxTimeout, Runnable task) {
        return tryLockAndDoTask(lock, maxTimeout, () -> {
            task.run();
            return true;
        });
    }
}
