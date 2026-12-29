package com.cjt.jvminsight.observe;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 观测存储的合同：窗口内的计数能对上、失败单独计、分位数按桶内原始样本排序求得、
 * 路由维度按 P95 降序。
 */
class MetricsStoreTest {

    private static final long MS = 1_000_000L;

    @Test
    void 窗口内计数与分位数按原始样本求得() {
        MetricsStore store = new MetricsStore(60, 2000);
        for (int i = 1; i <= 100; i++) {
            store.record("GET /api/x", i * MS, false);
        }

        MetricsStore.Snapshot snapshot = store.snapshot();

        assertEquals(100, snapshot.total());
        assertEquals(0, snapshot.errors());
        assertEquals(50.5, snapshot.avgMs(), 0.01);
        // 100 个样本，第 95 个（下标 94）即 p95
        assertEquals(95.0, snapshot.p95Ms(), 0.01);
        assertTrue(snapshot.p95Exact());
    }

    @Test
    void 失败请求单独计数且不改分位口径() {
        MetricsStore store = new MetricsStore(60, 2000);
        store.record("GET /api/flaky", 20 * MS, false);
        store.record("GET /api/flaky", 30 * MS, true);
        store.record("GET /api/flaky", 40 * MS, true);

        MetricsStore.Snapshot snapshot = store.snapshot();

        assertEquals(3, snapshot.total());
        assertEquals(3 - 1, snapshot.errors());
        assertEquals(66.67, snapshot.errRate(), 0.01);
        assertEquals(30.0, snapshot.avgMs(), 0.01);
    }

    @Test
    void 路由维度按P95降序排列() {
        MetricsStore store = new MetricsStore(60, 2000);
        for (int i = 0; i < 10; i++) {
            store.record("GET /api/fast", 2 * MS, false);
            store.record("GET /api/slow", 300 * MS, false);
        }

        MetricsStore.Snapshot snapshot = store.snapshot();

        assertEquals(2, snapshot.routeCount());
        assertEquals("GET /api/slow", snapshot.routes().get(0).route());
        assertEquals(300.0, snapshot.routes().get(0).p95Ms(), 0.01);
        assertEquals("GET /api/fast", snapshot.routes().get(1).route());
        assertEquals(10, snapshot.routes().get(1).count());
    }

    @Test
    void 样本上限之外只累加计数并把分位标记为近似() {
        MetricsStore store = new MetricsStore(60, 200);
        for (int i = 0; i < 500; i++) {
            store.record("GET /api/burst", 5 * MS, false);
        }

        MetricsStore.Snapshot snapshot = store.snapshot();

        assertEquals(500, snapshot.total());
        assertEquals(false, snapshot.p95Exact());
        assertEquals(5.0, snapshot.p95Ms(), 0.01);
    }
}
