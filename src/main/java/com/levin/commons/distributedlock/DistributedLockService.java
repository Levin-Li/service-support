package com.levin.commons.distributedlock;

import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.concurrent.TimeUnit;

/** 编程式锁入口；返回的句柄必须在获得锁的线程关闭。 */
public final class DistributedLockService {
    private static final Logger log = LoggerFactory.getLogger(DistributedLockService.class);
    private final RedissonClient client;
    public DistributedLockService(RedissonClient client) { this.client = client; }

    public Handle acquire(String key, long acquireTimeout, long expire, TimeUnit unit, String remark) {
        if (key == null || key.isBlank() || unit == null || expire <= 0
                || unit.toMillis(expire) <= 1) {
            throw new IllegalArgumentException("锁键、等待时间或租期无效（租期换算后必须大于 1 毫秒）");
        }
        RLock lock;
        try { lock = client.getLock(key); }
        catch (RuntimeException e) { throw new LockBackendException("获取分布式锁对象失败", e); }
        if (Thread.currentThread().isInterrupted()) {
            throw new LockInterruptedException(new InterruptedException("获取锁被中断"));
        }
        try {
            long wait = acquireTimeout <= 0 || unit.toMillis(acquireTimeout) == 0 ? 0 : acquireTimeout;
            if (lock.tryLock(wait, expire, unit)) return new Handle(lock);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LockInterruptedException(e);
        } catch (RuntimeException e) {
            throw new LockBackendException("获取分布式锁失败", e);
        }
        throw new LockAcquireException(remark == null || remark.isBlank() ? "操作正在进行中，请稍后重试" : remark);
    }

    public static final class Handle implements AutoCloseable {
        private final RLock lock;
        private final Thread owner = Thread.currentThread();
        private boolean closed;
        private Handle(RLock lock) { this.lock = lock; }
        @Override public void close() {
            if (Thread.currentThread() != owner) throw new IllegalStateException("锁必须由获取线程释放");
            if (closed) return;
            try {
                if (lock.isHeldByCurrentThread()) {
                    lock.unlock();
                } else {
                    log.warn("释放分布式锁时当前线程已不再持有锁，锁可能已过期；业务执行结果需检查");
                }
                closed = true;
            } catch (RuntimeException e) {
                throw new LockBackendException("释放分布式锁失败", e);
            }
        }
    }
}
