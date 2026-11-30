package com.example.community.concurrency;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 수정 1건 + 상세 조회 다수가 동시에 실행돼도 최종 캐시 값이 새 본문인지 확인한다.
 * 캐시가 자주 비도록 별도 스레드가 본문 키를 계속 지워(DEL, 버전은 올리지 않음) 독자들이 miss 로 DB 를 읽는 상태를 많이 만든다.
 * 이 상태에서 수정이 끼어들면 "옛 본문을 읽은 독자의 저장"이 일어날 수 있고, CAS 가 그것을 막아야 한다.
 */
class CacheFillConcurrencyTest extends CachePostFixture {

    static final int ROUNDS = 60, READERS = 16;

    @Test
    void finalCacheValueIsNewBodyAfterConcurrentUpdate() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(READERS + 1);
        AtomicInteger casRounds = new AtomicInteger();
        try {
            for (int round = 0; round < ROUNDS; round++) {
                givenPost("v0-" + round);
                postService.getPost(viewer, postId);   // 옛 본문을 캐시에 올려 둔다

                AtomicBoolean stop = new AtomicBoolean();
                List<Future<?>> tasks = new ArrayList<>();
                for (int i = 0; i < READERS; i++) {
                    tasks.add(pool.submit(() -> {
                        while (!stop.get()) {
                            try { postService.getPost(viewer, postId); } catch (RuntimeException ignored) { }
                        }
                    }));
                }
                tasks.add(pool.submit(() -> {          // miss 를 자주 만든다
                    while (!stop.get()) { redis.delete(bodyKey(postId)); Thread.onSpinWait(); }
                }));

                Thread.sleep(15);
                update("v1-" + round, "수정 본문 " + round, null);   // 동시에 수정 커밋 + 무효화
                Thread.sleep(40);
                stop.set(true);
                for (Future<?> t : tasks) t.get(10, TimeUnit.SECONDS);

                // 최종 상태: 캐시에 값이 있다면 반드시 새 본문이어야 하고, 상세 조회는 새 본문을 돌려줘야 한다
                String cached = redis.opsForValue().get(bodyKey(postId));
                if (cached != null) {
                    assertThat(cached).as("round %d: 캐시에 옛 본문이 남음", round).contains("v1-" + round).doesNotContain("v0-" + round);
                }
                assertThat(postService.getPost(viewer, postId).getTitle()).isEqualTo("v1-" + round);
                String after = redis.opsForValue().get(bodyKey(postId));
                assertThat(after).isNotNull().contains("v1-" + round);
                casRounds.incrementAndGet();
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(casRounds.get()).isEqualTo(ROUNDS);
    }
}
