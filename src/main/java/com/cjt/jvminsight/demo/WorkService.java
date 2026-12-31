package com.cjt.jvminsight.demo;

import com.cjt.jvminsight.trace.Trace;
import org.springframework.stereotype.Service;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 业务负载：真正跑一遍哈希计算，再等一段"外部依赖"的延迟。
 *
 * <p>故意不写成单纯 sleep——纯 sleep 的耗时曲线是假的，压不出 CPU 与内存的真实抖动，
 * 后面的线程 / JVM 层也就没有可观测的东西。
 *
 * <p>L2 起每个方法都带 {@link Trace}：请求进来后这些调用构成一棵真实的调用树，
 * 取载荷（内存）、主计算（CPU）、校验（CPU）、等待（IO）在树上各自占一块。
 */
@Service
public class WorkService {

    private static final Map<Integer, byte[]> PAYLOADS = new ConcurrentHashMap<>();

    private final ChecksumService checksum;

    public WorkService(ChecksumService checksum) {
        this.checksum = checksum;
    }

    @Trace
    public byte[] payload(int kb) {
        return PAYLOADS.computeIfAbsent(Math.max(1, kb), WorkService::buildPayload);
    }

    @Trace
    public int digest(byte[] payload, int rounds) {
        return hash(payload, rounds);
    }

    /**
     * 同类内部调用，故意提成独立方法：Spring AOP 的代理拦不住 {@code this.hash(...)}，
     * 所以只挂 AOP 时树上没有这一层；挂上 Agent 后字节码埋点能把它记出来。
     * 这是"同一份请求、节点数从 6 变 7"的现场。
     */
    @Trace
    int hash(byte[] payload, int rounds) {
        MessageDigest digest = newDigest("SHA-256");
        for (int i = 0; i < rounds; i++) {
            digest.update(payload);
        }
        return digest.digest()[0] & 0xFF;
    }

    /** 校验里再走一层校验服务，制造真实的嵌套深度（而不是把树画成一排兄弟）。 */
    @Trace
    public boolean verify(byte[] payload, int rounds) {
        return checksum.sum(payload, Math.max(1, rounds / 4)) >= 0;
    }

    @Trace
    public void settle(int sleepMs) {
        if (sleepMs <= 0) {
            return;
        }
        try {
            Thread.sleep(sleepMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static byte[] buildPayload(int kb) {
        byte[] payload = new byte[Math.max(1, kb) * 1024];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i * 31 + 7);
        }
        return payload;
    }

    private static MessageDigest newDigest(String algorithm) {
        try {
            return MessageDigest.getInstance(algorithm);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
