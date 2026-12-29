package com.cjt.jvminsight.trace;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * 把按进入顺序排列的 span 序列折叠成树。
 *
 * <p>没有父指针也能建树：深度是单调的栈结构，从左到右扫一遍，遇到深度不大于栈顶的就弹栈，
 * 剩下的栈顶就是父亲。O(n)，一次分配，请求结束时做一次。
 */
public final class TraceTree {

    private TraceTree() {
    }

    public static List<TraceNode> build(List<RawSpan> spans, long baseNanos) {
        if (spans == null || spans.isEmpty()) {
            return List.of();
        }
        long now = System.nanoTime();
        for (RawSpan span : spans) {
            if (span.endNanos <= 0) {
                // 极端情况下线程被打断导致没有出栈：按"到此为止"兜底，宁可少记也不要出现负数时长
                span.endNanos = now;
            }
        }

        double rootTotalMs = spans.get(0).totalMs();
        if (rootTotalMs <= 0) {
            rootTotalMs = Math.max(0.001, (now - baseNanos) / 1_000_000.0);
        }

        Map<RawSpan, double[]> childAgg = new IdentityHashMap<>();
        Deque<RawSpan> stack = new ArrayDeque<>();
        for (RawSpan span : spans) {
            while (!stack.isEmpty() && stack.peekLast().depth >= span.depth) {
                stack.pollLast();
            }
            RawSpan parent = stack.peekLast();
            if (parent != null) {
                double[] agg = childAgg.computeIfAbsent(parent, key -> new double[2]);
                agg[0] += span.totalMs();
                agg[1] += 1;
            }
            stack.addLast(span);
        }

        List<TraceNode> nodes = new ArrayList<>(spans.size());
        for (RawSpan span : spans) {
            double total = span.totalMs();
            double[] agg = childAgg.get(span);
            double childSum = agg == null ? 0 : agg[0];
            int children = agg == null ? 0 : (int) agg[1];
            double self = Math.max(0, total - childSum);
            nodes.add(new TraceNode(
                    span.name,
                    span.depth,
                    span.startMs(baseNanos),
                    total,
                    self,
                    Math.min(100.0, total / rootTotalMs * 100.0),
                    span.error,
                    children));
        }
        return nodes;
    }

    /** root-to-leaf 的折叠栈，L4 火焰图直接吃这个格式（每行 {@code a;b;c 毫秒}）。 */
    public static List<String> foldedStacks(List<TraceNode> nodes) {
        List<String> out = new ArrayList<>();
        Deque<String> path = new ArrayDeque<>();
        for (TraceNode node : nodes) {
            while (path.size() > node.depth()) {
                path.pollLast();
            }
            path.addLast(node.name());
            if (node.children() == 0) {
                out.add(String.join(";", path) + " " + String.format("%.1f", node.selfMs()));
            }
        }
        return out;
    }
}
