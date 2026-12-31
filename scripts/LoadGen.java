import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 造真实流量：固定线程池持续打被测接口，四条路径按权重混合。
 *
 * <p>JDK 21 单文件源码直接运行，不需要额外依赖：
 * {@code java scripts/LoadGen.java http://127.0.0.1:9600 12 60}
 */
public class LoadGen {

    public static void main(String[] args) throws Exception {
        String base = args.length > 0 ? args[0] : "http://127.0.0.1:9600";
        int threads = args.length > 1 ? Integer.parseInt(args[1]) : 12;
        int seconds = args.length > 2 ? Integer.parseInt(args[2]) : 60;

        String[] paths = {"/api/fast", "/api/normal", "/api/slow", "/api/flaky", "/api/async"};
        int[] weights = {37, 30, 15, 10, 8};

        HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3))
                .build();

        AtomicLong ok = new AtomicLong();
        AtomicLong failed = new AtomicLong();
        long deadline = System.currentTimeMillis() + seconds * 1000L;

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        for (int i = 0; i < threads; i++) {
            pool.submit(() -> {
                while (System.currentTimeMillis() < deadline) {
                    String path = pick(paths, weights);
                    try {
                        HttpResponse<Void> response = client.send(
                                HttpRequest.newBuilder(URI.create(base + path))
                                        .timeout(Duration.ofSeconds(10))
                                        .GET().build(),
                                HttpResponse.BodyHandlers.discarding());
                        if (response.statusCode() >= 500) {
                            failed.incrementAndGet();
                        } else {
                            ok.incrementAndGet();
                        }
                    } catch (Exception e) {
                        failed.incrementAndGet();
                    }
                }
                return null;
            });
        }
        pool.shutdown();
        pool.awaitTermination(seconds + 30L, TimeUnit.SECONDS);

        long total = ok.get() + failed.get();
        System.out.printf("done: ok=%d failed=%d total=%d throughput=%.1f req/s%n",
                ok.get(), failed.get(), total, total / (double) seconds);
    }

    private static String pick(String[] paths, int[] weights) {
        int roll = ThreadLocalRandom.current().nextInt(100);
        int acc = 0;
        for (int i = 0; i < paths.length; i++) {
            acc += weights[i];
            if (roll < acc) {
                return paths[i];
            }
        }
        return paths[0];
    }
}
