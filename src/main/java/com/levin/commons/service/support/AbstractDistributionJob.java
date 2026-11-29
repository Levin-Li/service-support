package com.levin.commons.service.support;


import com.levin.commons.utils.RedissonLockUtils;
import com.levin.commons.utils.StatHelper;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.annotation.PostConstruct;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.Phaser;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;


@Schema(title = "分布式定时任务")
@Slf4j
public abstract class AbstractDistributionJob<T> {

    private final AtomicBoolean running = new AtomicBoolean(false);

    @Autowired(required = false)
    @Setter
    protected RedissonClient redissonClient;

    /**
     * 是否单机模式，默认为分布式模式
     */
    @Getter
    @Setter
    private boolean standalone = false;

    @Getter
    @Setter
    private boolean pause = false;


    private final AtomicLong counter = new AtomicLong(0);

    /**
     * 统计辅助
     */
    protected final StatHelper statHelper = new StatHelper();

    private boolean controlCpuUsage = true;

    @PostConstruct
    public void init() {
        log.info("分布式定时任务[ {} ]初始化完成.", getName());
    }

    /**
     * 执行任务
     *
     * @param timeoutMs 单次任务执行超时时间
     * @param runOnce   是否只执行一次
     * @param batchSize 数据批量大小
     */
    protected void doTask(int timeoutMs, boolean runOnce, int batchSize) {

        if (pause) {
            return;
        }

        final String threadName = Thread.currentThread().getName();

        //本地不可重入
        if (running.compareAndSet(false, true)) {
            try {

                setThreadName(getName());

                if (standalone) {
                    batchProcess(timeoutMs, runOnce, batchSize);
                } else {
                    boolean hasLock = tryLockAndDoTask(getJobLockKey(), () -> batchProcess(timeoutMs, runOnce, batchSize));
                    if (!hasLock) {
                        log.info("任务[ {} ]未获得执行锁[{}]，将等待下次执行.", getName(), getJobLockKey());
                    }
                }
            } finally {
                setThreadName(threadName);
                running.set(false);
            }
        }

    }


    protected void setThreadName(String name) {
        try {
            Thread.currentThread().setName(name);
        } catch (Exception e) {
        }
    }

    /**
     * 尝试锁定并执行任务
     *
     * @param lockKey 如果参数值为空，则认为不需要锁定
     * @param task    任务
     * @return
     */
    protected boolean tryLockAndDoTask(String lockKey, Runnable task) {

        Assert.notNull(task, "not tasks to do");

        if (StringUtils.hasText(lockKey)) {
            return Boolean.TRUE.equals(RedissonLockUtils.tryLockAndDoTask(getRedissonLock(lockKey), task));
        } else {
            task.run();
            return true;
        }
    }

    protected RLock getRedissonLock(String lockKey) {
        return redissonClient.getLock(lockKey);
    }

    /**
     * @return
     */
    protected String getName() {
        return getClass().getName() + ":" + getJobLockKey();
    }

    /**
     * 获取执行器
     * <p>
     * 如果返回 null 则同步执行
     *
     * @return
     */
    protected Executor getExecutor(T data) {
        return null;
    }

    /**
     * 获取任务同步锁，如果返回null表示不锁
     *
     * @return
     */
    protected String getJobLockKey() {
        return getClass().getName();
    }

    /**
     * 获取记录同步锁，如果返回null表示不锁
     *
     * @param record
     * @return
     */
    protected String getDataLockKey(T record) {
        return null;
    }

    /**
     * 批量获取数据
     *
     * @param batchNo   批次号，从1开始
     * @param batchSize 批大小
     * @return
     */
    abstract protected List<T> getBatchData(long startTime, int batchNo, int batchSize);

    /**
     * 单条数据处理发生错误时，是否终止任务执行
     *
     * @return
     */
    @Deprecated
    protected boolean isTerminateOnException() {
        return false;
    }

    /**
     * 处理单条数据
     * 返回 false 则终止任务执行
     *
     * @param data
     * @return
     */
    abstract protected boolean processData(T data);

    /**
     * 是否统计速率
     *
     * @return
     */
    protected boolean isStatRatio() {
        return true;
    }


    /**
     * 每条记录处理完成后的睡眠时间
     * 用于防止过快处理
     * <p>
     * 如果返回小余0的数，则不睡眠
     *
     * @return
     */
    protected long getSleepByPerRecord() {
        return 1;
    }

    /**
     * 定时任务处理时间,超过最大CPU占用率时，将会被主动降低处理速度
     *
     * @return
     */
    protected int getMaxCpuRatio() {
        return 75;
    }

    /**
     * 没批次处理完成后的睡眠时间
     * <p>
     * 防止资源过度使用
     *
     * @return
     */
    protected long getSleepByPerBatch() {
        return 1;
    }


    /**
     * 自动控制CPU使用率
     */
    protected void autoControlCpuUsage() {

        if (controlCpuUsage) {
            try {
                com.levin.commons.utils.CpuUtils.sleepIfCpuLoadOverThreshold(getMaxCpuRatio(), getSleepByPerRecord());
            } catch (Error e) {
                //如果发生错误，则等待1毫秒
                controlCpuUsage = false;
                log.error("自动控制CPU使用率发生错误，将不再执行, {}", e.getMessage(), e);
            }
        } else {
            try {
                Thread.sleep(1);
            } catch (InterruptedException ex) {
            }
        }
    }

    /**
     * 获取单条数据的描述信息
     *
     * @param data
     * @return
     */
    protected String getDataDesc(T data) {
        return data.toString();
    }

    protected void onLockFail(T data, String dataLockKey) {
        if (log.isDebugEnabled()) {
            log.debug("[ {} ] 第[ {} ] 单条数据<<<{}>>>无法获取锁({})，忽略处理。", getName(), counter.get(), getDataDesc(data), dataLockKey);
        }
    }

    /**
     * 单条数据处理发生异常时
     *
     * @param data
     * @param e
     * @return 是否继续处理下一条数据
     */
    protected boolean onDataException(T data, Throwable e) {

        log.error(getName() + "处理单条数据<<<" + getDataDesc(data) + ">>>时发生异常，" + e.getMessage(), e);

        return isTerminateOnException();
    }

    /**
     * 按指定的批大小执行任务
     *
     * @param timeoutMs 处理超时时间
     * @param isRunOnce
     * @param batchSize
     */
    protected void batchProcess(long timeoutMs, boolean isRunOnce, int batchSize) {

        log.info("[ {} ] 开始第[ {} ]次执行批任务...", getName(), counter.incrementAndGet());

        final long startTime = System.currentTimeMillis();

        List<T> dataList = null; //Collections.emptyList();

        int batchNo = 0;

        do {

            dataList = getBatchData(startTime, ++batchNo, batchSize);

            if (dataList == null) {
                break;
            }

            final AtomicBoolean isStop = new AtomicBoolean(false);
            final Phaser pending = new Phaser(1);

            try {
                for (T data : dataList) {

                    if (isStop.get()) {
                        log.error("[ {} ] 第[ {} ]次批任务主动终止执行", getName(), counter.get());
                        return;
                    }

                    if (isStatRatio()) {
                        statHelper.onAlarm(30, 15, 0.5, (growthRatio, ratio) -> {
                            log.info("[ {} ] 第[ {} ]次批任务执行 速率: {}, 同比上一个采样周期变化率: {}", getName(), counter.get(), ratio, growthRatio);
                        });
                    }

                    //使用执行器
                    Executor executor = Optional.ofNullable(getExecutor(data)).orElse(Runnable::run);
                    pending.register();
                    AtomicBoolean taskCompleted = new AtomicBoolean(false);
                    try {
                        executor.execute(() -> {
                            try {
                                final String dataLockKey = getDataLockKey(data);
                                final boolean hasLock = tryLockAndDoTask(dataLockKey, () -> {
                                    try {
                                        if (!processData(data)) {
                                            isStop.set(true);
                                            log.info("[ {} ] 第[ {} ] 单条数据<<<{}>>> 后续主动终止任务执行。", getName(), counter.get(), getDataDesc(data));
                                        }
                                    } catch (Throwable e) {
                                        if (onDataException(data, e)) isStop.set(true);
                                    }
                                });
                                if (!hasLock) {
                                    onLockFail(data, dataLockKey);
                                }
                            } finally {
                                if (taskCompleted.compareAndSet(false, true)) pending.arriveAndDeregister();
                            }
                        });
                    } catch (RuntimeException | Error e) {
                        if (taskCompleted.compareAndSet(false, true)) pending.arriveAndDeregister();
                        throw e;
                    }

                    //控制CPU使用率
                    autoControlCpuUsage();

                    try {
                        //防止过快处理，占满CPU
                        long sleep = getSleepByPerRecord();

                        if (sleep > 0) {
                            Thread.sleep(sleep);
                        }
                    } catch (InterruptedException e) {
                        //如果被中断，退出循环
                        Thread.currentThread().interrupt();
                        break;
                    }

                    //如果已经超时，退出循环
                    if ((System.currentTimeMillis() - startTime) > timeoutMs) {
                        log.warn("*** [ {} ] 第[ {} ]次批任务执行超时，退出执行。", getName(), counter.get());
                        return;
                    }
                }
            } finally {
                // 任务锁必须覆盖已提交的所有记录处理，包括提前退出或线程中断的情况。
                pending.arriveAndAwaitAdvance();
            }

            if (isStop.get() || Thread.currentThread().isInterrupted()) {
                return;
            }


            try {
                //防止过快处理，占满CPU
                long sleep = getSleepByPerBatch();

                if (sleep > 0) {
                    Thread.sleep(sleep);
                }
            } catch (InterruptedException e) {
                //如果被中断，退出循环
                Thread.currentThread().interrupt();
                break;
            }


        } while (!isRunOnce && dataList.size() >= 1);

        log.info("[ {} ] 第[ {} ]次批任务执行完成。", getName(), counter.get());
    }

}
