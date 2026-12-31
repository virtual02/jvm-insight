package com.cjt.jvminsight.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * 栈采样器：每 {@code intervalMs} 抓一次全进程线程栈，把"从我们的代码进来一直到栈顶"的那一段
 * 聚合成折叠栈（火焰图的输入格式）。
 *
 * <p>为什么放在 Agent 里而不是应用里：premain 在 main 之前跑，采样线程从第一个类被加载就开始计时，
 * 不会漏掉启动那段；而且它是系统类加载器里的一个独立线程，业务代码删掉也不会带走它。
 *
 * <p>为什么有 {@code MAX_STACKS} 上限：压测下不同栈会持续产生新的（参数、分支、行号），
 * 无上限就是内存泄漏。超了就丢新栈并计数——丢了多少要能被看到，不然"显示少了"会被误读成"负载变轻了"。
 */
public class StackSampler implements StackSamplerMBean {

    private static final int MAX_STACKS = 4096;
    private static final int MAX_DEPTH = 32;
    private static final String APP_PREFIX = "com.cjt.jvminsight";
    /** 观测层自己的包：采样时一律跳过，否则火焰图上会出现"耗时统计在统计耗时"的自我纠缠。 */
    private static final String[] INFRA = {
            "com.cjt.jvminsight.observe.", "com.cjt.jvminsight.trace.",
            "com.cjt.jvminsight.agent.", "com.cjt.jvminsight.concurrency.",
            "com.cjt.jvminsight.jvm."
    };

    private final long intervalMs;
    private final long windowMs;
    private volatile ConcurrentHashMap<String, LongAdder> stacks = new ConcurrentHashMap<>();
    private final AtomicLong samples = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private volatile long windowStart = System.currentTimeMillis();
    private volatile Thread worker;

    public StackSampler(long intervalMs, long windowSeconds) {
        this.intervalMs = intervalMs;
        this.windowMs = Math.max(5, windowSeconds) * 1000L;
    }

    public void start() {
        Thread thread = new Thread(this::loop, "insight-sampler");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        worker = thread;
        thread.start();
    }

    private void loop() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                collect();
                // 滚动窗口：每满一个窗口就换一张新的聚合表。否则启动期那些一次性栈
                // （类加载、扫盘）会永久占着火焰图，越跑越看不出"现在"在干嘛。
                if (System.currentTimeMillis() - windowStart >= windowMs) {
                    stacks = new ConcurrentHashMap<>();
                    windowStart = System.currentTimeMillis();
                }
                Thread.sleep(intervalMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Throwable ignored) {
                // 采样线程死掉等于观测瞎掉，任何异常都吞掉继续
            }
        }
    }

    private void collect() {
        Map<Thread, StackTraceElement[]> dump = Thread.getAllStackTraces();
        Thread self = worker;
        ConcurrentHashMap<String, LongAdder> current = stacks;
        for (Map.Entry<Thread, StackTraceElement[]> entry : dump.entrySet()) {
            if (entry.getKey() == self) {
                continue;
            }
            String collapsed = collapse(entry.getValue());
            if (collapsed == null) {
                continue;
            }
            samples.incrementAndGet();
            LongAdder adder = current.get(collapsed);
            if (adder != null) {
                adder.increment();
                continue;
            }
            if (current.size() >= MAX_STACKS) {
                dropped.incrementAndGet();
                continue;
            }
            current.computeIfAbsent(collapsed, key -> new LongAdder()).increment();
        }
    }

    /**
     * 栈是从栈顶往栈底排的。找出最靠栈底的那个"我们的帧"当入口，往上收到栈顶。
     *
     * <p>中间那些 Spring 代理、反射、AspectJ 的帧全部丢掉，只留两类：**我们的帧**和**栈顶那一帧**。
     * 理由很实际——一个 {@code DemoController.slow → WorkService.settle} 的调用，中间隔着十几层
     * {@code CglibAopProxy.intercept}，全画出来火焰图就变成一张框架目录，看不出"我的代码卡在哪"。
     * 丢掉的是"谁调用的"，保留的是"卡在什么上"，后者才是要看的东西。丢弃行为在面板上写明。
     */
    private String collapse(StackTraceElement[] frames) {
        int entry = -1;
        for (int i = 0; i < frames.length; i++) {
            String className = frames[i].getClassName();
            if (className.startsWith(APP_PREFIX) && !isInfra(className)) {
                entry = i;
            }
        }
        if (entry < 0) {
            return null;
        }
        StringBuilder builder = new StringBuilder(192);
        String previous = null;
        int depth = 0;
        for (int i = entry; i >= 0 && depth < MAX_DEPTH; i--, depth++) {
            String className = frames[i].getClassName();
            boolean ours = className.startsWith(APP_PREFIX) && !isInfra(className);
            boolean leaf = i == 0;
            if (!ours && !leaf) {
                continue;
            }
            String name = shortName(className) + "." + frames[i].getMethodName();
            // 同一帧连续出现两次（代理调自己）只留一份，否则火焰图上会出现同名父子，看着像递归
            if (name.equals(previous)) {
                continue;
            }
            if (builder.length() > 0) {
                builder.append(';');
            }
            builder.append(name);
            previous = name;
        }
        return builder.length() == 0 ? null : builder.toString();
    }

    private static boolean isInfra(String className) {
        for (String prefix : INFRA) {
            if (className.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private String shortName(String className) {
        String trimmed = className.startsWith(APP_PREFIX + ".") ? className.substring(APP_PREFIX.length() + 1) : className;
        int dollar = trimmed.indexOf('$');
        return dollar < 0 ? trimmed : trimmed.substring(0, dollar);
    }

    @Override
    public long getSamples() {
        return samples.get();
    }

    @Override
    public long getIntervalMs() {
        return intervalMs;
    }

    @Override
    public long getDistinctStacks() {
        return stacks.size();
    }

    @Override
    public long getWindowSeconds() {
        return windowMs / 1000;
    }

    @Override
    public long getDroppedStacks() {
        return dropped.get();
    }

    @Override
    public long getInstrumentedClasses() {
        return TraceTransformer.classes();
    }

    @Override
    public long getInstrumentedMethods() {
        return TraceTransformer.methods();
    }

    @Override
    public String[] getCollapsedStacks() {
        List<String> lines = new ArrayList<>(stacks.size());
        for (Map.Entry<String, LongAdder> entry : stacks.entrySet()) {
            lines.add(entry.getKey() + " " + entry.getValue().sum());
        }
        lines.sort((a, b) -> Long.compare(count(b), count(a)));
        return lines.toArray(new String[0]);
    }

    private static long count(String line) {
        int space = line.lastIndexOf(' ');
        try {
            return Long.parseLong(line.substring(space + 1));
        } catch (RuntimeException e) {
            return 0;
        }
    }
}
