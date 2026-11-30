package com.example.community.concurrency;

import com.example.community.global.cache.RedisCache;
import com.example.community.post.cache.PostBody;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/**
 * 채움 경쟁 대응 방식 비교(#53)의 Lua CAS 쪽 측정. 대응 없음·지연 이중 삭제와 "같은 시나리오"를 같은 위치에서 멈춰 실행한다.
 *  1) 글 생성·캐시 비움 → 2) 독자가 miss 로 DB 에서 본문을 읽은 뒤 캐시 저장 직전에서 D초 멈춤 → 3) 그 사이 작성자 수정 커밋
 *  → 4) 독자 해제(저장 시도) → 5) 지연 이중 삭제의 2차 삭제까지 끝날 시간(1.5초)을 기다린 뒤 Redis 본문 키와 다음 상세 조회를 기록.
 * 멈추는 위치는 이전 시점의 CacheFillHook(저장 직전)과 같고, 여기서는 RedisCache spy 의 putIfVersion(CAS 저장) 호출을 멈춘다.
 * 이전 두 방식은 해당 시점 커밋을 git worktree 로 띄워 같은 시나리오를 돌렸다 (측정 코드는 커밋하지 않음). docs/portfolio/07 9절 참고.
 * 인위적으로 멈춤을 주입한 재현이므로 실제 발생 확률이 아니라 "발생했을 때 막는가"를 본다.
 */
@Tag("benchmark")
class CacheFillRaceComparisonTest extends CachePostFixture {

    @MockitoSpyBean(name = "postBodyCache") RedisCache<PostBody> postBodyCache;

    static final double[] PAUSES = {0.5, 1.5, 3.0};
    static final int RUNS = 5;
    static final long SETTLE_MS = 1500;

    @Test
    void luaCasRejectsStaleFillForEveryPause() throws Exception {
        String label = Optional.ofNullable(System.getenv("BENCH_LABEL")).orElse("C");
        ExecutorService reader = Executors.newSingleThreadExecutor();
        int seq = 0;
        for (double d : PAUSES) {
            for (int run = 1; run <= RUNS; run++) {
                seq++;
                List<Long> users = createUsers(2);
                author = users.get(0);
                viewer = users.get(1);
                String oldTitle = "OLD-" + label + seq, newTitle = "NEW-" + label + seq;
                postId = createPostAs(author, oldTitle, null);
                redis.delete(List.of(bodyKey(postId), verKey(postId)));   // 캐시를 비운다

                CountDownLatch reached = new CountDownLatch(1);
                AtomicBoolean first = new AtomicBoolean(true);
                long pauseMillis = (long) (d * 1000);
                doAnswer(inv -> {
                    if (first.compareAndSet(true, false)) {            // 독자의 첫 저장 시도(DB 읽기 후, 저장 전)에서만 멈춘다
                        reached.countDown();
                        Thread.sleep(pauseMillis);
                    }
                    return inv.callRealMethod();
                }).when(postBodyCache).putIfVersion(any(), any(), any(), any());

                Long id = postId;
                Future<?> fill = reader.submit(() -> postService.getPost(viewer, id));
                assertThat(reached.await(10, TimeUnit.SECONDS)).isTrue();

                update(newTitle, "수정 본문", null);                    // 멈춘 사이 수정 커밋(+무효화)
                fill.get(30, TimeUnit.SECONDS);                          // 독자 해제 → 저장 시도
                Thread.sleep(SETTLE_MS);

                String cached = redis.opsForValue().get(bodyKey(postId));
                String cache = cached == null ? "absent" : cached.contains(newTitle) ? "new" : cached.contains(oldTitle) ? "OLD" : "?";
                String nextTitle = postService.getPost(viewer, postId).getTitle();
                String next = nextTitle.equals(newTitle) ? "new" : nextTitle.equals(oldTitle) ? "OLD" : "?";
                System.out.println("[FILL] variant=" + label + " pause=" + d + " run=" + run + " cache=" + cache + " next=" + next);

                assertThat(cache).as("pause=%s run=%d: 옛 본문이 캐시에 남음", d, run).isNotEqualTo("OLD");
                assertThat(next).as("pause=%s run=%d: 다음 조회가 옛 본문", d, run).isEqualTo("new");
            }
        }
        reader.shutdown();
    }
}
