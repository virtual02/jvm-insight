package com.cjt.jvminsight.trace;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 最近若干条完整调用树的内存存储。
 *
 * <p>只保留定长环形数组：L2 的价值在"最近几次慢请求长什么样"，不在长期留存——长期留存是 collector 的事。
 * 树在写入时折叠好，查询只做拷贝，不给观测接口添延迟。
 */
@Component
public class TraceStore {

    public record LiteTrace(
            String traceId,
            String route,
            long startTs,
            double totalMs,
            boolean failed,
            boolean truncated,
            int spanCount,
            List<TraceNode> nodes,
            List<String> folded) {
    }

    private final boolean enabled;
    private final int keep;
    private final LiteTrace[] ring;
    private long writes;

    public TraceStore(@Value("${jvminsight.trace.enabled:true}") boolean enabled,
                      @Value("${jvminsight.trace.keep:100}") int keep) {
        this.enabled = enabled;
        this.keep = Math.max(10, keep);
        this.ring = new LiteTrace[this.keep];
    }

    public boolean enabled() {
        return enabled;
    }

    public int keep() {
        return keep;
    }

    public void submit(TraceContext context, String route, boolean failed, long totalNanos) {
        if (!enabled || context == null) {
            return;
        }
        List<RawSpan> spans = context.spans();
        if (spans.isEmpty()) {
            return;
        }
        List<TraceNode> nodes = TraceTree.build(spans, context.startNanos());
        LiteTrace trace = new LiteTrace(
                context.traceId(),
                route,
                System.currentTimeMillis(),
                totalNanos / 1_000_000.0,
                failed,
                context.truncated(),
                spans.size(),
                nodes,
                TraceTree.foldedStacks(nodes));
        synchronized (this) {
            ring[(int) (writes++ % keep)] = trace;
        }
    }

    /** 新到旧。 */
    public synchronized List<LiteTrace> recent(int limit) {
        int cap = Math.max(1, Math.min(limit, keep));
        List<LiteTrace> out = new ArrayList<>(cap);
        for (int i = 1; i <= keep && out.size() < cap; i++) {
            int index = (int) Math.floorMod(writes - i, keep);
            LiteTrace trace = ring[index];
            if (trace == null) {
                break;
            }
            out.add(trace);
        }
        return out;
    }

    public synchronized LiteTrace find(String traceId) {
        if (traceId == null) {
            return null;
        }
        for (LiteTrace trace : ring) {
            if (trace != null && trace.traceId().equals(traceId)) {
                return trace;
            }
        }
        return null;
    }

    public synchronized int size() {
        return (int) Math.min(writes, keep);
    }
}
