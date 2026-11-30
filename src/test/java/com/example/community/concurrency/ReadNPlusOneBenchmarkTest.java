package com.example.community.concurrency;

import com.example.community.comment.service.CommentService;
import com.example.community.post.service.PostService;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import javax.sql.DataSource;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * 목록 N+1 Before/After 측정. 같은 시드·같은 조건으로 두 번(수정 전/후) 실행하고, 결과는 build/concurrency-results.jsonl 의 bench_read_n1 행으로 남는다.
 * 라벨은 환경변수 BENCH_LABEL (before / after).
 * 측정: 요청당 쿼리 수(Hibernate prepared statement 수), 단일 스레드 p50/p95, 동시 부하(스레드 40, 풀 기본 10)에서의 처리량과 Hikari active·대기 최댓값.
 * 서비스 메서드를 직접 호출하므로 HTTP·JSON 직렬화는 포함하지 않는다.
 */
@Tag("benchmark")
class ReadNPlusOneBenchmarkTest extends ListReadSupport {

    static final int USERS = 300, POSTS = 3_000, HOT_COMMENTS = 50, SIZE = 50;
    static final int WARMUP = 50, ITER = 300, ROUNDS = 3, LOAD_THREADS = 40, LOAD_SECONDS = 8;

    @Autowired PostService postService;
    @Autowired CommentService commentService;
    @Autowired EntityManagerFactory emf;
    @Autowired DataSource dataSource;

    private double pct(long[] sorted, double p) { return sorted[(int) Math.min(sorted.length - 1, Math.ceil(p * sorted.length) - 1)] / 1e6; }
    private double r2(double v) { return Math.round(v * 100) / 100.0; }

    private long queries(Runnable r, Statistics stats) {
        stats.clear();
        r.run();
        return stats.getPrepareStatementCount();
    }

    @Test
    void readNPlusOne() throws Exception {
        seedListData(USERS, POSTS, HOT_COMMENTS);
        String label = Optional.ofNullable(System.getenv("BENCH_LABEL")).orElse("run");
        Statistics stats = emf.unwrap(SessionFactory.class).getStatistics();
        stats.setStatisticsEnabled(true);
        HikariPoolMXBean pool = dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean();

        Map<String, Runnable> ops = new LinkedHashMap<>();
        ops.put("posts_list10", () -> postService.getPosts(viewer, topCursor(), 10));
        ops.put("posts_list10_deep", () -> postService.getPosts(viewer, lastPostId - POSTS / 2, 10));   // 중간 지점 cursor
        ops.put("posts_list50", () -> postService.getPosts(viewer, topCursor(), SIZE));
        ops.put("comments_list50", () -> commentService.getComments(hotPostId, null, SIZE));

        for (var e : ops.entrySet()) {
            for (int i = 0; i < WARMUP; i++) e.getValue().run();
            long q = queries(e.getValue(), stats);
            long[] best50 = null; double p50 = 0, p95 = 0;
            List<Double> p50s = new ArrayList<>(), p95s = new ArrayList<>();
            for (int round = 0; round < ROUNDS; round++) {
                long[] t = new long[ITER];
                for (int i = 0; i < ITER; i++) { long s = System.nanoTime(); e.getValue().run(); t[i] = System.nanoTime() - s; }
                Arrays.sort(t);
                p50s.add(pct(t, 0.50)); p95s.add(pct(t, 0.95));
            }
            Collections.sort(p50s); Collections.sort(p95s);
            p50 = p50s.get(ROUNDS / 2); p95 = p95s.get(ROUNDS / 2);   // 라운드 중앙값
            record("bench_read_n1", new LinkedHashMap<>(Map.of("label", label, "op", e.getKey(), "metric", "single",
                    "queries", q, "p50_ms", r2(p50), "p95_ms", r2(p95))));
        }

        // 동시 부하: 게시글 목록 50건 + 댓글 목록 50건을 번갈아 호출
        Supplier<Runnable> mix = () -> {
            AtomicInteger n = new AtomicInteger();
            return () -> { if (n.incrementAndGet() % 2 == 0) postService.getPosts(viewer, topCursor(), SIZE); else commentService.getComments(hotPostId, null, SIZE); };
        };
        for (int i = 0; i < 100; i++) mix.get().run();
        ExecutorService ex = Executors.newFixedThreadPool(LOAD_THREADS);
        AtomicBoolean stop = new AtomicBoolean();
        AtomicLong done = new AtomicLong(), errors = new AtomicLong();
        AtomicInteger maxActive = new AtomicInteger(), maxWaiting = new AtomicInteger();
        List<long[]> lat = Collections.synchronizedList(new ArrayList<>());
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
        long deadline;
        long startNs;
        for (int t = 0; t < LOAD_THREADS; t++) {
            Runnable r = mix.get();
            fs.add(ex.submit(() -> {
                go.await();
                List<Long> mine = new ArrayList<>();
                while (!stop.get()) {
                    long s = System.nanoTime();
                    try { r.run(); done.incrementAndGet(); } catch (Throwable e) { errors.incrementAndGet(); }
                    mine.add(System.nanoTime() - s);
                }
                return mine.stream().mapToLong(Long::longValue).toArray();
            }));
        }
        startNs = System.nanoTime();
        go.countDown();
        try { Thread.sleep(LOAD_SECONDS * 1000L); } catch (InterruptedException ignored) { }
        stop.set(true);
        double secs = (System.nanoTime() - startNs) / 1e9;
        List<Long> all = new ArrayList<>();
        try { for (var f : fs) for (long v : f.get(60, TimeUnit.SECONDS)) all.add(v); sampler.join(); } catch (Exception e) { throw new RuntimeException(e); }
        ex.shutdown();
        long[] sorted = all.stream().mapToLong(Long::longValue).sorted().toArray();
        Map<String, Object> load = new LinkedHashMap<>();
        load.put("label", label); load.put("op", "mix_load"); load.put("metric", "load");
        load.put("threads", LOAD_THREADS); load.put("pool_max", 10);
        load.put("req_per_sec", r2(done.get() / secs)); load.put("errors", errors.get());
        load.put("p50_ms", r2(pct(sorted, 0.50))); load.put("p95_ms", r2(pct(sorted, 0.95)));
        load.put("max_active", maxActive.get()); load.put("max_waiting", maxWaiting.get());
        record("bench_read_n1", load);
    }
}
