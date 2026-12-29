package com.cjt.jvminsight.demo;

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
 */
@Service
public class WorkService {

    private static final Map<Integer, byte[]> PAYLOADS = new ConcurrentHashMap<>();

    public record Result(int kb, int rounds, int sleepMs, int checksum) {
    }

    public Result burn(int kb, int rounds, int sleepMs) {
        byte[] payload = PAYLOADS.computeIfAbsent(kb, WorkService::buildPayload);
        MessageDigest digest = newDigest();
        for (int i = 0; i < rounds; i++) {
            digest.update(payload);
        }
        int checksum = digest.digest()[0] & 0xFF;
        if (sleepMs > 0) {
            try {
                Thread.sleep(sleepMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        return new Result(kb, rounds, sleepMs, checksum);
    }

    private static byte[] buildPayload(int kb) {
        byte[] payload = new byte[Math.max(1, kb) * 1024];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i * 31 + 7);
        }
        return payload;
    }

    private static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
