package com.cjt.jvminsight.observe;

import com.cjt.jvminsight.trace.TraceContext;
import com.cjt.jvminsight.trace.TraceScope;
import com.cjt.jvminsight.trace.TraceStore;
import jakarta.servlet.http.HttpServletRequest;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.HandlerMapping;

/**
 * 统计 @RestController 方法的真实耗时，并且是调用树的根节点。
 *
 * <p>只拦业务面（{@code demo} 包），观测接口自身不进统计，否则刷新页面会把噪声写进曲线。
 * 观测失败绝不能影响业务：record 异常被吞掉，业务异常原样抛出，状态码由业务决定。
 *
 * <p>L1 只记一条耗时，L2 在这一层多开一个根 span：请求结束把它和业务层的 span 一起折叠成树。
 * trace 与 QPS 统计走同一次切面，所以看板的"接口耗时"和调用树的"根节点总时长"天然同源。
 */
@Aspect
@Component
public class ApiTimingAspect {

    private static final Logger log = LoggerFactory.getLogger(ApiTimingAspect.class);

    private final MetricsStore store;
    private final TraceStore traces;

    public ApiTimingAspect(MetricsStore store, TraceStore traces) {
        this.store = store;
        this.traces = traces;
    }

    @Around("within(@org.springframework.web.bind.annotation.RestController *)"
            + " && execution(public * com.cjt.jvminsight.demo..*(..))")
    public Object time(ProceedingJoinPoint joinPoint) throws Throwable {
        long start = System.nanoTime();
        String route = resolveRoute(joinPoint);

        TraceContext context = traces.enabled() ? TraceContext.start(TraceContext.nextId()) : null;
        TraceScope root = context == null ? null : context.enter(route);

        boolean failed = false;
        try {
            Object result = joinPoint.proceed();
            failed = isServerError(result);
            return result;
        } catch (Throwable t) {
            failed = true;
            if (root != null) {
                root.failed();
            }
            throw t;
        } finally {
            long nanos = System.nanoTime() - start;
            if (root != null) {
                root.close();
            }
            try {
                store.record(route, nanos, failed);
            } catch (Throwable t) {
                log.debug("record failed", t);
            }
            if (context != null) {
                TraceContext.finish();
                try {
                    traces.submit(context, route, failed, nanos);
                    writeTraceHeader(context.traceId());
                } catch (Throwable t) {
                    log.debug("trace submit failed", t);
                }
            }
        }
    }

    /**
     * Spring 里"失败"不等于"抛异常"：返回 {@code ResponseEntity} 的 5xx 是正常返回路径，
     * 异常被吞掉改写成状态码的实现也不会把异常抛到这里。只认异常会让这类接口的错误率永远是 0。
     */
    private boolean isServerError(Object result) {
        return result instanceof ResponseEntity<?> entity && entity.getStatusCode().is5xxServerError();
    }

    /** 响应头回传 traceId：调用方拿着它就能直接查这次请求的树。 */
    private void writeTraceHeader(String traceId) {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
                && attributes.getResponse() != null
                && !attributes.getResponse().isCommitted()) {
            attributes.getResponse().setHeader("X-Trace-Id", traceId);
        }
    }

    private String resolveRoute(ProceedingJoinPoint joinPoint) {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
            HttpServletRequest request = attributes.getRequest();
            Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
            if (pattern != null) {
                return request.getMethod() + " " + pattern;
            }
            return request.getMethod() + " " + request.getRequestURI();
        }
        return joinPoint.getSignature().toShortString();
    }
}
