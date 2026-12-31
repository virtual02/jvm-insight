package com.cjt.jvminsight.concurrency;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 线程栈采样：每 500ms 抓一次所有线程的栈顶，连续两次栈顶相同就累加"停留时长"。
 *
 * <p>这是"火焰图之外"的另一半信息：火焰图告诉你时间花在哪些方法上，
 * 栈顶停留告诉你<b>现在有哪个线程卡在哪儿、卡了多久</b>——排查卡死、锁等待、连接池耗尽时的第一手证据。
 *
 * <p>只用 {@code Thread.getAllStackTraces()}（JVM 自带的 safepoint 采样），不依赖 Agent。
 * 代价是每次采样会让所有线程走到 safepoint，所以间隔取 500ms 而不是 10ms。
 */
@Component
public class ThreadSampler {

    /** 单次快照最多回传多少个线程（按停留时长降序）。 */
    private static final int TOP_N = 14;

    private final Map<Long, Track> tracks = new HashMap<>();
    private volatile Snapshot latest = Snapshot.empty();

    @Scheduled(fixedRate = 500L)
    public void sample() {
        long now = System.currentTimeMillis();
        Map<Thread, StackTraceElement[]> stacks = Thread.getAllStackTraces();
        Map<String, Integer> states = new TreeMap<>();
        Map<Long, Track> next = new HashMap<>(stacks.size() * 2);
        List<ThreadView> views = new ArrayList<>(stacks.size());

        for (Map.Entry<Thread, StackTraceElement[]> entry : stacks.entrySet()) {
            Thread thread = entry.getKey();
            StackTraceElement[] trace = entry.getValue();
            if (trace == null || trace.length == 0) {
                continue;
            }
            String top = frame(trace[0]);
            String state = thread.getState().name();
            states.merge(state, 1, Integer::sum);

            Track track = tracks.get(thread.getId());
            if (track == null || !track.top.equals(top)) {
                track = new Track(top, now, state);
            }
            track.state = state;
            next.put(thread.getId(), track);

            boolean poolThread = thread.getName().startsWith("biz-worker-");
            boolean idle = top.startsWith("java.util.concurrent.ThreadPoolExecutor.getTask")
                    || top.startsWith("jdk.internal.misc.Unsafe.park")
                    || top.startsWith("java.lang.Object.wait");
            // 采样线程自己不算观测对象：它每 500ms dump 一次栈，栈顶永远是 dumpThreads。
            // 状态计数仍然算它（它是真实存在的线程），只是不进"栈顶停留"榜。
            if (top.contains("Thread.dumpThreads")) {
                continue;
            }
            views.add(new ThreadView(
                    thread.getName(),
                    state,
                    top,
                    // 停留时长对外一律毫秒：前端按 >=1000 判长阻塞，单位错了整块面板就废了
                    (double) (now - track.since),
                    poolThread,
                    thread.isDaemon(),
                    poolThread && !idle));
        }

        synchronized (tracks) {
            tracks.clear();
            tracks.putAll(next);
        }

        // 排序优先级：池子里正在干活的 > 被锁阻塞的 > 其余（按停留时长降序）。
        // 用负号把"干活"顶到升序最前面——写正号会把空闲线程排在最前，正好反了。
        views.sort(Comparator.<ThreadView>comparingInt(v -> v.busy() ? -2 : ("BLOCKED".equals(v.state()) ? -1 : 0))
                .thenComparing(Comparator.comparingDouble(ThreadView::stuckMs).reversed()));
        int longBusy = 0;
        for (ThreadView view : views) {
            if (view.stuckMs() >= 1000 && (view.busy() || "BLOCKED".equals(view.state()))) {
                longBusy++;
            }
        }
        List<ThreadView> top = views.size() > TOP_N ? new ArrayList<>(views.subList(0, TOP_N)) : views;
        latest = new Snapshot(now, states, views.size(), longBusy, top);
    }

    public Snapshot latest() {
        return latest;
    }

    private static String frame(StackTraceElement element) {
        return element.getClassName() + "." + element.getMethodName()
                + (element.getLineNumber() > 0 ? ":" + element.getLineNumber() : "");
    }

    private static final class Track {
        final String top;
        final long since;
        String state;

        Track(String top, long since, String state) {
            this.top = top;
            this.since = since;
            this.state = state;
        }
    }

    public record ThreadView(
            String name,
            String state,
            String top,
            double stuckMs,
            boolean poolThread,
            boolean daemon,
            boolean busy) {
    }

    public record Snapshot(
            long ts,
            Map<String, Integer> states,
            int total,
            int longBusy,
            List<ThreadView> top) {

        static Snapshot empty() {
            return new Snapshot(0, Map.of(), 0, 0, List.of());
        }
    }
}
