package com.levin.commons.distributedlock;

import io.swagger.v3.oas.annotations.Operation;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.lang.reflect.Proxy;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

class DistributedLockTest {
    @Test void bootAutomaticallyLoadsWhenClientIsPresent() {
        try (var context = new SpringApplicationBuilder(BootApp.class)
                .web(WebApplicationType.NONE)
                .initializers(application -> ((org.springframework.context.support.GenericApplicationContext) application)
                        .registerBean(RedissonClient.class, () -> client(lock(new AtomicInteger(), false, new AtomicInteger()), new AtomicReference<>())))
                .run()) {
            assertEquals(1, context.getBeansOfType(DistributedLockService.class).size());
        }
    }

    @Test void bootDoesNotLoadWithoutRedissonClient() {
        try (var context = new SpringApplicationBuilder(BootApp.class).web(WebApplicationType.NONE).run()) {
            assertTrue(context.getBeansOfType(DistributedLockService.class).isEmpty());
        }
    }

    @Test void bootLoadsAfterClientAutoConfigurationAndAppliesAdvisor() {
        try (var context = new SpringApplicationBuilder(BootWithAutoClient.class).web(WebApplicationType.NONE).run()) {
            assertEquals(1, context.getBeansOfType(DistributedLockService.class).size());
            assertThrows(LockAcquireException.class, () -> context.getBean(Example.class).pay(1L, 2L));
        }
    }

    @Test void followsRedissonBootAutoConfigurations() {
        var after = DistributedLockConfiguration.class.getAnnotation(AutoConfiguration.class).afterName();
        assertTrue(java.util.List.of(after).contains("org.redisson.spring.starter.RedissonAutoConfigurationV4"));
        assertTrue(java.util.List.of(after).contains("org.redisson.spring.starter.RedissonAutoConfigurationV2"));
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class BootApp { }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @ImportAutoConfiguration(TestClientAutoConfiguration.class)
    static class BootWithAutoClient {
        @Bean Example testLockedExample() { return new Example(); }
    }

    @AutoConfiguration(before = DistributedLockConfiguration.class)
    static class TestClientAutoConfiguration {
        @Bean RedissonClient testRedissonClient() {
            return client(lock(new AtomicInteger(), false, new AtomicInteger()), new AtomicReference<>());
        }
    }

    @Test void attemptsOnceAndUsesFixedLease() {
        AtomicInteger attempts = new AtomicInteger();
        RLock lock = lock(attempts, false, new AtomicInteger());
        var service = new DistributedLockService(client(lock, new AtomicReference<>()));
        var error = assertThrows(LockAcquireException.class, () -> service.acquire("key", 0, 5, TimeUnit.SECONDS, "业务备注"));
        assertTrue(error.getMessage().contains("业务备注"));
        assertTrue(error.getMessage().contains("key"));
        assertEquals(1, attempts.get());
    }

    @Test void delegatesWaitAndReleasesOnce() {
        AtomicInteger attempts = new AtomicInteger(2), releases = new AtomicInteger();
        RLock lock = lock(attempts, true, releases);
        var service = new DistributedLockService(client(lock, new AtomicReference<>()));
        try (var ignored = service.acquire("key", 200, 5, TimeUnit.SECONDS, "")) {
            assertEquals(3, attempts.get());
        }
        assertEquals(1, releases.get());
    }

    @Test void negativeTimeoutAttemptsOnce() {
        AtomicInteger attempts = new AtomicInteger();
        var service = new DistributedLockService(client(lock(attempts, false, new AtomicInteger()), new AtomicReference<>()));
        assertThrows(LockAcquireException.class, () -> service.acquire("key", -1, 5, TimeUnit.SECONDS, "业务备注"));
        assertEquals(1, attempts.get());
    }

    @Test void subMillisecondWaitAttemptsOnceAndSubMillisecondLeaseIsRejected() {
        AtomicInteger attempts = new AtomicInteger();
        var service = new DistributedLockService(client(lock(attempts, false, new AtomicInteger()), new AtomicReference<>()));
        assertThrows(LockAcquireException.class, () -> service.acquire("key", 1, 2000, TimeUnit.MICROSECONDS, "busy"));
        assertThrows(IllegalArgumentException.class, () -> service.acquire("key", 0, 1, TimeUnit.MICROSECONDS, "busy"));
        assertThrows(IllegalArgumentException.class, () -> service.acquire("key", 0, 1, TimeUnit.MILLISECONDS, "busy"));
        assertEquals(1, attempts.get());
    }

    @Test void forwardsWaitAndLeaseToRedisson() {
        RLock lock = (RLock) Proxy.newProxyInstance(RLock.class.getClassLoader(), new Class<?>[]{RLock.class}, (proxy, method, args) -> {
            if (method.getName().equals("tryLock")) {
                assertEquals(2L, args[0]);
                assertEquals(30L, args[1]);
                assertEquals(TimeUnit.SECONDS, args[2]);
                return false;
            }
            throw new UnsupportedOperationException(method.getName());
        });
        var service = new DistributedLockService(client(lock, new AtomicReference<>()));
        assertThrows(LockAcquireException.class, () -> service.acquire("key", 2, 30, TimeUnit.SECONDS, "busy"));
    }

    @Test void watchdogModeUsesRedissonOverloadWithoutFixedLease() {
        RLock lock = (RLock) Proxy.newProxyInstance(RLock.class.getClassLoader(), new Class<?>[]{RLock.class}, (proxy, method, args) -> {
            if (method.getName().equals("tryLock")) {
                assertEquals(2, args.length);
                assertEquals(3L, args[0]);
                assertEquals(TimeUnit.SECONDS, args[1]);
                return true;
            }
            if (method.getName().equals("isHeldByCurrentThread")) return true;
            if (method.getName().equals("unlock")) return null;
            throw new UnsupportedOperationException(method.getName());
        });
        var service = new DistributedLockService(client(lock, new AtomicReference<>()));
        try (var ignored = service.acquire("key", 3, -1, TimeUnit.SECONDS, "busy")) { }
        assertThrows(IllegalArgumentException.class, () -> service.acquire("key", 0, 0, TimeUnit.SECONDS, "busy"));
        assertThrows(IllegalArgumentException.class, () -> service.acquire("key", 0, -2, TimeUnit.SECONDS, "busy"));
    }

    @Test void advisorResolvesExpressionRemarksAndTransactionGuard() {
        AtomicInteger attempts = new AtomicInteger(), releases = new AtomicInteger();
        AtomicReference<String> name = new AtomicReference<>();
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(RedissonClient.class, () -> client(lock(attempts, true, releases), name));
            context.register(DistributedLockConfiguration.class, Example.class);
            context.refresh();
            Example bean = context.getBean(Example.class);
            assertThrows(LockAcquireException.class, () -> bean.pay(10L, 20L));
            assertThrows(LockAcquireException.class, () -> bean.pay(10L, 20L));
            assertEquals("ok", bean.pay(10L, 20L));
            assertEquals(1, releases.get());
            assertTrue(name.get().startsWith(":"));
            TransactionSynchronizationManager.setActualTransactionActive(true);
            try { assertThrows(IllegalStateException.class, () -> bean.pay(10L, 20L)); }
            finally { TransactionSynchronizationManager.setActualTransactionActive(false); }
        }
    }

    @Test void operationIsUsedAsFallback() {
        AtomicReference<String> name = new AtomicReference<>();
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(RedissonClient.class, () -> client(lock(new AtomicInteger(), false, new AtomicInteger()), name));
            context.register(DistributedLockConfiguration.class, Example.class);
            context.refresh();
            var error = assertThrows(LockAcquireException.class, () -> context.getBean(Example.class).pay(10L, 20L));
            assertTrue(error.getMessage().contains("订单支付"));
        }
    }

    @Test void emptyImplementationSummaryFallsBackToInterface() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(RedissonClient.class, () -> client(lock(new AtomicInteger(), false, new AtomicInteger()), new AtomicReference<>()));
            context.register(DistributedLockConfiguration.class, InterfaceExample.class);
            context.refresh();
            var error = assertThrows(LockAcquireException.class, () -> context.getBean(InterfaceContract.class).run(1L));
            assertTrue(error.getMessage().contains("接口操作"));
        }
    }

    @Test void nullOrBlankGroupExpressionDoesNotAcquireLock() {
        AtomicInteger attempts = new AtomicInteger();
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(RedissonClient.class, () -> client(lock(attempts, true, new AtomicInteger()), new AtomicReference<>()));
            context.register(DistributedLockConfiguration.class, GroupExample.class);
            context.refresh();
            GroupExample bean = context.getBean(GroupExample.class);
            assertThrows(IllegalArgumentException.class, () -> bean.run(null));
            assertThrows(IllegalArgumentException.class, () -> bean.run("  "));
            assertEquals(0, attempts.get());
        }
    }

    @Test void explicitNullSkipsBusinessAndWritesWarning() {
        Logger logger = (Logger) LoggerFactory.getLogger(DistributedLockConfiguration.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(RedissonClient.class, () -> client(lock(new AtomicInteger(), false, new AtomicInteger()), new AtomicReference<>()));
            context.register(DistributedLockConfiguration.class, NullExample.class);
            context.refresh();
            NullExample bean = context.getBean(NullExample.class);
            assertNull(bean.nullable(123L));
            assertEquals(0, bean.getCalls());
            assertTrue(appender.list.stream().anyMatch(event -> event.getLevel() == Level.WARN
                    && event.getFormattedMessage().contains("明确业务备注")
                    && event.getFormattedMessage().contains("返回默认值")));
            assertEquals(0, bean.primitive(123L));
            assertFalse(bean.boolValue(123L));
            assertEquals(0L, bean.longValue(123L));
            assertEquals(0D, bean.doubleValue(123L));
            assertEquals('\0', bean.charValue(123L));
            assertDoesNotThrow(() -> bean.noReturn(123L));
            assertEquals(0, bean.getCalls());
            assertEquals(7, appender.list.stream().filter(event -> event.getLevel() == Level.WARN).count());
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test void nullOptionDoesNotSuppressBackendOrBusinessExceptions() {
        try (var context = new AnnotationConfigApplicationContext()) {
            RLock badLock = (RLock) Proxy.newProxyInstance(RLock.class.getClassLoader(), new Class<?>[]{RLock.class}, (proxy, method, args) -> {
                if (method.getName().equals("tryLock")) throw new IllegalStateException("redis failed");
                throw new UnsupportedOperationException(method.getName());
            });
            context.registerBean(RedissonClient.class, () -> client(badLock, new AtomicReference<>()));
            context.register(DistributedLockConfiguration.class, NullExample.class);
            context.refresh();
            var error = assertThrows(LockBackendException.class, () -> context.getBean(NullExample.class).nullable(1L));
            assertTrue(error.getMessage().contains("明确业务备注"));
            assertTrue(error.getMessage().contains("nullable"));
            assertTrue(error.getMessage().contains("锁标识="));
            assertTrue(error.getMessage().contains("分组=test"));
        }
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(RedissonClient.class, () -> client(lock(new AtomicInteger(2), true, new AtomicInteger()), new AtomicReference<>()));
            context.register(DistributedLockConfiguration.class, NullExample.class);
            context.refresh();
            assertThrows(LockAcquireException.class, () -> context.getBean(NullExample.class).businessThrows(1L));
        }
    }

    static class Example {
        @Operation(summary = "订单支付")
        @DistributedLock(prefix = "", group = "tenant:#{#p0}", key = "#p1", acquireTimeout = 0)
        public String pay(Long tenant, Long order) { return "ok"; }
    }

    interface InterfaceContract {
        @Operation(summary = "接口操作")
        String run(Long id);
    }

    static class InterfaceExample implements InterfaceContract {
        @Override @Operation
        @DistributedLock(group = "test", key = "#p0")
        public String run(Long id) { return "ok"; }
    }

    static class GroupExample {
        @DistributedLock(group = "tenant:#{#p0}", key = "'resource'")
        public String run(String tenant) { return "ok"; }
    }

    static class NullExample {
        final AtomicInteger calls = new AtomicInteger();
        public int getCalls() { return calls.get(); }

        @DistributedLock(group = "test", key = "#p0", throwExOnAcquireFailed = false, remark = "明确业务备注")
        public AtomicInteger nullable(Long id) { calls.incrementAndGet(); return new AtomicInteger(); }

        @DistributedLock(group = "test", key = "#p0", throwExOnAcquireFailed = false)
        public int primitive(Long id) { return 1; }

        @DistributedLock(group = "test", key = "#p0", throwExOnAcquireFailed = false)
        public boolean boolValue(Long id) { return true; }

        @DistributedLock(group = "test", key = "#p0", throwExOnAcquireFailed = false)
        public long longValue(Long id) { return 1; }

        @DistributedLock(group = "test", key = "#p0", throwExOnAcquireFailed = false)
        public double doubleValue(Long id) { return 1; }

        @DistributedLock(group = "test", key = "#p0", throwExOnAcquireFailed = false)
        public char charValue(Long id) { return 'x'; }

        @DistributedLock(group = "test", key = "#p0", throwExOnAcquireFailed = false)
        public void noReturn(Long id) { }

        @DistributedLock(group = "test", key = "#p0", throwExOnAcquireFailed = false)
        public String businessThrows(Long id) { throw new LockAcquireException("business"); }
    }

    static RLock lock(AtomicInteger attempts, boolean success, AtomicInteger releases) {
        return (RLock) Proxy.newProxyInstance(RLock.class.getClassLoader(), new Class<?>[]{RLock.class}, (proxy, method, args) -> {
            switch (method.getName()) {
                case "tryLock":
                    assertTrue(((Long) args[0]) >= 0);
                    assertTrue(((Long) args[1]) > 0);
                    return attempts.incrementAndGet() >= 3 && success;
                case "isHeldByCurrentThread": return true;
                case "unlock": releases.incrementAndGet(); return null;
                default: throw new UnsupportedOperationException(method.getName());
            }
        });
    }

    static RedissonClient client(RLock lock, AtomicReference<String> name) {
        return (RedissonClient) Proxy.newProxyInstance(RedissonClient.class.getClassLoader(), new Class<?>[]{RedissonClient.class}, (proxy, method, args) -> {
            if (method.getName().equals("getLock")) { name.set((String) args[0]); return lock; }
            if (method.getName().equals("shutdown")) return null;
            throw new UnsupportedOperationException(method.getName());
        });
    }
}
