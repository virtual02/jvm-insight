package com.cjt.jvminsight.agent;

/**
 * Agent 与应用之间唯一的通道。
 *
 * <p>为什么用 MBean 而不是共享一个类：Agent 的类由系统类加载器加载，应用在 Spring Boot 自己的
 * 类加载器里，两边看不见对方的类（fat jar 里业务类甚至不在系统类路径上）。平台 MBeanServer
 * 是两者都能拿到的东西，属性按名字读，谁也不用依赖谁的具体类型。
 */
public interface StackSamplerMBean {

    /** 累计采到"含我方帧"的栈次数。 */
    long getSamples();

    /** 采样间隔（毫秒）。 */
    long getIntervalMs();

    /** 被改写的类数量。 */
    long getInstrumentedClasses();

    /** 被插入埋点的方法数量。 */
    long getInstrumentedMethods();

    /** 当前内存里不同栈的条数。 */
    long getDistinctStacks();

    /** 因超过上限被丢弃的栈次数。 */
    long getDroppedStacks();

    /** 聚合窗口长度（秒）：折叠栈只反映最近这么久的采样。 */
    long getWindowSeconds();

    /** 折叠栈，格式 {@code a;b;c 次数}，可直接喂火焰图。 */
    String[] getCollapsedStacks();
}
