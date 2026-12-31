package com.cjt.jvminsight.agent;

import com.cjt.jvminsight.trace.TraceContext;
import com.cjt.jvminsight.trace.TraceScope;

import java.util.ArrayDeque;
import java.util.Iterator;

/**
 * Agent 注入的字节码落地到这里。
 *
 * <p>L2 的埋点靠 Spring AOP，代理只能拦住"从外面调进来"的那一层——同一个类里 {@code this.other()}
 * 不经过代理，节点直接缺失。Agent 改的是类文件本身：方法入口插 {@code enter}，每个出口
 * （含 ATHROW）插 {@code exit}，所以同类内部调用同样会成节点。这是 L4 存在的第一个理由。
 *
 * <p>配对不靠"进来一个出去一个"的假设。异常可能让内层的 exit 根本不执行（异常直接从方法里抛穿，
 * 没有对应的 ATHROW 指令被我们挂到），所以退出时按**方法名**从栈顶往下找同名的帧，
 * 中途跳过的帧按"异常中断"关闭并标失败。
 *
 * <p>还有一条：帧里存了它所属的 {@link TraceContext}。线程被容器复用时，上一个请求残留的帧
 * 不会去关下一个请求的节点——上下文对不上就直接丢掉。
 */
public final class AgentHooks {

    /** Agent 是否在场：由 premain 写系统属性，属性是 JVM 全局的，不受 Spring Boot 自己的类加载器影响。 */
    public static final boolean INSTRUMENTED = Boolean.getBoolean("jvminsight.agent");

    private static final ThreadLocal<ArrayDeque<Frame>> FRAMES = ThreadLocal.withInitial(ArrayDeque::new);

    private AgentHooks() {
    }

    /** 代理模式下 AOP 让位给字节码，避免同一方法被记两遍。 */
    public static boolean instrumented() {
        return INSTRUMENTED;
    }

    public static void enter(String name) {
        TraceContext context = TraceContext.current();
        TraceScope scope = context == null ? null : context.enter(name);
        FRAMES.get().push(new Frame(context, name, scope));
    }

    public static void exit(String name) {
        ArrayDeque<Frame> frames = FRAMES.get();
        if (frames.isEmpty()) {
            return;
        }
        TraceContext current = TraceContext.current();
        Frame matched = null;
        Iterator<Frame> it = frames.iterator();
        int skipped = 0;
        while (it.hasNext()) {
            Frame frame = it.next();
            if (frame.name.equals(name)) {
                matched = frame;
                break;
            }
            skipped++;
        }
        if (matched == null) {
            // 没找到同名帧：说明这个 enter 压根没被执行（比如被内联/裁剪），什么都不做比乱弹栈安全
            return;
        }
        for (int i = 0; i < skipped; i++) {
            Frame aborted = frames.pop();
            if (aborted.context == current && aborted.scope != null) {
                aborted.scope.failed();
                aborted.scope.close();
            }
        }
        frames.pop();
        if (matched.context == current && matched.scope != null) {
            matched.scope.close();
        }
        if (frames.isEmpty()) {
            // 请求线程会被容器复用，ThreadLocal 不清就是泄漏
            FRAMES.remove();
        }
    }

    private record Frame(TraceContext context, String name, TraceScope scope) {
    }
}
