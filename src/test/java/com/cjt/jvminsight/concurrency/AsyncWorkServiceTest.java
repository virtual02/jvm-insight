package com.cjt.jvminsight.concurrency;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 有界池的合同：8 个工人 + 32 个队列位，第 41 个任务必须被拒绝，而且拒绝要能被读出来。
 *
 * <p>这是"背压是否真的生效"的唯一硬证据——只看活跃线程数是看不出池子已经满了的。
 */
class AsyncWorkServiceTest {

    @Test
    void 队列满之后明确拒绝并计入快照() throws Exception {
        AsyncWorkService service = new AsyncWorkService();
        CountDownLatch gate = new CountDownLatch(1);
        try {
            // 先把 8 个工人全部占住
            for (int i = 0; i < 8; i++) {
                service.pool().execute(() -> {
                    try {
                        gate.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            awaitActive(service, 8);

            // 队列 32 个位置全部填满
            for (int i = 0; i < 32; i++) {
                service.submit(5000);
            }
            AsyncWorkService.PoolSnapshot full = service.snapshot();
            assertEquals(32, full.queue());
            assertEquals(8, full.active());

            // 第 41 个任务：拒绝
            assertThrows(RejectedExecutionException.class, () -> service.submit(5000));

            AsyncWorkService.PoolSnapshot after = service.snapshot();
            assertEquals(1, after.rejected());
            // 只统计走 submit 的：8 个占位任务直接进了池子，不经过 submit
            assertEquals(33, after.submitted());
            assertTrue(after.rejectRate() > 3.0 && after.rejectRate() < 3.1, "拒绝率应为 1/33≈3.03，实际 " + after.rejectRate());
        } finally {
            gate.countDown();
            service.pool().shutdownNow();
        }
    }

    @Test
    void 任务完成后计入完成数且排队时长可读() throws Exception {
        AsyncWorkService service = new AsyncWorkService();
        try {
            for (int i = 0; i < 6; i++) {
                service.submit(10);
            }
            long deadline = System.currentTimeMillis() + 3000;
            while (service.snapshot().completed() < 6 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            AsyncWorkService.PoolSnapshot snapshot = service.snapshot();
            assertEquals(6, snapshot.completed());
            assertEquals(0, snapshot.rejected());
            assertTrue(snapshot.waitP95Ms() >= 0);
        } finally {
            service.pool().shutdownNow();
        }
    }

    private static void awaitActive(AsyncWorkService service, int expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 2000;
        while (service.snapshot().active() < expected && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
    }
}
