package com.cjt.jvminsight.trace;

import com.cjt.jvminsight.agent.AgentHooks;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.Signature;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.stereotype.Component;

/**
 * {@link Trace} 注解的埋点切面：进入开节点、退出补时长。
 *
 * <p>三个必须成立的约束：<br>
 * 1. 没有采集上下文时（定时任务、非请求线程、采样关闭）直接放行，业务零感知；<br>
 * 2. 业务异常原样抛出，只在节点上打 error 标记，不改变调用方看到的结果；<br>
 * 3. 节点名不依赖参数，避免把用户输入拼进树里（基数爆炸 + 泄露）。
 */
@Aspect
@Component
public class TraceAspect {

    @Around(value = "@annotation(trace)", argNames = "joinPoint,trace")
    public Object trace(ProceedingJoinPoint joinPoint, Trace trace) throws Throwable {
        if (AgentHooks.instrumented()) {
            // Agent 在场时字节码已经埋了同样的入口，切面再记一遍就是双份
            return joinPoint.proceed();
        }
        TraceContext context = TraceContext.current();
        if (context == null) {
            return joinPoint.proceed();
        }

        try (TraceScope scope = context.enter(resolveName(joinPoint, trace))) {
            try {
                return joinPoint.proceed();
            } catch (Throwable error) {
                scope.failed();
                throw error;
            }
        }
    }

    private String resolveName(ProceedingJoinPoint joinPoint, Trace trace) {
        if (trace != null && !trace.value().isEmpty()) {
            return trace.value();
        }
        Signature signature = joinPoint.getSignature();
        return signature.getDeclaringType().getSimpleName() + "." + signature.getName();
    }
}
