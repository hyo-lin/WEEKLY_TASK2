package com.example.community.concurrency;

import com.example.community.comment.service.CommentService;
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
import org.springframework.data.redis.core.StringRedisTemplate;

import javax.sql.DataSource;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 캐시 Before/After 측정 (#53). 시드는 #51 측정과 같다(사용자 300, 게시글 3,000, 인기 글 댓글 50).
 * 라벨은 BENCH_LABEL, 캐시 on/off 는 환경변수 APP_CACHE_ENABLED (코드에 캐시가 없던 Before 는 그냥 실행).
 * - 단일 스레드: 상세 / 목록 10건 / 댓글 50건 — cold(캐시 비운 뒤 첫 요청) 와 warm 을 구분해 쿼리 수, p50, p95
 * - 동시 부하: 40 스레드, 풀 10, 8초, 상세 조회만 Zipf(s=1.0) 편중 분포. 처리량, p50, p95, Hikari active/대기, 캐시 적중률
 * 서비스 메서드를 직접 호출한다(HTTP·직렬화 제외). 로컬 Docker 라 네트워크 지연이 거의 0 이다.
 */
@Tag("benchmark")
class ReadCacheBenchmarkTest extends ListReadSupport {

    static final int USERS = 300, POSTS = 3_000, HOT_COMMENTS = 50;
    static final int COLD_ITER = 40, WARMUP = 50, ITER = 300, ROUNDS = 3, THREADS = 40, LOAD_SECONDS = 8;

    @Autowired PostService postService;
    @Autowired CommentService commentService;
    @Autowired EntityManagerFactory emf;
    @Autowired DataSource dataSource;
    @Autowired StringRedisTemplate redis;
    @Autowired MeterRegistry meters;

    private double pct(long[] sorted, double p) { return sorted[(int) Math.min(sorted.length - 1, Math.ceil(p * sorted.length) - 1)] / 1e6; }
    private double r2(double v) { return Math.round(v * 100) / 100.0; }

    /** 캐시 키(post:*, user:*)만 지운다. 조회수 버퍼(view:buffer)는 건드리지 않는다. */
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

    @Test
    void readCache() throws Exception {
        seedListData(USERS, POSTS, HOT_COMMENTS);
        String label = Optional.ofNullable(System.getenv("BENCH_LABEL")).orElse("run");
        Statistics stats = emf.unwrap(SessionFactory.class).getStatistics();
        stats.setStatisticsEnabled(true);
        HikariPoolMXBean pool = dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean();
        Long detailId = lastPostId - 100;

        Map<String, Runnable> ops = new LinkedHashMap<>();
        ops.put("detail", () -> postService.getPost(viewer, detailId));
        ops.put("list10", () -> postService.getPosts(viewer, topCursor(), 10));
        ops.put("comments50", () -> commentService.getComments(hotPostId, null, 50));

        for (var e : ops.entrySet()) {
            Runnable op = e.getValue();
            // cold: 매 반복 전에 캐시를 비운다
            long coldQueries = 0;
            long[] cold = new long[COLD_ITER];
            for (int i = 0; i < COLD_ITER; i++) {
                flushCache();
                stats.clear();
                long s = System.nanoTime();
                op.run();
                cold[i] = System.nanoTime() - s;
                if (i == COLD_ITER - 1) coldQueries = stats.getPrepareStatementCount();
            }
            Arrays.sort(cold);
            record("bench_cache", new LinkedHashMap<>(Map.of("label", label, "op", e.getKey(), "phase", "cold",
                    "queries", coldQueries, "p50_ms", r2(pct(cold, 0.50)), "p95_ms", r2(pct(cold, 0.95)))));

            // warm: 캐시가 채워진 뒤
            for (int i = 0; i < WARMUP; i++) op.run();
            stats.clear();
            op.run();
            long warmQueries = stats.getPrepareStatementCount();
            List<Double> p50s = new ArrayList<>(), p95s = new ArrayList<>();
            for (int round = 0; round < ROUNDS; round++) {
                long[] t = new long[ITER];
                for (int i = 0; i < ITER; i++) { long s = System.nanoTime(); op.run(); t[i] = System.nanoTime() - s; }
                Arrays.sort(t);
                p50s.add(pct(t, 0.50)); p95s.add(pct(t, 0.95));
            }
            Collections.sort(p50s); Collections.sort(p95s);
            record("bench_cache", new LinkedHashMap<>(Map.of("label", label, "op", e.getKey(), "phase", "warm",
                    "queries", warmQueries, "p50_ms", r2(p50s.get(ROUNDS / 2)), "p95_ms", r2(p95s.get(ROUNDS / 2)))));
        }

        // 동시 부하: 상세 조회, Zipf(s=1.0) — 순위 1 의 글이 가장 많이 조회된다
        List<Long> ids = jdbc.queryForList("select post_id from post where post_id between ? and ? order by post_id", Long.class, firstPostId, lastPostId);
        Collections.shuffle(ids, new Random(11));   // 어떤 글이 인기 글인지는 id 순서와 무관하게
        double[] cdf = new double[ids.size()];
        double norm = 0;
        for (int i = 0; i < cdf.length; i++) norm += 1.0 / (i + 1);
        double acc = 0;
        for (int i = 0; i < cdf.length; i++) { acc += 1.0 / (i + 1) / norm; cdf[i] = acc; }

        flushCache();
        for (int i = 0; i < 100; i++) postService.getPost(viewer, ids.get(zipf(cdf, new Random(i))));   // JIT 워밍업만. 캐시는 아래에서 다시 비움
        flushCache();
        double hit0 = counter("hit"), miss0 = counter("miss"), err0 = counter("error");

        ExecutorService ex = Executors.newFixedThreadPool(THREADS);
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
        for (int t = 0; t < THREADS; t++) {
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
        Thread.sleep(LOAD_SECONDS * 1000L);
        stop.set(true);
        double secs = (System.nanoTime() - startNs) / 1e9;
        List<Long> all = new ArrayList<>();
        for (var f : fs) for (long v : f.get(60, TimeUnit.SECONDS)) all.add(v);
        sampler.join();
        ex.shutdown();
        long[] sorted = all.stream().mapToLong(Long::longValue).sorted().toArray();
        double hits = counter("hit") - hit0, misses = counter("miss") - miss0, errs = counter("error") - err0;

        Map<String, Object> load = new LinkedHashMap<>();
        load.put("label", label); load.put("op", "detail_zipf_load"); load.put("phase", "load");
        load.put("threads", THREADS); load.put("pool_max", 10);
        load.put("req_per_sec", r2(done.get() / secs)); load.put("errors", errors.get());
        load.put("p50_ms", r2(pct(sorted, 0.50))); load.put("p95_ms", r2(pct(sorted, 0.95)));
        load.put("max_active", maxActive.get()); load.put("max_waiting", maxWaiting.get());
        load.put("cache_hits", (long) hits); load.put("cache_misses", (long) misses); load.put("cache_errors", (long) errs);
        load.put("hit_rate", hits + misses == 0 ? -1 : r2(hits / (hits + misses)));
        record("bench_cache", load);
    }

    private static int zipf(double[] cdf, Random rnd) {
        int i = Arrays.binarySearch(cdf, rnd.nextDouble());
        return Math.min(cdf.length - 1, i >= 0 ? i : -i - 1);
    }
}
