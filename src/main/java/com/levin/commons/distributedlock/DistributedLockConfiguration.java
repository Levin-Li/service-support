package com.levin.commons.distributedlock;

import io.swagger.v3.oas.annotations.Operation;
import org.aopalliance.intercept.MethodInterceptor;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.aop.Advisor;
import org.springframework.aop.framework.AopProxyUtils;
import org.springframework.aop.support.AopUtils;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.aop.support.StaticMethodMatcherPointcut;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.core.BridgeMethodResolver;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.context.expression.MethodBasedEvaluationContext;
import org.springframework.expression.common.TemplateParserContext;
import org.springframework.expression.Expression;
import org.springframework.expression.EvaluationContext;
import org.springframework.expression.common.CompositeStringExpression;
import org.springframework.expression.common.LiteralExpression;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Future;
import java.util.concurrent.Flow;

/** 存在 RedissonClient 时自动配置分布式锁。 */
@AutoConfiguration(afterName = {"org.redisson.spring.starter.RedissonAutoConfigurationV4", "org.redisson.spring.starter.RedissonAutoConfigurationV2", "org.redisson.spring.starter.RedissonAutoConfiguration"})
@ConditionalOnClass(name = "org.redisson.api.RedissonClient")
@ConditionalOnBean(type = "org.redisson.api.RedissonClient")
@EnableAspectJAutoProxy
public class DistributedLockConfiguration {
    private static final Logger log = LoggerFactory.getLogger(DistributedLockConfiguration.class);
    @Bean
    public DistributedLockService distributedLockService(RedissonClient client) {
        return new DistributedLockService(client);
    }

    @Bean
    public Advisor distributedLockAdvisor(DistributedLockService service) {
        var pointcut = new StaticMethodMatcherPointcut() {
            @Override public boolean matches(Method method, Class<?> targetClass) {
                return findAnnotation(method, targetClass) != null;
            }
        };
        var parser = new SpelExpressionParser();
        MethodInterceptor interceptor = invocation -> {
            Class<?> targetClass = AopProxyUtils.ultimateTargetClass(invocation.getThis());
            Method invoked = invocation.getMethod();
            Method method = BridgeMethodResolver.findBridgedMethod(AopUtils.getMostSpecificMethod(invoked, targetClass));
            DistributedLock spec = findAnnotation(invoked, targetClass);
            String methodContext = "方法=" + method.toGenericString() + "，分组表达式=" + spec.group() + "，业务备注=" + spec.remark();
            if (TransactionSynchronizationManager.isActualTransactionActive()) {
                throw new IllegalStateException("分布式锁不能在已有事务内获取，请将锁置于事务外层：" + methodContext);
            }
            if (AnnotatedElementUtils.hasAnnotation(method, org.springframework.scheduling.annotation.Async.class)
                    || AnnotatedElementUtils.hasAnnotation(invoked, org.springframework.scheduling.annotation.Async.class)
                    || AnnotatedElementUtils.hasAnnotation(targetClass, org.springframework.scheduling.annotation.Async.class)) {
                throw new IllegalStateException("分布式锁不支持异步方法：" + methodContext);
            }
            Class<?> returnType = method.getReturnType();
            if (Future.class.isAssignableFrom(returnType) || CompletionStage.class.isAssignableFrom(returnType)
                    || Flow.Publisher.class.isAssignableFrom(returnType)
                    || implementsReactivePublisher(returnType)) {
                throw new IllegalStateException("分布式锁仅支持同步方法：" + methodContext);
            }
            var context = new MethodBasedEvaluationContext(invocation.getThis(), method, invocation.getArguments(),
                    new DefaultParameterNameDiscoverer());
            // 接口参数名可能与实现类参数名不同；位置参数始终可用。
            String group;
            Object keyValue;
            try {
                group = resolveGroup(parser, spec.group(), context);
                keyValue = parser.parseExpression(spec.key()).getValue(context);
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("解析分布式锁分组或业务资源标识失败：" + methodContext, e);
            }
            if (group == null || group.isBlank() || keyValue == null || keyValue.toString().isBlank()) {
                throw new IllegalArgumentException("锁分组和业务资源标识不能为空：" + methodContext);
            }
            String prefix = spec.prefix().replace("${method}", targetClass.getName() + "." + method.getName());
            String lockKey = encode(prefix) + ":" + encode(group) + ":" + encode(keyValue.toString());
            String remark = spec.remark();
            if (remark.isBlank()) {
                Operation operation = AnnotatedElementUtils.findMergedAnnotation(method, Operation.class);
                if (operation == null || operation.summary().isBlank()) operation = operationOnInterfaces(invoked, targetClass);
                remark = operation != null && !operation.summary().isBlank()
                        ? operation.summary() + "：操作正在进行中，请稍后重试" : "操作正在进行中，请稍后重试";
            }
            DistributedLockService.Handle handle;
            try {
                handle = service.acquire(lockKey, spec.acquireTimeout(), spec.expire(), spec.timeUnit(), remark,
                        method.toGenericString() + "，分组=" + group);
            } catch (LockAcquireException e) {
                if (spec.throwExOnAcquireFailed()) throw e;
                log.warn("获取分布式锁失败，已跳过业务方法并返回默认值：方法={}，备注={}，分组={}，锁标识={}", method.toGenericString(), remark, group, lockKey);
                return defaultReturnValue(returnType);
            }
            try (handle) {
                return invocation.proceed();
            }
        };
        var advisor = new DefaultPointcutAdvisor(pointcut, interceptor);
        advisor.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return advisor;
    }

    private static String encode(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static Operation operationOnInterfaces(Method method, Class<?> targetClass) {
        Operation operation = AnnotatedElementUtils.findMergedAnnotation(method, Operation.class);
        if (operation != null && !operation.summary().isBlank()) return operation;
        for (Class<?> type : org.springframework.util.ClassUtils.getAllInterfacesForClassAsSet(targetClass)) {
            try {
                operation = AnnotatedElementUtils.findMergedAnnotation(
                        type.getMethod(method.getName(), method.getParameterTypes()), Operation.class);
                if (operation != null && !operation.summary().isBlank()) return operation;
            } catch (NoSuchMethodException ignored) { }
        }
        return null;
    }

    private static String resolveGroup(SpelExpressionParser parser, String template, EvaluationContext context) {
        Expression expression = parser.parseExpression(template, new TemplateParserContext());
        Expression[] parts = expression instanceof CompositeStringExpression composite
                ? composite.getExpressions() : new Expression[]{expression};
        StringBuilder result = new StringBuilder();
        for (Expression part : parts) {
            Object value = part.getValue(context);
            if (value == null || (!(part instanceof LiteralExpression) && value.toString().isBlank())) {
                throw new IllegalArgumentException("锁分组中的表达式结果不能为空");
            }
            result.append(value);
        }
        return result.toString();
    }

    private static Object defaultReturnValue(Class<?> type) {
        if (!type.isPrimitive() || type == void.class) return null;
        if (type == boolean.class) return false;
        if (type == char.class) return '\0';
        if (type == byte.class) return (byte) 0;
        if (type == short.class) return (short) 0;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0F;
        if (type == double.class) return 0D;
        throw new IllegalArgumentException("不支持的返回类型：" + type);
    }

    private static DistributedLock findAnnotation(Method method, Class<?> targetClass) {
        Method specific = BridgeMethodResolver.findBridgedMethod(AopUtils.getMostSpecificMethod(method, targetClass));
        DistributedLock result = AnnotatedElementUtils.findMergedAnnotation(specific, DistributedLock.class);
        if (result != null) return result;
        result = AnnotatedElementUtils.findMergedAnnotation(method, DistributedLock.class);
        if (result != null) return result;
        for (Class<?> type : org.springframework.util.ClassUtils.getAllInterfacesForClassAsSet(targetClass)) {
            try {
                result = AnnotatedElementUtils.findMergedAnnotation(type.getMethod(method.getName(), method.getParameterTypes()), DistributedLock.class);
                if (result != null) return result;
            } catch (NoSuchMethodException ignored) { }
        }
        return null;
    }

    private static boolean implementsReactivePublisher(Class<?> type) {
        for (Class<?> iface : type.getInterfaces()) {
            if (iface.getName().equals("org.reactivestreams.Publisher") || implementsReactivePublisher(iface)) return true;
        }
        Class<?> parent = type.getSuperclass();
        return parent != null && implementsReactivePublisher(parent);
    }
}
