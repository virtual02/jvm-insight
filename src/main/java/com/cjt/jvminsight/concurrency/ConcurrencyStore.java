package com.cjt.jvminsight.concurrency;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 并发面的秒级时间轴：每秒采一次池子的活跃/排队，并把完成数与拒绝数摊成"当秒增量"。
 *
 * <p>活跃线程数和队列长度是<b>瞬时值</b>，直接连起来画线没有意义——一秒内的抖动会全丢掉。
 * 这里按秒采样并按秒统计增量，才看得出"队列从哪一秒开始堆起来、拒绝从哪一秒开始出现"。
 */
@Component
public class ConcurrencyStore {

    private static final int WINDOW = 60;

    private final AsyncWorkService async;
    private final ThreadSampler sampler;
    private final Point[] ring = new Point[WINDOW];
    private int cursor;
    private long lastCompleted;
    private long lastRejected;

    public ConcurrencyStore(AsyncWorkService async, ThreadSampler sampler) {
        this.async = async;
        this.sampler = sampler;
    }

    @Scheduled(fixedRate = 1000L)
    public synchronized void tick() {
        AsyncWorkService.PoolSnapshot pool = async.snapshot();
        long completedDelta = Math.max(0, pool.completed() - lastCompleted);
        long rejectedDelta = Math.max(0, pool.rejected() - lastRejected);
        lastCompleted = pool.completed();
        lastRejected = pool.rejected();
        ring[cursor % WINDOW] = new Point(
                System.currentTimeMillis() / 1000,
                pool.active(),
                pool.queue(),
                completedDelta,
                rejectedDelta);
        cursor++;
    }

    /** 时间正序（旧 → 新），未填满的格子不出现在结果里。 */
    public synchronized List<Point> series() {
        int size = Math.min(cursor, WINDOW);
        List<Point> out = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            Point point = ring[(cursor - size + i) % WINDOW];
            if (point != null) {
                out.add(point);
            }
        }
        return out;
    }

    public Map<String, Object> view() {
        AsyncWorkService.PoolSnapshot pool = async.snapshot();
        ThreadSampler.Snapshot threads = sampler.latest();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("pool", pool);
        body.put("series", series());
        body.put("states", threads.states());
        body.put("threadCount", threads.total());
        body.put("longBusy", threads.longBusy());
        body.put("threads", threads.top());
        body.put("sampledAt", threads.ts());
        return body;
    }

    public record Point(long t, int active, int queue, long completed, long rejected) {
    }
}
