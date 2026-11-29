package com.levin.commons.distributedlock;

/** 分布式锁后端或释放操作失败。 */
public class LockBackendException extends RuntimeException {
    public LockBackendException(String message, Throwable cause) { super(message, cause); }
}
