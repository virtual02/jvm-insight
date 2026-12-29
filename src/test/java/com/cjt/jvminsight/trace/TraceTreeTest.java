package com.cjt.jvminsight.trace;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 折叠合同：进入顺序 + 深度必须还原出正确的父子关系，self 时间必须等于"总时长减子节点之和"，
 * 否则看板上的瓶颈归因会把时间算给错误的节点。
 */
class TraceTreeTest {

    @Test
    void 按深度还原父子并算出自身耗时() {
        List<RawSpan> spans = new ArrayList<>();
        spans.add(span("GET /api/slow", 0, 0, 100));
        spans.add(span("WorkService.payload", 1, 0, 5));
        spans.add(span("WorkService.digest", 1, 5, 55));
        spans.add(span("WorkService.verify", 1, 55, 80));
        spans.add(span("ChecksumService.sum", 2, 56, 79));
        spans.add(span("WorkService.settle", 1, 80, 100));

        List<TraceNode> nodes = TraceTree.build(spans, 0L);

        assertEquals(6, nodes.size());

        TraceNode root = nodes.get(0);
        assertEquals(0, root.depth());
        assertEquals(100.0, root.totalMs(), 0.001);
        assertEquals(4, root.children());
        // 子节点 5 + 50 + 25 + 20 = 100，根自身没有剩余
        assertEquals(0.0, root.selfMs(), 0.001);
        assertEquals(100.0, root.percent(), 0.001);

        TraceNode verify = nodes.get(3);
        assertEquals(1, verify.depth());
        assertEquals(25.0, verify.totalMs(), 0.001);
        // verify 内层 sum 占 23ms，剩下 2ms 是 verify 自己的开销
        assertEquals(2.0, verify.selfMs(), 0.001);
        assertEquals(1, verify.children());

        TraceNode sum = nodes.get(4);
        assertEquals(2, sum.depth());
        assertEquals(0, sum.children());
        assertEquals(23.0, sum.selfMs(), 0.001);
        assertEquals(23.0, sum.percent(), 0.001);
    }

    @Test
    void 异常节点打标记且不影响其它节点() {
        List<RawSpan> spans = new ArrayList<>();
        spans.add(span("GET /api/flaky", 0, 0, 30));
        RawSpan failed = span("WorkService.digest", 1, 0, 10);
        failed.error = true;
        spans.add(failed);
        spans.add(span("WorkService.settle", 1, 10, 30));

        List<TraceNode> nodes = TraceTree.build(spans, 0L);

        assertFalse(nodes.get(0).error());
        assertTrue(nodes.get(1).error());
        assertFalse(nodes.get(2).error());
        assertEquals(10.0, nodes.get(1).selfMs(), 0.001);
    }

    @Test
    void 折叠栈是火焰图那一套格式() {
        List<RawSpan> spans = new ArrayList<>();
        spans.add(span("GET /api/slow", 0, 0, 100));
        spans.add(span("WorkService.payload", 1, 0, 5));
        spans.add(span("WorkService.verify", 1, 55, 80));
        spans.add(span("ChecksumService.sum", 2, 56, 79));

        List<String> folded = TraceTree.foldedStacks(TraceTree.build(spans, 0L));

        assertEquals(2, folded.size());
        assertTrue(folded.contains("GET /api/slow;WorkService.payload 5.0"));
        assertTrue(folded.contains("GET /api/slow;WorkService.verify;ChecksumService.sum 23.0"));
    }

    @Test
    void 超出上限后停止记账并标记截断() {
        TraceContext context = TraceContext.start("t-limit");
        for (int i = 0; i < TraceContext.MAX_SPANS + 20; i++) {
            try (TraceScope ignored = context.enter("n" + i)) {
                // 只关心进出栈配平，不关心里面做什么
            }
        }
        TraceContext.finish();

        assertEquals(TraceContext.MAX_SPANS, context.spans().size());
        assertTrue(context.truncated());
    }

    private static RawSpan span(String name, int depth, long startMs, long endMs) {
        RawSpan span = new RawSpan(name, depth, startMs * 1_000_000L);
        span.endNanos = endMs * 1_000_000L;
        return span;
    }
}
