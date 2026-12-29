package com.cjt.jvminsight.trace;

/**
 * 折叠后的树节点，扁平输出并带 {@code depth}，前端按深度缩进即可画成树。
 *
 * <p>扁平 + 深度这一形状是故意的：它同时也是火焰图的输入形态（root-to-leaf 拼起来就是一条折叠栈），
 * L4 换渲染方式即可，不用换数据结构。{@code selfMs = totalMs - 子节点 totalMs 之和}。
 */
public record TraceNode(
        String name,
        int depth,
        double startMs,
        double totalMs,
        double selfMs,
        double percent,
        boolean error,
        int children) {
}
