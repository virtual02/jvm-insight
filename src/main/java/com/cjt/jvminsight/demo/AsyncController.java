package com.cjt.jvminsight.demo;

import com.cjt.jvminsight.concurrency.AsyncWorkService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;

/**
 * 异步执行面：一次请求向有界线程池投 {@code tasks} 个任务，每个干 {@code ms} 毫秒。
 *
 * <p>队列满时线程池会拒绝，这里翻译成 <b>429 + Retry-After</b>——不是 500。
 * 拒绝是背压信号（"慢点"），不是服务端故障，混成 5xx 会让错误率失去诊断价值。
 */
@RestController
@RequestMapping("/api")
public class AsyncController {

    private final AsyncWorkService async;

    public AsyncController(AsyncWorkService async) {
        this.async = async;
    }

    @GetMapping("/async")
    public ResponseEntity<Map<String, Object>> async(
            @RequestParam(name = "tasks", defaultValue = "3") int tasks,
            @RequestParam(name = "ms", defaultValue = "45") int ms) {

        int count = Math.max(1, Math.min(64, tasks));
        int workMs = Math.max(0, Math.min(3000, ms));
        int accepted = 0;
        int rejected = 0;
        for (int i = 0; i < count; i++) {
            try {
                async.submit(workMs);
                accepted++;
            } catch (RejectedExecutionException e) {
                rejected++;
            }
        }

        AsyncWorkService.PoolSnapshot pool = async.snapshot();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("accepted", accepted);
        body.put("rejected", rejected);
        body.put("workMs", workMs);
        body.put("active", pool.active());
        body.put("queue", pool.queue());
        body.put("queueCapacity", pool.queueCapacity());
        body.put("epochMs", System.currentTimeMillis());

        if (rejected == 0) {
            return ResponseEntity.ok(body);
        }
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header("Retry-After", "1")
                .body(body);
    }
}
