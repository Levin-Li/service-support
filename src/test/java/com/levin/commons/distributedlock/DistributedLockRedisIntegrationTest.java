package com.levin.commons.distributedlock;

import com.levin.commons.service.support.AbstractDistributionJob;
import com.levin.commons.utils.RedissonLockUtils;
import org.junit.jupiter.api.*;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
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
        config.setLockWatchdogTimeout(1200);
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

    @Test void watchdogRenewsPastTimeoutAndReleasesAfterCompletion() throws Exception {
        String key = namespace + "watchdog";
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (var handle = service.acquire(key, 0, -1, TimeUnit.SECONDS, "watchdog")) {
            Thread.sleep(2600);
            assertTrue(client.getLock(key).isHeldByCurrentThread());
            assertTrue(worker.submit(() -> {
                assertThrows(LockAcquireException.class, () -> service.acquire(key, 0, -1, TimeUnit.SECONDS, "watchdog"));
                return true;
            }).get(5, TimeUnit.SECONDS));
        } finally {
            worker.shutdownNow();
        }
        assertFalse(client.getLock(key).isLocked());
    }

    @Test void watchdogLockExpiresAfterClientShutdown() throws Exception {
        String key = namespace + "watchdog-client-shutdown";
        Config config = new Config();
        config.setThreads(2).setNettyThreads(2).setLockWatchdogTimeout(1200);
        config.useSingleServer().setAddress(System.getenv("DISTRIBUTED_LOCK_TEST_REDIS"));
        RedissonClient stopped = Redisson.create(config);
        try {
            new DistributedLockService(stopped).acquire(key, 0, -1, TimeUnit.SECONDS, "watchdog-stop");
        } finally { stopped.shutdown(); }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (client.getLock(key).isLocked() && System.nanoTime() - deadline < 0) Thread.sleep(50);
        try (var ignored = service.acquire(key, 0, -1, TimeUnit.SECONDS, "watchdog-stop")) { }
    }

    @Test void lockHelperBalancesReentrantAcquisition() throws Exception {
        var lock = client.getLock(namespace + "helper-reentrant");
        lock.lock();
        try {
            assertEquals(1, lock.getHoldCount());
            assertEquals("ok", RedissonLockUtils.tryLockAndDoTask(lock, 100, () -> {
                assertEquals(2, lock.getHoldCount());
                return "ok";
            }));
            assertEquals(1, lock.getHoldCount());
        } finally { lock.unlock(); }
        assertFalse(lock.isLocked());
    }

    @Test void interruptedOwnerReleasesLockAndKeepsInterruptStatus() throws Exception {
        String key = namespace + "interrupted-handle";
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            assertTrue(worker.submit(() -> {
                try (var ignored = service.acquire(key, 0, 10, TimeUnit.SECONDS, "interrupted")) {
                    Thread.currentThread().interrupt();
                }
                return Thread.interrupted();
            }).get(5, TimeUnit.SECONDS));
            assertFalse(client.getLock(key).isLocked());
        } finally { worker.shutdownNow(); }
    }

    @Test void distributedJobKeepsLockUntilAsyncWorkFinishes() throws Exception {
        String key = namespace + "async-job";
        ExecutorService jobThread = Executors.newSingleThreadExecutor();
        ExecutorService dataThreads = Executors.newSingleThreadExecutor();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        var job = new TestJob(key, dataThreads, started, finish);
        job.setRedissonClient(client);
        try {
            Future<?> task = jobThread.submit(job::runOnce);
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertFalse(task.isDone(), "job must await the asynchronous record");
            var competitor = client.getLock(key);
            boolean acquired = competitor.tryLock();
            try { assertFalse(acquired, "job lock must remain held while async work runs"); }
            finally { if (acquired) competitor.unlock(); }
            finish.countDown();
            task.get(5, TimeUnit.SECONDS);
            assertFalse(client.getLock(key).isLocked());
        } finally {
            finish.countDown();
            jobThread.shutdownNow();
            dataThreads.shutdownNow();
        }
    }

    @Test void distributedJobReleasesLockWhenExecutorRejects() {
        String key = namespace + "rejected-job";
        var job = new TestJob(key, task -> { throw new RejectedExecutionException("rejected"); },
                new CountDownLatch(1), new CountDownLatch(1));
        job.setRedissonClient(client);
        assertThrows(RejectedExecutionException.class, job::runOnce);
        assertFalse(client.getLock(key).isLocked());
    }

    @Test void interruptedJobKeepsLockUntilRunningRecordFinishes() throws Exception {
        String key = namespace + "interrupted-job";
        ExecutorService dataThreads = Executors.newSingleThreadExecutor();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        var job = new TestJob(key, dataThreads, started, finish);
        job.setRedissonClient(client);
        AtomicBoolean interruptedAtExit = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread jobThread = new Thread(() -> {
            try { job.runOnce(); }
            catch (Throwable e) { failure.set(e); }
            finally { interruptedAtExit.set(Thread.currentThread().isInterrupted()); }
        });
        try {
            jobThread.start();
            assertTrue(started.await(5, TimeUnit.SECONDS));
            jobThread.interrupt();
            Thread.sleep(100);
            assertTrue(jobThread.isAlive());
            assertTrue(client.getLock(key).isLocked());
            finish.countDown();
            jobThread.join(5000);
            assertFalse(jobThread.isAlive());
            assertNull(failure.get());
            assertTrue(interruptedAtExit.get());
            assertFalse(client.getLock(key).isLocked());
        } finally {
            finish.countDown();
            jobThread.interrupt();
            jobThread.join(5000);
            dataThreads.shutdownNow();
        }
    }

    @Test void asyncStopSignalPreventsNextBatch() {
        String key = namespace + "async-stop";
        ExecutorService dataThreads = Executors.newSingleThreadExecutor();
        AtomicInteger batchCount = new AtomicInteger();
        var job = new TestJob(key, dataThreads, new CountDownLatch(1), new CountDownLatch(1)) {
            @Override protected List<Integer> getBatchData(long startTime, int batchNo, int batchSize) {
                batchCount.incrementAndGet();
                return List.of(1);
            }
            @Override protected boolean processData(Integer data) { return false; }
        };
        job.setRedissonClient(client);
        try {
            job.runRepeated();
            assertEquals(1, batchCount.get());
            assertFalse(client.getLock(key).isLocked());
        } finally { dataThreads.shutdownNow(); }
    }

    static class TestJob extends AbstractDistributionJob<Integer> {
        private final String key;
        private final Executor executor;
        private final CountDownLatch started;
        private final CountDownLatch finish;
        TestJob(String key, Executor executor, CountDownLatch started, CountDownLatch finish) {
            this.key = key; this.executor = executor; this.started = started; this.finish = finish;
        }
        void runOnce() { doTask(5000, true, 1); }
        void runRepeated() { doTask(5000, false, 1); }
        @Override protected String getJobLockKey() { return key; }
        @Override protected Executor getExecutor(Integer data) { return executor; }
        @Override protected List<Integer> getBatchData(long startTime, int batchNo, int batchSize) { return List.of(1); }
        @Override protected boolean processData(Integer data) {
            started.countDown();
            try { return finish.await(5, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
        }
        @Override protected void autoControlCpuUsage() { }
        @Override protected long getSleepByPerRecord() { return 0; }
        @Override protected long getSleepByPerBatch() { return 0; }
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

    @Test void annotationWatchdogKeepsLockAcrossRenewal() throws Exception {
        String id = namespace + "annotation-watchdog";
        ExecutorService worker = Executors.newSingleThreadExecutor();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(RedissonClient.class, () -> client, definition -> definition.setDestroyMethodName(""));
            context.registerBean(WatchdogService.class, () -> new WatchdogService(started, finish));
            context.register(DistributedLockConfiguration.class);
            context.refresh();
            Future<?> task = worker.submit(() -> context.getBean(WatchdogService.class).execute(id));
            assertTrue(started.await(5, TimeUnit.SECONDS));
            Thread.sleep(2600);
            var lock = client.getLock(annotationKey(id));
            boolean acquired = lock.tryLock();
            try { assertFalse(acquired, "watchdog must keep annotation lock held"); }
            finally { if (acquired) lock.unlock(); }
            finish.countDown();
            task.get(5, TimeUnit.SECONDS);
            assertFalse(lock.isLocked());
        } finally {
            finish.countDown();
            worker.shutdownNow();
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

    static class WatchdogService {
        private final CountDownLatch started;
        private final CountDownLatch finish;
        WatchdogService(CountDownLatch started, CountDownLatch finish) { this.started = started; this.finish = finish; }
        @DistributedLock(prefix = "", group = "order", key = "#p0", expire = -1)
        public void execute(String id) {
            started.countDown();
            try { if (!finish.await(8, TimeUnit.SECONDS)) throw new IllegalStateException("test timed out"); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
        }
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
