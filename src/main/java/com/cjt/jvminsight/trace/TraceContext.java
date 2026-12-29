package com.cjt.jvminsight.trace;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 单次请求的采集上下文，ThreadLocal 持有，请求结束必须 {@link #finish()} 清掉（否则线程池复用会串数据）。
 *
 * <p>采集只做两件事：进栈时记一个 (名字, 深度, 进入时间)，出栈时补上退出时间。
 * 深度单调变化，所以后面用一次线性扫描就能把父子关系还原出来。
 */
public final class TraceContext {

    /** 单请求最多记录的节点数：超过后只继续走业务，不再记账（防止递归/大循环把内存吃穿）。 */
    public static final int MAX_SPANS = 512;

    private static final ThreadLocal<TraceContext> CURRENT = new ThreadLocal<>();
    private static final AtomicLong SEQ = new AtomicLong();

    private final String traceId;
    private final long startNanos = System.nanoTime();
    private final List<RawSpan> spans = new ArrayList<>(16);
    private int depth = -1;
    private boolean truncated;

    private TraceContext(String traceId) {
        this.traceId = traceId;
    }

    public static TraceContext start(String traceId) {
        TraceContext context = new TraceContext(traceId);
        CURRENT.set(context);
        return context;
    }

    /** 当前线程正在采集的上下文，不在请求线程里时为 null。 */
    public static TraceContext current() {
        return CURRENT.get();
    }

    /** 结束采集并清理 ThreadLocal，返回上下文交给调用方去折叠成树。 */
    public static TraceContext finish() {
        TraceContext context = CURRENT.get();
        CURRENT.remove();
        return context;
    }

    /** 进程内自增 ID，够用且可读；跨实例要唯一时换成雪花或 traceparent 透传。 */
    public static String nextId() {
        return "jvm-" + String.format("%010x", SEQ.incrementAndGet());
    }

    public String traceId() {
        return traceId;
    }

    public long startNanos() {
        return startNanos;
    }

    public List<RawSpan> spans() {
        return spans;
    }

    public boolean truncated() {
        return truncated;
    }

    /** 进入一个节点。传字面名字而不是对象，避免名字必须在埋点处构造。 */
    public TraceScope enter(String name) {
        depth++;
        if (spans.size() >= MAX_SPANS) {
            truncated = true;
            return new TraceScope(this, null);
        }
        RawSpan span = new RawSpan(name, depth, System.nanoTime());
        spans.add(span);
        return new TraceScope(this, span);
    }

    void exit(RawSpan span, boolean failed) {
        if (span != null) {
            span.endNanos = System.nanoTime();
            span.error = failed;
        }
        depth--;
    }
}
