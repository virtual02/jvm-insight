package com.cjt.jvminsight.concurrency;

import org.springframework.stereotype.Service;

import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 被测的异步执行面：一个有界线程池（8 个工作线程 + 32 长度的队列），带埋点的拒绝与排队时长。
 *
 * <p>为什么要有界：无界队列的线程池永远不会拒绝任务，队列会一直涨到 OOM——
 * 那是把故障推到内存里，不是"没有故障"。这里队列满就直接拒绝，让上层看见背压。
 *
 * <p>三个必须能观测的量：<b>排队等了多久</b>（submit → 真正开跑）、<b>有多少被拒绝</b>、
 * <b>峰值用到几个线程</b>。只报"活跃线程数"的看板看不出池子已经满了。
 */
@Service
public class AsyncWorkService {

    private final ThreadPoolExecutor pool;
    private final AtomicLong rejected = new AtomicLong();
    private final AtomicLong submitted = new AtomicLong();
    private final AtomicLong completed = new AtomicLong();
    private final AtomicInteger peakActive = new AtomicInteger();

    /** 最近 4096 次排队时长（纳秒），环形覆盖；用来算平均与 P95，不做全量留存。 */
    private final long[] waitNanos = new long[4096];
    private final AtomicInteger waitCursor = new AtomicInteger();

    public AsyncWorkService() {
        AtomicInteger seq = new AtomicInteger();
        this.pool = new ThreadPoolExecutor(
                8, 8,
                60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(32),
                runnable -> {
                    Thread thread = new Thread(runnable, "biz-worker-" + seq.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                },
                (runnable, executor) -> {
                    rejected.incrementAndGet();
                    throw new RejectedExecutionException("queue full: " + executor.getQueue().size());
                });
        this.pool.allowCoreThreadTimeOut(false);
    }

    /** 提交一个"干活 ms 毫秒"的任务；队列满时抛出，由调用方翻译成 429。 */
    public void submit(int workMs) {
        submitted.incrementAndGet();
        long submitNanos = System.nanoTime();
        pool.execute(() -> {
            long waited = System.nanoTime() - submitNanos;
            int slot = waitCursor.getAndIncrement() & (waitNanos.length - 1);
            waitNanos[slot] = waited;
            int active = pool.getActiveCount();
            peakActive.accumulateAndGet(active, Math::max);
            try {
                if (workMs > 0) {
                    Thread.sleep(workMs);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                completed.incrementAndGet();
            }
        });
    }

    public ThreadPoolExecutor pool() {
        return pool;
    }

    public PoolSnapshot snapshot() {
        int active = pool.getActiveCount();
        peakActive.accumulateAndGet(active, Math::max);
        long done = completed.get();
        long sub = submitted.get();
        long rej = rejected.get();
        double[] waits = recentWaitsMs();
        double avg = Arrays.stream(waits).average().orElse(0);
        double p95 = percentile(waits, 0.95);
        return new PoolSnapshot(
                pool.getCorePoolSize(),
                pool.getMaximumPoolSize(),
                pool.getPoolSize(),
                active,
                pool.getQueue().size(),
                32,
                done,
                rej,
                sub,
                round(avg),
                round(p95),
                peakActive.get(),
                sub == 0 ? 0 : round(rej * 100.0 / sub));
    }

    private double[] recentWaitsMs() {
        int cursor = Math.min(waitCursor.get(), waitNanos.length);
        double[] out = new double[cursor];
        for (int i = 0; i < cursor; i++) {
            out[i] = waitNanos[i] / 1_000_000.0;
        }
        return out;
    }

    private static double percentile(double[] values, double q) {
        if (values.length == 0) {
            return 0;
        }
        double[] sorted = values.clone();
        Arrays.sort(sorted);
        int index = (int) Math.ceil(q * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(sorted.length - 1, index))];
    }

    private static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }

    public record PoolSnapshot(
            int core,
            int max,
            int poolSize,
            int active,
            int queue,
            int queueCapacity,
            long completed,
            long rejected,
            long submitted,
            double waitAvgMs,
            double waitP95Ms,
            int peakActive,
            double rejectRate) {
    }
}
