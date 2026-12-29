package com.cjt.jvminsight.trace;

/**
 * 一次方法进入/退出记录。进入顺序即列表顺序，退出是 LIFO，所以只需 (成对时间, 深度) 就能还原整棵树，
 * 不需要在采集时维护父指针——这一点让埋点保持常量开销，树是在请求结束时一次性折叠出来的。
 */
public final class RawSpan {

    final String name;
    final int depth;
    final long startNanos;
    long endNanos;
    boolean error;

    RawSpan(String name, int depth, long startNanos) {
        this.name = name;
        this.depth = depth;
        this.startNanos = startNanos;
    }

    double totalMs() {
        return (endNanos - startNanos) / 1_000_000.0;
    }

    double startMs(long baseNanos) {
        return (startNanos - baseNanos) / 1_000_000.0;
    }
}
