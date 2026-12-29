package com.cjt.jvminsight.demo;

import com.cjt.jvminsight.trace.Trace;
import org.springframework.stereotype.Service;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * 二级校验：被 {@link WorkService#verify} 调用，所以它在调用树里是 {@code verify} 的子节点。
 *
 * <p>单独成一个 Bean 不是为好看——同类内部方法调用不经过 Spring 代理，埋点会静默失效。
 * 想拿到嵌套关系，就必须真的跨 Bean 调。
 */
@Service
public class ChecksumService {

    @Trace
    public int sum(byte[] payload, int rounds) {
        MessageDigest digest = newDigest();
        for (int i = 0; i < rounds; i++) {
            digest.update(payload);
        }
        return digest.digest()[0] & 0xFF;
    }

    private static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance("SHA-1");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
