package com.cjt.jvminsight.trace;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 定长环形存储的合同：写满之后旧的必须被顶掉、最新的排在最前、按 id 查只能查到还在窗口里的。
 */
class TraceStoreTest {

    @Test
    void 只保留最近若干条且能按id查回() {
        TraceStore store = new TraceStore(true, 10);
        for (int i = 0; i < 15; i++) {
            TraceContext context = TraceContext.start("t-" + i);
            try (TraceScope ignored = context.enter("GET /api/slow")) {
                // 记录一条最简树
            }
            TraceContext.finish();
            store.submit(context, "GET /api/slow", false, 1_000_000L);
        }

        List<TraceStore.LiteTrace> recent = store.recent(20);
        assertEquals(10, recent.size());
        assertEquals(10, store.size());
        assertEquals("t-14", recent.get(0).traceId());
        assertEquals("t-5", recent.get(9).traceId());

        assertNotNull(store.find("t-14"));
        assertNull(store.find("t-1"));
        assertEquals(1, store.find("t-14").nodes().size());
        assertEquals(1.0, store.find("t-14").totalMs(), 0.001);
    }

    @Test
    void 关闭采样时不写任何树() {
        TraceStore store = new TraceStore(false, 10);
        TraceContext context = TraceContext.start("t-off");
        try (TraceScope ignored = context.enter("GET /api/slow")) {
            // 采集层照常进出，存储层不落盘
        }
        TraceContext.finish();
        store.submit(context, "GET /api/slow", false, 1_000_000L);

        assertEquals(0, store.size());
        assertEquals(0, store.recent(5).size());
        assertNull(store.find("t-off"));
    }
}
