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
        return acquire(key, acquireTimeout, expire, unit, remark, null);
    }

    Handle acquire(String key, long acquireTimeout, long expire, TimeUnit unit, String remark, String method) {
        String businessRemark = remark == null || remark.isBlank() ? "操作正在进行中，请稍后重试" : remark;
        String context = "业务=" + businessRemark + "，锁标识=" + key + (method == null ? "" : "，方法=" + method);
        if (key == null || key.isBlank() || unit == null || (expire != -1 && (expire <= 0
                || unit.toMillis(expire) <= 1))) {
            throw new IllegalArgumentException("锁键、等待时间或租期无效（-1 表示自动续期，固定租期换算后必须大于 1 毫秒）：" + context);
        }
        RLock lock;
        try { lock = client.getLock(key); }
        catch (RuntimeException e) { throw new LockBackendException("获取分布式锁对象失败：" + context, e); }
        if (Thread.currentThread().isInterrupted()) {
            throw new LockInterruptedException(context, new InterruptedException("获取锁被中断"));
        }
        try {
            long wait = acquireTimeout <= 0 || unit.toMillis(acquireTimeout) == 0 ? 0 : acquireTimeout;
            boolean acquired = expire == -1 ? lock.tryLock(wait, unit) : lock.tryLock(wait, expire, unit);
            if (acquired) return new Handle(lock, context);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LockInterruptedException(context, e);
        } catch (RuntimeException e) {
            throw new LockBackendException("获取分布式锁失败：" + context, e);
        }
        throw new LockAcquireException("获取分布式锁失败：" + context);
    }

    public static final class Handle implements AutoCloseable {
        private final RLock lock;
        private final String context;
        private boolean closed;
        private Handle(RLock lock, String context) { this.lock = lock; this.context = context; }
        @Override public void close() {
            if (closed) return;
            boolean interrupted = Thread.interrupted();
            try {
                if (lock.isHeldByCurrentThread()) {
                    lock.unlock();
                    closed = true;
                } else {
                    log.warn("释放分布式锁时当前线程已不再持有锁，锁可能已过期；业务执行结果需检查：{}", context);
                }
            } catch (RuntimeException e) {
                throw new LockBackendException("释放分布式锁失败：" + context, e);
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }
}
