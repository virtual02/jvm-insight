package com.cjt.jvminsight.jvm;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.management.MBeanServer;
import javax.management.ObjectName;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryUsage;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * JVM 内部指标：堆占用、GC 暂停、以及 Agent 那边的采样结果。
 *
 * <p>三个口径必须写清楚，否则数字看着对其实是错的：
 * <ul>
 *   <li>{@code used} 是采样时刻的即时值，不是峰值；看趋势用，判泄漏要看多次 GC 后的回落；</li>
 *   <li>{@code gcMsPerSec} 是两次采样之间 GC 累计耗时的差 ÷ 间隔，不是"当前这一次暂停"；</li>
 *   <li>Agent 的数据走 JMX 读，不共享类——Agent 由系统类加载器加载，应用在 Spring Boot 自己的
 *       类加载器里，两边唯一都认的东西是平台 MBeanServer 和系统属性。</li>
 * </ul>
 */
@Component
public class JvmProbeStore {

    /** 一分钟窗口，和 L1 的 60 格对齐，看板上一眼能对上时间轴。 */
    private static final int WINDOW = 60;

    private static final ObjectName AGENT_NAME;
    private static final boolean AGENT_AVAILABLE;

    static {
        ObjectName name = null;
        boolean available = false;
        try {
            name = new ObjectName("com.cjt.jvminsight.agent:type=Sampler");
            available = ManagementFactory.getPlatformMBeanServer().isRegistered(name);
        } catch (Exception ignored) {
            // Agent 没挂上就退化成"只有堆和 GC"，面板会明说
        }
        AGENT_NAME = name;
        AGENT_AVAILABLE = available;
    }

    private final MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
    private final List<GarbageCollectorMXBean> collectors = ManagementFactory.getGarbageCollectorMXBeans();

    private final Point[] ring = new Point[WINDOW];
    private long lastGcCount = -1;
    private long lastGcMs = -1;
    private long lastAtMs;

    private volatile Snapshot latest;

    public record Point(long atMs, long heapUsedMb, long heapCommittedMb, long gcMs, long gcCount) {
    }

    public record AgentInfo(boolean active, long samples, long intervalMs, long classes, long methods,
                            long distinctStacks, long dropped, List<String> collapsed) {
    }

    public record Snapshot(long atMs, long heapUsedMb, long heapCommittedMb, long heapMaxMb,
                           long gcCount, long gcTotalMs, long gcMsPerSec, long gcCountPerSec,
                           double avgPauseMs, AgentInfo agent, List<Point> series) {
    }

    @Scheduled(fixedRate = 1000)
    public void sample() {
        long now = System.currentTimeMillis();
        MemoryUsage heap = memory.getHeapMemoryUsage();

        long gcCount = 0;
        long gcMs = 0;
        for (GarbageCollectorMXBean collector : collectors) {
            gcCount += Math.max(0, collector.getCollectionCount());
            gcMs += Math.max(0, collector.getCollectionTime());
        }

        long dCount = lastGcCount < 0 ? 0 : gcCount - lastGcCount;
        long dMs = lastGcMs < 0 ? 0 : gcMs - lastGcMs;
        lastGcCount = gcCount;
        lastGcMs = gcMs;

        long usedMb = heap.getUsed() / 1048576L;
        long committedMb = heap.getCommitted() / 1048576L;
        long maxMb = heap.getMax() < 0 ? -1 : heap.getMax() / 1048576L;

        int slot = (int) ((now / 1000) % WINDOW);
        ring[slot] = new Point(now, usedMb, committedMb, dMs, dCount);

        List<Point> series = new ArrayList<>(WINDOW);
        for (int i = 1; i <= WINDOW; i++) {
            Point point = ring[(int) (((now / 1000) + i) % WINDOW)];
            if (point != null) {
                series.add(point);
            }
        }

        long pauseCount = series.stream().mapToLong(Point::gcCount).sum();
        long pauseMs = series.stream().mapToLong(Point::gcMs).sum();
        double avgPause = pauseCount == 0 ? 0 : (double) pauseMs / pauseCount;

        latest = new Snapshot(now, usedMb, committedMb, maxMb, gcCount, gcMs, dMs, dCount,
                Math.round(avgPause * 100) / 100.0, readAgent(slot), List.copyOf(series));
    }

    public Snapshot view() {
        Snapshot snapshot = latest;
        if (snapshot != null) {
            return snapshot;
        }
        sample();
        return latest;
    }

    private AgentInfo readAgent(int slot) {
        if (!AGENT_AVAILABLE) {
            return new AgentInfo(false, 0, 0, 0, 0, 0, 0, List.of());
        }
        try {
            MBeanServer server = ManagementFactory.getPlatformMBeanServer();
            // 注意：JMX 把 String[] 原样返回成数组，不是 List——按 List 强转会抛 ClassCastException，
            // 被下面的 catch 吞掉后表现为"Agent 明明在却显示未挂"
            Object collapsedAttr = server.getAttribute(AGENT_NAME, "CollapsedStacks");
            List<String> collapsed = collapsedAttr instanceof String[] array ? List.of(array) : List.of();
            return new AgentInfo(true,
                    (Long) server.getAttribute(AGENT_NAME, "Samples"),
                    (Long) server.getAttribute(AGENT_NAME, "IntervalMs"),
                    (Long) server.getAttribute(AGENT_NAME, "InstrumentedClasses"),
                    (Long) server.getAttribute(AGENT_NAME, "InstrumentedMethods"),
                    (Long) server.getAttribute(AGENT_NAME, "DistinctStacks"),
                    (Long) server.getAttribute(AGENT_NAME, "DroppedStacks"),
                    collapsed);
        } catch (Exception e) {
            return new AgentInfo(false, 0, 0, 0, 0, 0, 0, List.of());
        }
    }

    /** 面板上一行小字用的自述。 */
    public Map<String, Object> summary() {
        Snapshot snapshot = view();
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("heapUsedMb", snapshot.heapUsedMb());
        map.put("heapCommittedMb", snapshot.heapCommittedMb());
        map.put("heapMaxMb", snapshot.heapMaxMb());
        map.put("gcCount", snapshot.gcCount());
        map.put("gcTotalMs", snapshot.gcTotalMs());
        map.put("agentActive", snapshot.agent().active());
        return map;
    }
}
