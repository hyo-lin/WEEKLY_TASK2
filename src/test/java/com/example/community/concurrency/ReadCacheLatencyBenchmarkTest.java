package com.example.community.concurrency;

import com.example.community.post.service.PostService;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import javax.sql.DataSource;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 캐시 효과의 DB 지연·동시성 조건별 측정 (#53). 앱 ↔ MySQL 사이에만 Toxiproxy 를 끼워 지연을 넣고 Redis 는 직접 연결한다.
 * (운영: DB 는 별도 EC2, Redis 는 클러스터 안 — 을 흉내 내는 구성)
 * 캐시 on/off 는 APP_CACHE_ENABLED, 라벨은 BENCH_LABEL. 한 번 실행에 [지연 0/1/3ms] × [스레드 40/10] × 3회를 모두 돈다.
 * 지연은 MySQL → 앱 방향 응답에 latency toxic 을 넣어 쿼리 왕복(RTT)이 그만큼 늘어나게 한다. 실제로 늘어난 RTT 는 select 1 로 측정해 같이 기록한다.
 * 서비스 메서드 직접 호출(HTTP 제외), 상세 조회 Zipf(s=1.0) 편중.
 */
@Tag("benchmark")
@TestPropertySource(properties = "bench.toxiproxy=true")   // 프록시를 거치는 별도 Spring 컨텍스트로 분리
class ReadCacheLatencyBenchmarkTest extends ListReadSupport {

    static final int USERS = 300, POSTS = 3_000, HOT_COMMENTS = 50, POOL_MAX = 10;
    static final int[] DELAYS_MS = {0, 1, 3};
    static final int[] THREADS = {40, 10};
    static final int REPS = 3, LOAD_SECONDS = 8, COLD_ITER = 40, WARMUP = 50, ITER = 200, ROUNDS = 3;

    static final GenericContainer<?> TOXI = new GenericContainer<>("ghcr.io/shopify/toxiproxy:2.12.0")
            .withExposedPorts(8474, 8666)
            .waitingFor(Wait.forListeningPort());
    static final HttpClient HTTP = HttpClient.newHttpClient();
    static final String API;

    static {
        TOXI.start();
        API = "http://" + TOXI.getHost() + ":" + TOXI.getMappedPort(8474);
        // 컨테이너 안에서 호스트의 MySQL 매핑 포트로 연결한다 (Docker Desktop 의 host.docker.internal)
        send("POST", "/proxies", "{\"name\":\"mysql\",\"listen\":\"0.0.0.0:8666\",\"upstream\":\"host.docker.internal:"
                + MYSQL.getMappedPort(3306) + "\",\"enabled\":true}");
        mysqlEndpointOverride = TOXI.getHost() + ":" + TOXI.getMappedPort(8666);
    }

    static String send(String method, String path, String body) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(API + path)).header("Content-Type", "application/json");
            b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
            return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString()).body();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /** MySQL → 앱 방향 응답에 지연을 넣는다 (0 이면 toxic 제거). 이미 열린 연결에도 즉시 적용된다. */
    static void setLatency(int ms) {
        send("DELETE", "/proxies/mysql/toxics/lat", null);
        if (ms > 0) {
            send("POST", "/proxies/mysql/toxics", "{\"name\":\"lat\",\"type\":\"latency\",\"stream\":\"downstream\",\"toxicity\":1.0,"
                    + "\"attributes\":{\"latency\":" + ms + ",\"jitter\":0}}");
        }
    }

    @Autowired PostService postService;
    @Autowired EntityManagerFactory emf;
    @Autowired DataSource dataSource;
    @Autowired StringRedisTemplate redis;
    @Autowired MeterRegistry meters;

    private double pct(long[] sorted, double p) { return sorted[(int) Math.min(sorted.length - 1, Math.ceil(p * sorted.length) - 1)] / 1e6; }
    private double r2(double v) { return Math.round(v * 100) / 100.0; }
    private double r3(double v) { return Math.round(v * 1000) / 1000.0; }

    private void flushCache() {
        for (String pattern : List.of("post:*", "user:*")) {
            Set<String> keys = redis.keys(pattern);
            if (keys != null && !keys.isEmpty()) redis.delete(keys);
        }
    }

    private double counter(String result) {
        double sum = 0;
        for (Counter c : meters.find("app.cache.requests").tag("result", result).counters()) sum += c.count();
        return sum;
    }

    private long questions() {
        return Long.parseLong(String.valueOf(jdbc.queryForMap("SHOW GLOBAL STATUS LIKE 'Questions'").get("Value")));
    }

    private double dbRttMs() {
        for (int i = 0; i < 100; i++) jdbc.queryForObject("select 1", Integer.class);
        long[] t = new long[300];
        for (int i = 0; i < t.length; i++) { long s = System.nanoTime(); jdbc.queryForObject("select 1", Integer.class); t[i] = System.nanoTime() - s; }
        Arrays.sort(t);
        return pct(t, 0.5);
    }

    private double redisRttMs() {
        for (int i = 0; i < 100; i++) redis.execute((RedisCallback<String>) c -> c.ping());
        long[] t = new long[300];
        for (int i = 0; i < t.length; i++) { long s = System.nanoTime(); redis.execute((RedisCallback<String>) c -> c.ping()); t[i] = System.nanoTime() - s; }
        Arrays.sort(t);
        return pct(t, 0.5);
    }

    private static int zipf(double[] cdf, Random rnd) {
        int i = Arrays.binarySearch(cdf, rnd.nextDouble());
        return Math.min(cdf.length - 1, i >= 0 ? i : -i - 1);
    }

    /** toxic 설정값 → 실측 RTT 대응표. BENCH_CALIBRATE=1 로 실행하면 이것만 측정한다. */
    @Test
    void calibrate() {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getenv("BENCH_CALIBRATE") != null);
        for (int ms : new int[]{0, 1, 2, 3, 4, 5, 6}) {
            setLatency(ms);
            System.out.println("[CAL] configured=" + ms + "ms -> measured db rtt=" + r3(dbRttMs()) + "ms");
        }
        setLatency(0);
    }

    @Test
    void matrix() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getenv("BENCH_CALIBRATE") == null);
        seedListData(USERS, POSTS, HOT_COMMENTS);   // 지연 0 에서 시드
        String label = Optional.ofNullable(System.getenv("BENCH_LABEL")).orElse("run");
        Statistics stats = emf.unwrap(SessionFactory.class).getStatistics();
        stats.setStatisticsEnabled(true);
        HikariPoolMXBean pool = dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean();

        List<Long> ids = jdbc.queryForList("select post_id from post where post_id between ? and ? order by post_id", Long.class, firstPostId, lastPostId);
        Collections.shuffle(ids, new Random(11));
        double[] cdf = new double[ids.size()];
        double norm = 0;
        for (int i = 0; i < cdf.length; i++) norm += 1.0 / (i + 1);
        double acc = 0;
        for (int i = 0; i < cdf.length; i++) { acc += 1.0 / (i + 1) / norm; cdf[i] = acc; }
        Long detailId = lastPostId - 100;

        // JVM 워밍업 (결과는 버린다)
        setLatency(0);
        load(40, 4, ids, cdf, pool);

        for (int delay : DELAYS_MS) {
            setLatency(delay);
            double dbRtt = r3(dbRttMs()), redisRtt = r3(redisRttMs());
            Map<String, Object> rtt = new LinkedHashMap<>();
            rtt.put("label", label); rtt.put("kind", "rtt"); rtt.put("delay_ms", delay);
            rtt.put("db_rtt_ms", dbRtt); rtt.put("redis_rtt_ms", redisRtt);
            record("bench_matrix", rtt);

            // 단일 스레드 상세: cold (매번 캐시 비움) / warm
            Runnable op = () -> postService.getPost(viewer, detailId);
            long[] cold = new long[COLD_ITER];
            long coldQueries = 0, coldStmts = 0;
            for (int i = 0; i < COLD_ITER; i++) {
                flushCache();
                stats.clear();
                long q0 = questions();
                long s = System.nanoTime();
                op.run();
                cold[i] = System.nanoTime() - s;
                if (i == COLD_ITER - 1) { coldQueries = stats.getPrepareStatementCount(); coldStmts = questions() - q0 - 1; }
            }
            Arrays.sort(cold);
            single(label, delay, "cold", coldQueries, coldStmts, pct(cold, 0.5), pct(cold, 0.95));

            for (int i = 0; i < WARMUP; i++) op.run();
            stats.clear();
            long q0 = questions();
            op.run();
            long warmQueries = stats.getPrepareStatementCount(), warmStmts = questions() - q0 - 1;
            List<Double> p50s = new ArrayList<>(), p95s = new ArrayList<>();
            for (int round = 0; round < ROUNDS; round++) {
                long[] t = new long[ITER];
                for (int i = 0; i < ITER; i++) { long s = System.nanoTime(); op.run(); t[i] = System.nanoTime() - s; }
                Arrays.sort(t);
                p50s.add(pct(t, 0.5)); p95s.add(pct(t, 0.95));
            }
            Collections.sort(p50s); Collections.sort(p95s);
            single(label, delay, "warm", warmQueries, warmStmts, p50s.get(ROUNDS / 2), p95s.get(ROUNDS / 2));

            // 동시 부하: 스레드 수 × 3회
            for (int threads : THREADS) {
                for (int rep = 1; rep <= REPS; rep++) {
                    Map<String, Object> r = load(threads, LOAD_SECONDS, ids, cdf, pool);
                    r.put("label", label); r.put("kind", "load"); r.put("delay_ms", delay); r.put("threads", threads); r.put("rep", rep);
                    r.put("db_rtt_ms", dbRtt);
                    record("bench_matrix", r);
                }
            }
        }
        setLatency(0);
    }

    private void single(String label, int delay, String phase, long queries, long statements, double p50, double p95) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("label", label); m.put("kind", "single"); m.put("delay_ms", delay); m.put("phase", phase);
        m.put("queries", queries); m.put("db_statements", statements); m.put("p50_ms", r2(p50)); m.put("p95_ms", r2(p95));
        record("bench_matrix", m);
    }

    /** 캐시를 비운 뒤 seconds 초 동안 threads 개 스레드로 상세 조회(Zipf). */
    private Map<String, Object> load(int threads, int seconds, List<Long> ids, double[] cdf, HikariPoolMXBean pool) throws Exception {
        flushCache();
        double hit0 = counter("hit"), miss0 = counter("miss"), err0 = counter("error");
        ExecutorService ex = Executors.newFixedThreadPool(threads);
        AtomicBoolean stop = new AtomicBoolean();
        AtomicLong done = new AtomicLong(), errors = new AtomicLong();
        AtomicInteger maxActive = new AtomicInteger(), maxWaiting = new AtomicInteger();
        Thread sampler = new Thread(() -> {
            while (!stop.get()) {
                maxActive.accumulateAndGet(pool.getActiveConnections(), Math::max);
                maxWaiting.accumulateAndGet(pool.getThreadsAwaitingConnection(), Math::max);
                try { Thread.sleep(5); } catch (InterruptedException ignored) { return; }
            }
        });
        sampler.start();
        CountDownLatch go = new CountDownLatch(1);
        List<Future<long[]>> fs = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            Random rnd = new Random(1000 + t);
            fs.add(ex.submit(() -> {
                go.await();
                List<Long> mine = new ArrayList<>();
                while (!stop.get()) {
                    long s = System.nanoTime();
                    try { postService.getPost(viewer, ids.get(zipf(cdf, rnd))); done.incrementAndGet(); } catch (Throwable e) { errors.incrementAndGet(); }
                    mine.add(System.nanoTime() - s);
                }
                return mine.stream().mapToLong(Long::longValue).toArray();
            }));
        }
        long startNs = System.nanoTime();
        go.countDown();
        Thread.sleep(seconds * 1000L);
        stop.set(true);
        double secs = (System.nanoTime() - startNs) / 1e9;
        List<Long> all = new ArrayList<>();
        for (var f : fs) for (long v : f.get(120, TimeUnit.SECONDS)) all.add(v);
        sampler.join();
        ex.shutdown();
        long[] sorted = all.stream().mapToLong(Long::longValue).sorted().toArray();
        double hits = counter("hit") - hit0, misses = counter("miss") - miss0, errs = counter("error") - err0;
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("req_per_sec", r2(done.get() / secs)); r.put("errors", errors.get());
        r.put("p50_ms", r2(pct(sorted, 0.5))); r.put("p95_ms", r2(pct(sorted, 0.95)));
        r.put("max_active", maxActive.get()); r.put("max_waiting", maxWaiting.get());
        r.put("cache_errors", (long) errs);
        r.put("hit_rate", hits + misses == 0 ? -1 : r2(hits / (hits + misses)));
        return r;
    }
}
