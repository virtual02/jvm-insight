package com.cjt.jvminsight.observe;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * 接口耗时观测存储。
 *
 * <p>按秒分桶的环形缓冲：每个桶只装"那一秒"的请求，写入时若发现桶里记的是别的一秒，
 * 说明这一格已经被 60 秒前的旧数据占用，直接原地清零复用，因此不需要任何清理任务。
 *
 * <p>分位数用桶内保留的原始耗时排序求得（这是本层唯一精确的做法）；每桶样本上限
 * 见 {@code jvminsight.max-samples-per-second}，超出后只累加计数，分位数降级为采样估计，
 * 快照里的 {@code p95Exact} 会标出这一情况。
 */
@Component
public class MetricsStore {

    public record Point(long t, int count, int errors, double avgMs, double p95Ms, double maxMs) {
    }

    public record RouteView(String route, long count, long errors, double avgMs, double p95Ms, double maxMs) {
    }

    public record Snapshot(long ts, long uptimeMs, int windowSeconds, int total, int errors,
                           double qps, double errRate, double avgMs, double p95Ms, int routeCount,
                           List<Point> points, List<RouteView> routes, Map<String, Integer> hist,
                           int sampleLimit, boolean p95Exact, boolean routeStatsSinceStart) {
    }

    private static final double[] HIST_BOUNDS = {1, 5, 10, 25, 50, 100, 250, 500, 1000, 5000};
    private static final String[] HIST_LABELS = {"<1ms", "1-5ms", "5-10ms", "10-25ms", "25-50ms",
            "50-100ms", "100-250ms", "250-500ms", "0.5-1s", "1-5s", ">=5s"};
    private static final int ROUTE_SAMPLE_CAPACITY = 4096;

    private final long startedAt = System.currentTimeMillis();
    private final int windowSeconds;
    private final int maxSamplesPerSecond;
    private final Bucket[] buckets;
    private final ConcurrentHashMap<String, RouteAccumulator> routes = new ConcurrentHashMap<>();

    public MetricsStore(@Value("${jvminsight.window-seconds:60}") int windowSeconds,
                        @Value("${jvminsight.max-samples-per-second:2000}") int maxSamplesPerSecond) {
        this.windowSeconds = Math.max(10, windowSeconds);
        this.maxSamplesPerSecond = Math.max(200, maxSamplesPerSecond);
        this.buckets = new Bucket[this.windowSeconds];
        for (int i = 0; i < buckets.length; i++) {
            buckets[i] = new Bucket();
        }
    }

    public void record(String route, long nanos, boolean failed) {
        long second = System.currentTimeMillis() / 1000L;
        int slot = (int) (second % windowSeconds);
        buckets[slot].add(second, nanos, failed, maxSamplesPerSecond);
        routes.computeIfAbsent(route, RouteAccumulator::new).add(nanos, failed);
    }

    public Snapshot snapshot() {
        long nowSec = System.currentTimeMillis() / 1000L;
        List<Point> points = new ArrayList<>(windowSeconds);
        List<Integer> allSamples = new ArrayList<>(4096);
        Map<String, Integer> hist = new LinkedHashMap<>();
        for (String label : HIST_LABELS) {
            hist.put(label, 0);
        }

        int total = 0;
        int errors = 0;
        long sumNanos = 0L;
        int dropped = 0;

        for (int offset = windowSeconds - 1; offset >= 0; offset--) {
            long sec = nowSec - offset;
            View v = buckets[(int) (sec % windowSeconds)].view(sec);
            total += v.count();
            errors += v.errors();
            sumNanos += v.sumNanos();
            dropped += v.dropped();
            for (int sample : v.samples()) {
                allSamples.add(sample);
                hist.merge(histLabel(sample), 1, Integer::sum);
            }
            double avg = v.count() == 0 ? 0d : v.sumNanos() / 1_000_000d / v.count();
            double p95 = v.count() == 0 ? 0d : percentile(v.samples(), 0.95) * 1.0;
            points.add(new Point(sec, v.count(), v.errors(), round(avg), round(p95),
                    round(v.maxNanos() / 1_000_000d)));
        }

        int[] merged = allSamples.stream().mapToInt(Integer::intValue).toArray();
        double p95 = merged.length == 0 ? 0d : percentile(merged, 0.95);
        double avg = total == 0 ? 0d : sumNanos / 1_000_000d / total;

        List<RouteView> routeViews = new ArrayList<>(routes.size());
        for (RouteAccumulator acc : routes.values()) {
            routeViews.add(acc.view());
        }
        routeViews.sort(Comparator.comparingDouble(RouteView::p95Ms).reversed()
                .thenComparing(Comparator.comparingLong(RouteView::count).reversed()));

        return new Snapshot(System.currentTimeMillis(), System.currentTimeMillis() - startedAt,
                windowSeconds, total, errors,
                round(total / (double) windowSeconds), round(total == 0 ? 0d : errors * 100d / total),
                round(avg), round(p95), routeViews.size(),
                points, routeViews, hist, maxSamplesPerSecond, dropped == 0, true);
    }

    private static double percentile(int[] values, double ratio) {
        if (values.length == 0) {
            return 0d;
        }
        int[] copy = Arrays.copyOf(values, values.length);
        Arrays.sort(copy);
        int index = (int) Math.ceil(ratio * copy.length) - 1;
        return copy[Math.max(0, Math.min(copy.length - 1, index))];
    }

    private static String histLabel(int millis) {
        for (int i = 0; i < HIST_BOUNDS.length; i++) {
            if (millis < HIST_BOUNDS[i]) {
                return HIST_LABELS[i];
            }
        }
        return HIST_LABELS[HIST_LABELS.length - 1];
    }

    private static double round(double value) {
        return Math.round(value * 100d) / 100d;
    }

    private record View(int count, int errors, long sumNanos, long maxNanos, int[] samples, int dropped) {
        static final View EMPTY = new View(0, 0, 0L, 0L, new int[0], 0);
    }

    /** 一秒一格；第二次写入发现不是同一秒就地清零。 */
    private static final class Bucket {
        private long second = Long.MIN_VALUE;
        private int count;
        private int errors;
        private long sumNanos;
        private long maxNanos;
        private int[] samples = new int[128];
        private int sampleCount;
        private int dropped;

        synchronized void add(long sec, long nanos, boolean failed, int sampleLimit) {
            if (sec != second) {
                second = sec;
                count = 0;
                errors = 0;
                sumNanos = 0L;
                maxNanos = 0L;
                sampleCount = 0;
                dropped = 0;
            }
            count++;
            if (failed) {
                errors++;
            }
            sumNanos += nanos;
            if (nanos > maxNanos) {
                maxNanos = nanos;
            }
            if (sampleCount < sampleLimit) {
                if (sampleCount == samples.length) {
                    samples = Arrays.copyOf(samples, Math.min(sampleLimit, samples.length * 2));
                }
                samples[sampleCount++] = (int) Math.min(Integer.MAX_VALUE, nanos / 1_000_000L);
            } else {
                dropped++;
            }
        }

        synchronized View view(long sec) {
            if (sec != second) {
                return View.EMPTY;
            }
            return new View(count, errors, sumNanos, maxNanos, Arrays.copyOf(samples, sampleCount), dropped);
        }
    }

    /** 路由维度自进程启动累计；P95 基于最近若干样本的环形覆盖，不是全量。 */
    private static final class RouteAccumulator {
        private final String route;
        private final LongAdder count = new LongAdder();
        private final LongAdder errors = new LongAdder();
        private final LongAdder sumNanos = new LongAdder();
        private final AtomicLong maxNanos = new AtomicLong();
        private final int[] samples = new int[ROUTE_SAMPLE_CAPACITY];
        private final AtomicInteger cursor = new AtomicInteger();
        private final AtomicInteger filled = new AtomicInteger();

        RouteAccumulator(String route) {
            this.route = route;
        }

        void add(long nanos, boolean failed) {
            count.increment();
            if (failed) {
                errors.increment();
            }
            sumNanos.add(nanos);
            maxNanos.accumulateAndGet(nanos, Math::max);
            int index = cursor.getAndUpdate(i -> (i + 1) % ROUTE_SAMPLE_CAPACITY);
            samples[index] = (int) Math.min(Integer.MAX_VALUE, nanos / 1_000_000L);
            if (filled.get() < ROUTE_SAMPLE_CAPACITY) {
                filled.incrementAndGet();
            }
        }

        RouteView view() {
            long c = count.sum();
            long e = errors.sum();
            long sum = sumNanos.sum();
            int n = Math.min(filled.get(), ROUTE_SAMPLE_CAPACITY);
            int[] copy = Arrays.copyOf(samples, n);
            double p95 = n == 0 ? 0d : percentile(copy, 0.95);
            return new RouteView(route, c, e, c == 0 ? 0d : round(sum / 1_000_000d / c),
                    round(p95), round(maxNanos.get() / 1_000_000d));
        }
    }
}
