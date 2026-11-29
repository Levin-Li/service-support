package com.levin.commons.distributedlock;

import io.swagger.v3.oas.annotations.Operation;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.util.ClassUtils;
import java.lang.reflect.Method;

final class AnnotatedUtils {
    private AnnotatedUtils() { }
    static Operation operationOnInterfaces(Method method, Class<?> targetClass) {
        Operation operation = AnnotatedElementUtils.findMergedAnnotation(method, Operation.class);
        if (operation != null && !operation.summary().isBlank()) return operation;
        for (Class<?> type : ClassUtils.getAllInterfacesForClassAsSet(targetClass)) {
            try {
                operation = AnnotatedElementUtils.findMergedAnnotation(type.getMethod(method.getName(), method.getParameterTypes()), Operation.class);
                if (operation != null && !operation.summary().isBlank()) return operation;
            } catch (NoSuchMethodException ignored) { }
        }
        return null;
    }
}
