package com.levin.commons.distributedlock;

import org.junit.jupiter.api.*;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

/** 仅在显式提供独立测试 Redis 地址时执行。 */
class DistributedLockRedisIntegrationTest {
    private static RedissonClient client;
    private static DistributedLockService service;
    private static String namespace;

    @BeforeAll static void start() {
        String address = System.getenv("DISTRIBUTED_LOCK_TEST_REDIS");
        Assumptions.assumeTrue(address != null && !address.isBlank(), "需要独立的测试 Redis");
        Config config = new Config();
        config.setThreads(8).setNettyThreads(8);
        config.useSingleServer().setAddress(address);
        client = Redisson.create(config);
        service = new DistributedLockService(client);
        namespace = "distributed-lock-it:" + UUID.randomUUID() + ":";
    }

    @AfterAll static void stop() { if (client != null) client.shutdown(); }

    @Test void defaultsAndExpirationAllowOtherThreadAfterLease() throws Exception {
        assertEquals(0L, DistributedLock.class.getMethod("acquireTimeout").getDefaultValue());
        assertEquals(30L, DistributedLock.class.getMethod("expire").getDefaultValue());
        assertEquals(TimeUnit.SECONDS, DistributedLock.class.getMethod("timeUnit").getDefaultValue());
        String key = namespace + "expiry";
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (var handle = service.acquire(key, 0, 250, TimeUnit.MILLISECONDS, "busy")) {
            long start = System.nanoTime();
            assertTrue(worker.submit(() -> {
                try (var ignored = service.acquire(key, 2, 2, TimeUnit.SECONDS, "busy")) { return true; }
            }).get(4, TimeUnit.SECONDS));
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(elapsed >= 100, "second owner should not enter before expiry: " + elapsed);
            assertTrue(elapsed < 1900, "second owner should acquire promptly: " + elapsed);
            System.out.println("REAL_REDIS_EXPIRY_WAIT_MS=" + elapsed);
        } finally { worker.shutdownNow(); }
    }

    @Test void immediateFailureAndBoundedWaitAndRelease() throws Exception {
        String key = namespace + "wait";
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (var handle = service.acquire(key, 0, 3, TimeUnit.SECONDS, "busy")) {
            Future<Long> future = worker.submit(() -> {
                long begin = System.nanoTime();
                assertThrows(LockAcquireException.class, () -> service.acquire(key, 0, 1, TimeUnit.SECONDS, "busy"));
                long immediate = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
                assertThrows(LockAcquireException.class, () -> service.acquire(key, -1, 1, TimeUnit.SECONDS, "busy"));
                begin = System.nanoTime();
                assertThrows(LockAcquireException.class, () -> service.acquire(key, 120, 1000, TimeUnit.MILLISECONDS, "busy"));
                long waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
                assertTrue(waited >= 90 && waited < 1500, "waited=" + waited);
                System.out.println("REAL_REDIS_IMMEDIATE_MS=" + immediate + " TIMEOUT_WAIT_MS=" + waited);
                return waited;
            });
            future.get(4, TimeUnit.SECONDS);
        } finally { worker.shutdownNow(); }
        try (var ignored = service.acquire(key, 0, 1, TimeUnit.SECONDS, "busy")) { }
    }

    @Test void wrongThreadCannotCloseHandleAndOwnerCanStillRelease() throws Exception {
        String key = namespace + "wrong-thread";
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (var handle = service.acquire(key, 0, 10, TimeUnit.SECONDS, "busy")) {
            assertTrue(worker.submit(() -> {
                handle.close();
                return client.getLock(key).isLocked();
            }).get(5, TimeUnit.SECONDS));
            assertTrue(client.getLock(key).isHeldByCurrentThread());
        } finally {
            worker.shutdownNow();
        }
        assertFalse(client.getLock(key).isLocked());
    }

    @Test void expiredOwnerCannotUnlockOtherThread() throws Exception {
        String key = namespace + "expired-owner";
        ExecutorService worker = Executors.newSingleThreadExecutor();
        CountDownLatch acquired = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (var old = service.acquire(key, 0, 200, TimeUnit.MILLISECONDS, "busy")) {
            Future<Boolean> currentOwner = worker.submit(() -> {
                try (var handle = service.acquire(key, 3, 10, TimeUnit.SECONDS, "busy")) {
                    acquired.countDown();
                    if (!release.await(5, TimeUnit.SECONDS)) return false;
                    return client.getLock(key).isHeldByCurrentThread();
                }
            });
            assertTrue(acquired.await(4, TimeUnit.SECONDS));
            old.close();
            assertThrows(LockAcquireException.class, () -> service.acquire(key, 0, 2, TimeUnit.SECONDS, "busy"));
            release.countDown();
            assertTrue(currentOwner.get(5, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            worker.shutdownNow();
        }
    }

    @Test void reentrantHandlesReleaseOneLevelEach() {
        String key = namespace + "reentrant";
        try (var outer = service.acquire(key, 0, 10, TimeUnit.SECONDS, "busy")) {
            try (var inner = service.acquire(key, 0, 10, TimeUnit.SECONDS, "busy")) {
                assertEquals(2, client.getLock(key).getHoldCount());
            }
            assertEquals(1, client.getLock(key).getHoldCount());
        }
        assertFalse(client.getLock(key).isLocked());
    }

    @Test void documentsRLockSameThreadOutOfOrderHandleLimitation() throws Exception {
        String key = namespace + "same-thread-after-expiry";
        try (var old = service.acquire(key, 0, 100, TimeUnit.MILLISECONDS, "busy")) {
            Thread.sleep(250);
            try (var current = service.acquire(key, 0, 10, TimeUnit.SECONDS, "busy")) {
                old.close();
                // 普通 RLock 以线程标识所有权；旧句柄与同线程重新获取的锁无法区分。
                assertFalse(client.getLock(key).isHeldByCurrentThread());
            }
        }
    }

    @Test void annotationNestedCallAfterExpiryClosesInnerBeforeOuter() throws InterruptedException {
        String id = namespace + "annotation-nested";
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(RedissonClient.class, () -> client, definition -> definition.setDestroyMethodName(""));
            context.registerBean(InnerService.class);
            context.registerBean(OuterService.class, () -> new OuterService(context.getBean(InnerService.class)));
            context.register(DistributedLockConfiguration.class);
            context.refresh();
            assertEquals("done", context.getBean(OuterService.class).execute(id));
            assertFalse(client.getLock(annotationKey(id)).isLocked());
        }
    }

    private static String annotationKey(String id) {
        var encoder = Base64.getUrlEncoder().withoutPadding();
        return ":" + encoder.encodeToString("order".getBytes(java.nio.charset.StandardCharsets.UTF_8))
                + ":" + encoder.encodeToString(id.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    static class OuterService {
        private final InnerService inner;
        OuterService(InnerService inner) { this.inner = inner; }

        @DistributedLock(prefix = "", group = "order", key = "#p0", expire = 100, timeUnit = TimeUnit.MILLISECONDS)
        public String execute(String id) throws InterruptedException {
            Thread.sleep(250);
            inner.execute(id);
            return "done";
        }
    }

    static class InnerService {
        @DistributedLock(prefix = "", group = "order", key = "#p0", expire = 10, timeUnit = TimeUnit.SECONDS)
        public void execute(String id) { }
    }

    @Test void concurrentContentionIsExclusive() throws Exception {
        int count = 64;
        var pool = Executors.newFixedThreadPool(count);
        var ready = new CountDownLatch(count);
        var start = new CountDownLatch(1);
        var active = new AtomicInteger();
        var violations = new AtomicInteger();
        var times = new ConcurrentLinkedQueue<Long>();
        String key = namespace + "contention";
        List<Future<?>> tasks = new ArrayList<>();
        try {
            for (int i = 0; i < count; i++) tasks.add(pool.submit(() -> {
                ready.countDown(); start.await();
                long begin = System.nanoTime();
                try (var ignored = service.acquire(key, 10, 2, TimeUnit.SECONDS, "busy")) {
                    times.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin));
                    if (active.incrementAndGet() != 1) violations.incrementAndGet();
                    try { Thread.sleep(5); } finally { active.decrementAndGet(); }
                }
                return null;
            }));
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            long begin = System.nanoTime(); start.countDown();
            for (Future<?> task : tasks) task.get(15, TimeUnit.SECONDS);
            long duration = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
            List<Long> sorted = new ArrayList<>(times); Collections.sort(sorted);
            assertEquals(count, sorted.size()); assertEquals(0, violations.get());
            System.out.printf("REAL_REDIS_CONTENTION clients=%d total_ms=%d p50_ms=%d p95_ms=%d max_ms=%d violations=%d%n",
                    count, duration, sorted.get(count / 2), sorted.get((int) Math.ceil(count * .95) - 1), sorted.get(count - 1), violations.get());
        } finally { pool.shutdownNow(); }
    }
}
