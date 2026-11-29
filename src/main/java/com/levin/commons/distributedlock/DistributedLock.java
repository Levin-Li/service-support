package com.levin.commons.distributedlock;

import io.swagger.v3.oas.annotations.media.Schema;
import java.lang.annotation.*;
import java.util.concurrent.TimeUnit;

/** 同步方法的分布式互斥锁。固定租期到期不会终止业务线程。 */
@Documented
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Schema(title = "分布式锁", description = "基于 Redisson 的分布式互斥锁，支持固定租期或自动续期")
public @interface DistributedLock {
    @Schema(title = "锁前缀", description = "${method} 替换为业务类全限定名和方法名；空字符串表示不使用前缀")
    String prefix() default "${method}";

    @Schema(title = "锁分组", description = "固定文字或 SpEL 模板，例如 tenant:#{#tenantId}:order；结果不能为空")
    String group();

    @Schema(title = "业务资源标识", description = "SpEL 表达式，例如 #orderId；结果不能为空")
    String key();

    @Schema(title = "获取锁最大等待时间", description = "单位由 timeUnit 指定；默认 0，零、负数或不足 1 毫秒时只尝试一次，其他正数由 Redisson 等待并尝试获取")
    long acquireTimeout() default 0;

    @Schema(title = "持锁超时时间", description = "默认 30，单位由 timeUnit 指定；-1 使用 Redisson 看门狗自动续期，业务结束后释放，无法续期时锁最终过期；固定租期换算后须大于 1 毫秒，到期不会终止业务，应按业务最长耗时配置；0 和其他负数无效")
    long expire() default 30;

    @Schema(title = "时间单位", description = "获取锁最大等待时间和持锁超时时间共用的单位")
    TimeUnit timeUnit() default TimeUnit.SECONDS;

    @Schema(title = "业务备注", description = "竞争超时时使用；为空时读取方法的 @Operation.summary，仍为空时使用默认备注")
    String remark() default "";

    @Schema(title = "获取锁失败时抛出异常", description = "默认 true，获取锁竞争失败时抛出异常；设为 false 时跳过方法并记录警告，引用类型返回 null，基本数值类型返回 0，boolean 返回 false，char 返回零字符，void 直接返回。设置为 false 前必须明确理解并处理这些默认值：它们可能与正常业务结果相同，调用方若误认为业务已执行或未正确处理返回值，可能引发其他业务异常且难以排查。后端故障及其他异常仍然抛出")
    boolean throwExOnAcquireFailed() default true;
}
