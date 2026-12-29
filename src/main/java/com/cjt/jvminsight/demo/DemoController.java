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
 * <p>{@code /api/flaky} 按 30% 概率抛出异常，用来验证"失败请求仍然进入统计且状态码不被观测层改写"。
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
        return body("/api/fast", work.burn(4, 1, 1));
    }

    @GetMapping("/normal")
    public Map<String, Object> normal() {
        return body("/api/normal", work.burn(64, 8, 20));
    }

    @GetMapping("/slow")
    public Map<String, Object> slow() {
        return body("/api/slow", work.burn(256, 32, 120));
    }

    @GetMapping("/flaky")
    public ResponseEntity<Map<String, Object>> flaky() {
        WorkService.Result result = work.burn(64, 6, 15);
        if (ThreadLocalRandom.current().nextInt(100) < 30) {
            Map<String, Object> failed = new LinkedHashMap<>();
            failed.put("route", "/api/flaky");
            failed.put("error", "upstream rejected");
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(failed);
        }
        return ResponseEntity.ok(body("/api/flaky", result));
    }

    @GetMapping("/work")
    public Map<String, Object> work(@RequestParam(name = "ms", defaultValue = "50") int ms) {
        int clamped = Math.max(0, Math.min(2000, ms));
        return body("/api/work", work.burn(8, Math.max(1, clamped / 2), clamped));
    }

    private Map<String, Object> body(String route, WorkService.Result result) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("route", route);
        body.put("kb", result.kb());
        body.put("rounds", result.rounds());
        body.put("sleepMs", result.sleepMs());
        body.put("checksum", result.checksum());
        body.put("epochMs", System.currentTimeMillis());
        return body;
    }
}
