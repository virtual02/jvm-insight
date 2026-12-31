package com.cjt.jvminsight.trace;

import com.cjt.jvminsight.agent.AgentHooks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 字节码埋点的进入/退出必须严格配对，否则深度计数一乱，整棵树就画歪。
 * 这里模拟三种真实会发生的情况：正常嵌套、异常跳层、跨请求残留。
 */
class AgentHooksPairingTest {

    @AfterEach
    void cleanup() {
        TraceContext.finish();
    }

    @Test
    void normal_nesting_closes_in_lifo_order() {
        TraceContext context = TraceContext.start(TraceContext.nextId());

        AgentHooks.enter("A");
        AgentHooks.enter("B");
        AgentHooks.exit("B");
        AgentHooks.exit("A");

        List<RawSpan> spans = context.spans();
        assertEquals(2, spans.size());
        assertEquals(0, spans.get(0).depth);
        assertEquals(1, spans.get(1).depth);
        assertTrue(spans.get(0).endNanos > 0, "外层应该被关闭");
        assertTrue(spans.get(1).endNanos > 0, "内层应该被关闭");
        assertFalse(spans.get(0).error);
    }

    @Test
    void skipped_exits_are_closed_as_failed_instead_of_leaking() {
        TraceContext context = TraceContext.start(TraceContext.nextId());

        AgentHooks.enter("A");
        AgentHooks.enter("B");
        AgentHooks.enter("C");
        // 模拟异常从 B、C 里直接抛穿：它们的 exit 根本没机会执行，只有 A 的退出发生
        AgentHooks.exit("A");

        List<RawSpan> spans = context.spans();
        assertEquals(3, spans.size());
        for (RawSpan span : spans) {
            assertTrue(span.endNanos > 0, span.name + " 必须被关闭，不能留成未闭合节点");
        }
        assertTrue(spans.get(1).error, "被跳过的内层标记为失败");
        assertTrue(spans.get(2).error, "被跳过的内层标记为失败");
        assertFalse(spans.get(0).error, "正常返回的外层不该被标失败");
    }

    @Test
    void leftover_frames_never_close_the_next_request() {
        TraceContext first = TraceContext.start(TraceContext.nextId());
        AgentHooks.enter("X");
        TraceContext.finish(); // 请求结束，但 X 的 exit 没来（线程被容器复用）

        TraceContext second = TraceContext.start(TraceContext.nextId());
        AgentHooks.enter("Y");
        AgentHooks.exit("Y");

        assertEquals(1, second.spans().size());
        assertTrue(second.spans().get(0).endNanos > 0);

        // 迟到的 X 退出也不能去关上一个请求的节点
        AgentHooks.exit("X");
        RawSpan stale = first.spans().get(0);
        assertNotNull(stale);
        assertEquals(0, stale.endNanos, "上一个请求的节点不该被后续请求的退出动作关闭");
    }
}
