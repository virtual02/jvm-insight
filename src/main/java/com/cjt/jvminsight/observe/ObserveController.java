package com.cjt.jvminsight.observe;

import com.cjt.jvminsight.trace.TraceStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.servlet.view.RedirectView;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 观测面：快照查询、SSE 实时推送、看板页面入口。
 *
 * <p>推送的是整帧快照而不是增量补丁——上一版网关看板踩过"首帧字段齐全、后续帧缺字段"
 * 的坑，整帧重发让前端永远只处理一种形状，代价是每帧多几百字节。
 */
@Controller
public class ObserveController {

    private final MetricsStore store;
    private final TraceStore traces;
    private final ObjectMapper mapper;
    private final long pushIntervalMs;
    private final ScheduledExecutorService pusher = Executors.newScheduledThreadPool(2, runnable -> {
        Thread thread = new Thread(runnable, "sse-pusher");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicInteger connections = new AtomicInteger();

    public ObserveController(MetricsStore store, TraceStore traces, ObjectMapper mapper,
                             @Value("${jvminsight.push-interval-ms:1000}") long pushIntervalMs) {
        this.store = store;
        this.traces = traces;
        this.mapper = mapper;
        this.pushIntervalMs = Math.max(200, pushIntervalMs);
    }

    @GetMapping({"/", "/dashboard", "/observe", "/observe/"})
    public RedirectView dashboard() {
        return new RedirectView("/dashboard.html");
    }

    @GetMapping("/observe/series")
    @ResponseBody
    public MetricsStore.Snapshot series() {
        return store.snapshot();
    }

    @GetMapping("/observe/status")
    @ResponseBody
    public Map<String, Object> status() {
        MetricsStore.Snapshot snapshot = store.snapshot();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("uptimeMs", snapshot.uptimeMs());
        body.put("windowSeconds", snapshot.windowSeconds());
        body.put("sampleLimit", snapshot.sampleLimit());
        body.put("p95Exact", snapshot.p95Exact());
        body.put("routes", snapshot.routeCount());
        body.put("sseConnections", connections.get());
        body.put("pushIntervalMs", pushIntervalMs);
        body.put("javaVersion", System.getProperty("java.version"));
        body.put("traceEnabled", traces.enabled());
        body.put("traceKeep", traces.keep());
        body.put("traceStored", traces.size());
        return body;
    }

    /** 最近几次请求的调用树摘要（不含节点，避免列表一下就拉走几十 KB）。 */
    @GetMapping("/observe/traces")
    @ResponseBody
    public Map<String, Object> traces(@RequestParam(name = "limit", defaultValue = "10") int limit) {
        List<TraceStore.LiteTrace> recent = traces.recent(limit);
        List<Map<String, Object>> items = new ArrayList<>(recent.size());
        for (TraceStore.LiteTrace trace : recent) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("traceId", trace.traceId());
            item.put("route", trace.route());
            item.put("startTs", trace.startTs());
            item.put("totalMs", trace.totalMs());
            item.put("failed", trace.failed());
            item.put("truncated", trace.truncated());
            item.put("spanCount", trace.spanCount());
            items.add(item);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("enabled", traces.enabled());
        body.put("keep", traces.keep());
        body.put("stored", traces.size());
        body.put("items", items);
        return body;
    }

    /** 单条调用树全文：节点是扁平的（带 depth），折叠栈是给火焰图用的同一套结构。 */
    @GetMapping("/observe/traces/{traceId}")
    public ResponseEntity<TraceStore.LiteTrace> trace(@PathVariable String traceId) {
        TraceStore.LiteTrace trace = traces.find(traceId);
        return trace == null ? ResponseEntity.notFound().build() : ResponseEntity.ok(trace);
    }

    @GetMapping(value = "/observe/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream() {
        SseEmitter emitter = new SseEmitter(0L);
        connections.incrementAndGet();
        AtomicBoolean closed = new AtomicBoolean(false);

        ScheduledFuture<?> task = pusher.scheduleAtFixedRate(() -> {
            if (closed.get()) {
                return;
            }
            try {
                emitter.send(SseEmitter.event()
                        .data(mapper.writeValueAsString(store.snapshot()), MediaType.APPLICATION_JSON));
            } catch (Exception e) {
                closed.set(true);
            }
        }, 0L, pushIntervalMs, TimeUnit.MILLISECONDS);

        Runnable cleanup = () -> {
            if (closed.compareAndSet(false, true)) {
                task.cancel(false);
                connections.decrementAndGet();
            }
        };
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(e -> cleanup.run());
        return emitter;
    }
}
