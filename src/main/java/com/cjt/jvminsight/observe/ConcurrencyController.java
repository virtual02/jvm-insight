package com.cjt.jvminsight.observe;

import com.cjt.jvminsight.concurrency.ConcurrencyStore;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 并发面的观测接口。放在 {@code observe} 包下，因此不会被 {@link ApiTimingAspect} 统计，
 * 也不会污染既有的窗口计数。
 */
@RestController
public class ConcurrencyController {

    private final ConcurrencyStore store;

    public ConcurrencyController(ConcurrencyStore store) {
        this.store = store;
    }

    /** 池指标 + 秒级时间轴 + 线程状态分布 + 栈顶停留 Top。 */
    @GetMapping("/observe/concurrency")
    public Map<String, Object> concurrency() {
        return store.view();
    }
}
