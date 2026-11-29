package com.levin.commons.distributedlock;

/** 在指定时间内未获取到锁。 */
public class LockAcquireException extends RuntimeException {
    public LockAcquireException(String remark) { super(remark); }
}
