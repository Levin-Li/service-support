# Redisson 分布式锁

本组件参考 Lock4j 的声明式分布式锁能力，基于 Redisson 自行实现，用于在本项目中替代相关使用场景；它不是 Lock4j 原组件，也不直接兼容 `@Lock4j` 的注解或配置。迁移时必须核对锁 Key、等待时间、固定租期、异常及事务边界。

Spring Boot 应用中存在 `RedissonClient` 时通过自动配置启用组件；未提供 Redisson 或 `RedissonClient` 时不启用。使用方还需提供 Spring AOP、AspectJ 和事务依赖。Redisson 与 AspectJ 在本项目中为 provided 依赖，使用方需显式提供。注解和程序式接口位于独立包 `com.levin.commons.distributedlock`。

```java
@Operation(summary = "订单支付")
@DistributedLock(prefix = "", group = "tenant:#{#tenantId}:order", key = "#orderId",
        acquireTimeout = 3, expire = 30, timeUnit = TimeUnit.SECONDS)
public void pay(Long tenantId, Long orderId) { }
```

`prefix` 默认直接替换 `${method}` 为业务类全限定名和方法名；显式空值保持为空。`group` 支持 `#{...}` 模板，其中每个表达式的结果都不能为空；`key` 是 SpEL 表达式。`#p0`/`#a0` 为位置参数，`#orderId` 要求实现方法参数名可用（编译时开启 `-parameters`）。最终 Redis 键是三段 UTF-8 字节的 URL 安全 Base64 编码，以冒号分隔，空前缀保留空段。任何跨应用参与者必须使用同样的编码、前缀、分组、业务 key 和 Redis 数据空间。业务标识应使用稳定的字符串或数值；不要依赖对象默认 `toString()`。

`acquireTimeout` 默认为 0，零、负数或不足 1ms 时只尝试一次；注解在默认设置下失败立即抛出 `LockAcquireException`。其他正数由 Redisson 等待锁，等待到期仍未获取时按同一失败策略处理；普通 `RLock` 主要依靠发布订阅通知，并非固定间隔轮询。Redis 网络调用可能使实际耗时超过等待期限。`expire` 默认 30 秒，是固定租期，换算后必须大于 1ms，不使用看门狗续期；应按业务最长耗时配置，到期不会中断业务。释放时如果当前线程已不再持锁，会记录警告，但这不能阻止已过期的业务继续执行。重入使用 Redisson 的语义，内层加锁可刷新租期，勿假定嵌套加锁后外层的到期时间不变。

耗时不确定时可以显式使用 `expire = -1`。此模式调用不指定租期的 Redisson `tryLock`，由看门狗在持锁期间续期，方法结束后正常释放。看门狗超时由 `RedissonClient` 的 `lockWatchdogTimeout` 控制（默认 30 秒），它不是方法执行时间上限；进程终止或长时间无法续期后锁会过期。自动续期不能保证在网络故障、长时间停顿或故障切换期间绝不丢锁，关键业务仍需幂等或数据层保护。`expire = 0` 和除 -1 外的负数无效；同线程重入同一把锁时避免混用固定租期和自动续期。

```java
@DistributedLock(group = "report", key = "#reportId", expire = -1)
public void generateReport(Long reportId) { }
```

`AbstractDistributionJob` 使用不指定租期的 Redisson 锁，并在任务退出前等待已提交的异步记录处理。`timeoutMs` 不会中断这些记录处理，线程被中断时也会等它们完成再释放锁并保留中断状态。异步执行器必须实际执行任务或在拒绝时抛异常；静默丢弃任务或使用导致线程池互相等待的执行方式会使任务无法结束。

竞争超时时依次使用显式 remark、方法或接口的 `@Operation.summary`、默认备注；后端故障和线程中断使用不同异常。`DistributedLockService.acquire` 供程序式用法，接收的是已经构造好的完整 Redis 键，必须在获取锁的线程关闭句柄。

注解默认在竞争获取失败时抛出异常。只有显式设置 `throwExOnAcquireFailed = false` 时，才在竞争失败后跳过业务方法并记录 WARN 日志：引用类型返回 `null`，基本数值类型返回 0，`boolean` 返回 `false`，`char` 返回零字符，`void` 直接返回。**设置为 false 前，必须清楚理解并处理这些默认值**：返回值可能与业务正常结果相同；如果调用方误认为业务已执行，或者没有正确处理返回值，可能引发其他业务异常，且问题难以排查。Redis 故障、线程中断、配置异常和业务异常仍然抛出。程序式接口仍然抛出 `LockAcquireException`。

锁 advisor 排在事务之前；进入时存在外层事务直接拒绝。仅适用于同步方法，Spring 代理自调用、私有方法及无法代理的 final 方法不会触发拦截，异步或响应式方法不支持。若其他切面改变执行线程或持有外层事务，应避免组合使用。固定租期过期后旧业务仍可能执行，关键写操作需数据库约束、条件更新或受保护资源校验 fencing token。

已通过真实 Redis 验证一个边界：固定租期到期后，如果同一个线程在旧句柄关闭之前重新获取相同锁并提前关闭旧句柄，旧句柄可能释放新获取的锁。Redisson 的线程所有权检查不能区分同一线程的两次不同获取。编程式使用时必须严格按获取的逆序关闭句柄，不要交错关闭；注解仅管理自身的同步方法作用域，方法内部若混用未按顺序关闭的编程式句柄，仍有此风险。`documentsRLockSameThreadOutOfOrderHandleLimitation` 记录该行为，而非证明旧句柄受到隔离。

## 真实 Redis 验证

`DistributedLockRedisIntegrationTest` 仅在设置 `DISTRIBUTED_LOCK_TEST_REDIS` 指向独立测试 Redis 时执行。测试使用随机前缀的短期测试锁；不要指向生产环境。先执行 `mvn -Dmaven.test.skip=false test-compile`，再执行 `mvn -Dmaven.test.skip=false -Dtest=DistributedLockRedisIntegrationTest,DistributedLockTest org.apache.maven.plugins:maven-surefire-plugin:3.5.3:test`。

历史上使用 1ms 轮询时，本机 Redis 7.2.4、Redisson 3.50.0、64 线程竞争同一把锁、每次持锁约 5ms 的一次测试中，全部完成且未发现临界区重叠；获取等待 p50 为 229ms、p95 为 421ms，最大 440ms。测试期间 Redis 累计执行 34251 条命令，包含锁、连接初始化和其他测试操作；该结果仅用于和新的等待机制作参考，不代表生产容量。

改用 Redisson 等待机制后，同一环境与竞争规模的单次测试未发现临界区重叠，p50 为 235ms、p95 为 551ms，最大 572ms；测试期间累计 1485 条 Redis 命令。新测试额外包含一次负数等待时间检查，命令总数仍包含连接初始化及其他测试操作。两次都是单次本机测试，仅供观察变化，不代表生产性能或稳定基准。
