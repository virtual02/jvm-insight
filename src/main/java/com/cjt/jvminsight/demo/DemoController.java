package com.cjt.jvminsight.demo;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 被观测的业务接口。四条固定路径对应四种典型耗时形态，另加一个可指定耗时的入口。
 *
 * <p>{@code /api/flaky} 按 30% 概率返回 503，用来验证"失败请求仍然进入统计且状态码不被观测层改写"。
 *
 * <p>L2 起这里只做编排：取载荷 → 主计算 → 校验 → 等外部依赖。层次放在这一层，
 * 服务之间的调用才会被调用树分别记成节点。
 */
@RestController
@RequestMapping("/api")
public class DemoController {

    private final WorkService work;

    public DemoController(WorkService work) {
        this.work = work;
    }

    @GetMapping("/fast")
    public Map<String, Object> fast() {
        return run("/api/fast", 4, 1, 1);
    }

    @GetMapping("/normal")
    public Map<String, Object> normal() {
        return run("/api/normal", 64, 8, 20);
    }

    @GetMapping("/slow")
    public Map<String, Object> slow() {
        return run("/api/slow", 256, 32, 120);
    }

    @GetMapping("/flaky")
    public ResponseEntity<Map<String, Object>> flaky() {
        Map<String, Object> ok = run("/api/flaky", 64, 6, 15);
        if (ThreadLocalRandom.current().nextInt(100) < 30) {
            Map<String, Object> failed = new LinkedHashMap<>();
            failed.put("route", "/api/flaky");
            failed.put("error", "upstream rejected");
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(failed);
        }
        return ResponseEntity.ok(ok);
    }

    @GetMapping("/work")
    public Map<String, Object> work(@RequestParam(name = "ms", defaultValue = "50") int ms) {
        int clamped = Math.max(0, Math.min(2000, ms));
        return run("/api/work", 8, Math.max(1, clamped / 2), clamped);
    }

    private Map<String, Object> run(String route, int kb, int rounds, int sleepMs) {
        byte[] payload = work.payload(kb);
        int checksum = work.digest(payload, rounds);
        boolean verified = work.verify(payload, rounds);
        work.settle(sleepMs);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("route", route);
        body.put("kb", kb);
        body.put("rounds", rounds);
        body.put("sleepMs", sleepMs);
        body.put("checksum", checksum);
        body.put("verified", verified);
        body.put("epochMs", System.currentTimeMillis());
        return body;
    }
}
