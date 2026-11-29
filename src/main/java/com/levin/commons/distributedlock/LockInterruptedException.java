package com.levin.commons.distributedlock;

/** 等待锁时线程被中断。 */
public class LockInterruptedException extends RuntimeException {
    public LockInterruptedException(InterruptedException cause) { super("获取分布式锁时线程被中断", cause); }
    public LockInterruptedException(String context, InterruptedException cause) { super("获取分布式锁时线程被中断：" + context, cause); }
}
