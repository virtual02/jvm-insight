package com.cjt.jvminsight.concurrency;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 采样合同：能看见当前线程；同一个栈顶跨两次采样会累加停留时长。
 *
 * <p>停留时长是这套采样的核心输出——没有它，"线程卡住了"就只是一句感觉，
 * 有了它才能说"卡在 Object.wait 上 1.2 秒"。
 */
class ThreadSamplerTest {

    @Test
    void 能采到线程并统计状态() {
        ThreadSampler sampler = new ThreadSampler();
        sampler.sample();

        ThreadSampler.Snapshot snapshot = sampler.latest();
        assertTrue(snapshot.total() > 0);
        assertTrue(snapshot.states().getOrDefault("RUNNABLE", 0) > 0);
        assertFalse(snapshot.top().isEmpty());
        // 榜单只回传有限条，且按"在干活 > 被锁阻塞 > 其它"优先
        assertTrue(snapshot.top().size() <= 14);
    }

    @Test
    void 同一栈顶连续采样会累加停留时长() throws Exception {
        ThreadSampler sampler = new ThreadSampler();
        Object lock = new Object();
        Thread blocked = new Thread(() -> {
            synchronized (lock) {
                try {
                    Thread.sleep(2500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }, "test-blocked-worker");
        blocked.setDaemon(true);
        blocked.start();

        // 第一次采样前先等它真正进入 sleep：线程刚起时栈顶还在 run() / lambda，
        // 立刻采样会把"进入 sleep"当成一次栈顶变化，停留时长被重置
        Thread.sleep(400);
        sampler.sample();
        Thread.sleep(700);
        sampler.sample();

        ThreadSampler.ThreadView view = sampler.latest().top().stream()
                .filter(v -> v.name().equals("test-blocked-worker"))
                .findFirst()
                .orElse(null);
        assertNotNull(view, "阻塞线程应出现在快照里");
        assertTrue(view.stuckMs() >= 500, "停留时长应随时间累加，实际 " + view.stuckMs());
        assertTrue(view.top().contains("Thread.sleep"), "栈顶应是 sleep，实际 " + view.top());

        blocked.join(2000);
    }
}
