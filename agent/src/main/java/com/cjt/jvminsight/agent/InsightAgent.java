package com.cjt.jvminsight.agent;

import java.lang.instrument.Instrumentation;
import java.lang.management.ManagementFactory;
import javax.management.ObjectName;

/**
 * Agent 入口。两件事：把字节码埋点挂上去（{@link TraceTransformer}），把栈采样器跑起来
 * （{@link StackSampler}），采样结果按 MBean 暴露给应用侧读。
 *
 * <p>用法：{@code java -javaagent:jvm-insight-agent.jar[=interval=20] -jar app.jar}
 *
 * <p>为什么用 premain 而不是运行时 attach 自己：JDK 9 之后进程 attach 自己默认被禁止
 * （要开 {@code -Djdk.attach.allowAttachSelf=true} 才行），启动期挂上更省事，也让采样从
 * 第一个类加载就开始计时。
 */
public final class InsightAgent {

    public static final String VERSION = "0.1.0";
    private static final long DEFAULT_INTERVAL_MS = 20;
    /** 火焰图只展示最近 30 秒：翻旧账是另一个功能，别让启动期的一次性栈一直占着屏。 */
    private static final long WINDOW_SECONDS = 30;

    private InsightAgent() {
    }

    public static void premain(String args, Instrumentation instrumentation) {
        long interval = parseInterval(args);

        // 属性值必须是 "true" 这个字面量：应用侧用 Boolean.getBoolean 读，它只认 "true"
        // （第一版把版本号写进去了，于是"Agent 在场"判成 false，AOP 与字节码双双埋点，节点整整多一倍）
        System.setProperty("jvminsight.agent", "true");
        System.setProperty("jvminsight.agent.version", VERSION);
        System.setProperty("jvminsight.agent.interval", String.valueOf(interval));

        instrumentation.addTransformer(new TraceTransformer(), false);

        StackSampler sampler = new StackSampler(interval, WINDOW_SECONDS);
        try {
            ManagementFactory.getPlatformMBeanServer()
                    .registerMBean(sampler, new ObjectName("com.cjt.jvminsight.agent:type=Sampler"));
        } catch (Exception error) {
            System.err.println("[jvm-insight-agent] register MBean failed: " + error);
        }
        sampler.start();

        System.err.println("[jvm-insight-agent] v" + VERSION + " premain: stack sampling every " + interval
                + "ms, instrumenting com.cjt.jvminsight.demo.* @Trace methods");
    }

    private static long parseInterval(String args) {
        if (args == null || args.isBlank()) {
            return DEFAULT_INTERVAL_MS;
        }
        for (String part : args.split(",")) {
            String trimmed = part.trim();
            if (trimmed.startsWith("interval=")) {
                try {
                    long value = Long.parseLong(trimmed.substring("interval=".length()));
                    return Math.max(5, value);
                } catch (NumberFormatException ignored) {
                    return DEFAULT_INTERVAL_MS;
                }
            }
        }
        return DEFAULT_INTERVAL_MS;
    }
}
