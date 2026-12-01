package com.example.community.concurrency;

import com.example.community.global.cache.RedisCache;
import com.example.community.post.cache.PostBody;
import com.example.community.post.dto.response.PostResponse;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/**
 * CodeRabbit 시나리오 재현: 독자가 miss 로 옛 본문을 읽는 중에 작성자의 수정이 커밋되고 무효화가 끝난 뒤, 독자가 옛 본문을 저장하려 한다.
 * 추가 지적: 그 사이 Redis 상태(버전 키)까지 사라져도 옛 본문이 통과하면 안 된다.
 *
 * 재현 방법(운영 코드에 훅 없음): RedisCache 빈을 Mockito spy 로 감싸 "CAS 저장(putIfVersion)" 호출만 래치로 멈춘다.
 * 즉 독자는 실제 서비스 경로(① 토큰·캐시 읽기 → ② DB 읽기)를 그대로 지나 ③ 저장 직전에서 멈추고, 그 사이 실제 수정 트랜잭션이
 * 커밋·무효화(새 토큰 SET + DEL)되거나 Redis 상태가 유실된 뒤 ③ 이 이어진다.
 */
class CacheFillCasRaceTest extends CachePostFixture {

    @MockitoSpyBean(name = "postBodyCache") RedisCache<PostBody> postBodyCache;
    @Autowired MeterRegistry meters;

    private final CountDownLatch reachedStore = new CountDownLatch(1), proceed = new CountDownLatch(1);
    private ExecutorService reader;

    private double casRejected() {
        var c = meters.find("app.cache.requests").tag("cache", "post_body").tag("result", "cas_rejected").counter();
        return c == null ? 0 : c.count();
    }

    /** 첫 저장 시도(독자)만 ③ 직전에서 멈추게 하고, 그 독자의 조회를 시작한다. */
    private Future<PostResponse> startReaderPausedBeforeStore() throws Exception {
        AtomicBoolean firstOnly = new AtomicBoolean(true);
        doAnswer(inv -> {
            if (firstOnly.compareAndSet(true, false)) {
                reachedStore.countDown();
                proceed.await(10, TimeUnit.SECONDS);
            }
            return inv.callRealMethod();
        }).when(postBodyCache).putIfVersion(any(), any(), any(), any());
        reader = Executors.newSingleThreadExecutor();
        Future<PostResponse> result = reader.submit(() -> postService.getPost(viewer, postId));   // ① ② 를 지나 ③ 직전에서 대기
        assertThat(reachedStore.await(10, TimeUnit.SECONDS)).isTrue();
        return result;
    }

    private PostResponse resumeReader(Future<PostResponse> pending) throws Exception {
        proceed.countDown();
        PostResponse r = pending.get(10, TimeUnit.SECONDS);
        reader.shutdown();
        return r;
    }

    /** Redis 상태 유실(Pod 재생성, PVC 없음)을 FLUSHALL 로 흉내 낸다. */
    private void loseRedisState() {
        redis.execute((RedisCallback<Object>) c -> {
            c.serverCommands().flushAll();
            return null;
        });
    }

    @Test
    void staleFillIsRejectedAndNextReadReturnsNewBody() throws Exception {
        givenPost("수정 전");
        double rejectedBefore = casRejected();
        Future<PostResponse> readerResult = startReaderPausedBeforeStore();
        String readerToken = redis.opsForValue().get(verKey(postId));   // 독자가 읽을 때 만든 토큰
        assertThat(readerToken).isNotNull();

        update("수정 후", "수정된 본문", null);                   // 수정 커밋 + 무효화(새 토큰 SET + DEL)
        assertThat(redis.opsForValue().get(verKey(postId))).isNotNull().isNotEqualTo(readerToken);

        PostResponse stale = resumeReader(readerResult);         // 독자의 ③ 을 이어 간다 (옛 본문, 옛 토큰)

        assertThat(stale.getTitle()).isEqualTo("수정 전");        // 그 독자 자신의 응답은 읽은 시점의 값 (정상)
        assertThat(redis.hasKey(bodyKey(postId))).isFalse();      // 그러나 옛 본문은 캐시에 들어가지 못했다
        assertThat(casRejected()).isEqualTo(rejectedBefore + 1);

        PostResponse next = postService.getPost(viewer, postId);  // 다음 조회는 DB 의 새 본문
        assertThat(next.getTitle()).isEqualTo("수정 후");
        assertThat(next.getContent()).isEqualTo("수정된 본문");
        assertThat(redis.opsForValue().get(bodyKey(postId))).contains("수정 후");   // 새 본문이 정상적으로 캐시됨
        assertThat(postService.getPost(viewer, postId).getTitle()).isEqualTo("수정 후");   // hit
    }

    /** CodeRabbit 추가 지적 순서: 독자가 키 없음으로 읽음 → 수정·무효화 → Redis 상태 유실 → 독자의 옛 본문 저장. */
    @Test
    void staleFillIsRejectedEvenWhenRedisStateIsLostAfterInvalidation() throws Exception {
        givenPost("수정 전");
        assertThat(redis.hasKey(verKey(postId))).isFalse();       // 독자가 읽는 시점에 버전 키가 없다
        double rejectedBefore = casRejected();
        Future<PostResponse> readerResult = startReaderPausedBeforeStore();

        update("수정 후", "수정된 본문", null);                   // 수정 커밋 + 무효화 (옛 방식이면 버전 0 → 1)
        loseRedisState();                                        // 버전 키가 사라진다
        assertThat(redis.hasKey(verKey(postId))).isFalse();

        PostResponse stale = resumeReader(readerResult);

        assertThat(stale.getTitle()).isEqualTo("수정 전");        // 독자 자신의 응답
        assertThat(redis.hasKey(bodyKey(postId))).isFalse();      // 옛 본문 저장은 거부됐다 (키 없음 → 거부)
        assertThat(casRejected()).isEqualTo(rejectedBefore + 1);

        PostResponse next = postService.getPost(viewer, postId);  // 다음 조회는 새 본문을 읽고 캐시한다
        assertThat(next.getTitle()).isEqualTo("수정 후");
        assertThat(redis.opsForValue().get(bodyKey(postId))).contains("수정 후");
        assertThat(postService.getPost(viewer, postId).getTitle()).isEqualTo("수정 후");   // hit
    }

    /** 수정 없이 상태만 유실: 독자 저장은 거부되지만 다음 조회에서 정상적으로 다시 채워진다. */
    @Test
    void lostStateWithoutUpdateRejectsFillThenRefillsOnNextRead() throws Exception {
        givenPost("수정 없음");
        double rejectedBefore = casRejected();
        Future<PostResponse> readerResult = startReaderPausedBeforeStore();

        loseRedisState();
        PostResponse first = resumeReader(readerResult);

        assertThat(first.getTitle()).isEqualTo("수정 없음");
        assertThat(redis.hasKey(bodyKey(postId))).isFalse();      // 키가 없어 저장 거부 (유실 직후 첫 채움 1회 손해)
        assertThat(casRejected()).isEqualTo(rejectedBefore + 1);

        assertThat(postService.getPost(viewer, postId).getTitle()).isEqualTo("수정 없음");   // 다시 채운다
        assertThat(redis.hasKey(bodyKey(postId))).isTrue();
        assertThat(postService.getPost(viewer, postId).getTitle()).isEqualTo("수정 없음");   // hit
    }

    /** 정상 채움: 키 없음 → 토큰 생성 → 저장 성공 → 이후 hit. */
    @Test
    void fillWithoutConcurrentUpdateStillStoresAndKeeps() throws Exception {
        givenPost("수정 없음");
        double rejectedBefore = casRejected();
        postService.getPost(viewer, postId);
        assertThat(redis.hasKey(bodyKey(postId))).isTrue();      // 저장 성공
        String token = redis.opsForValue().get(verKey(postId));
        assertThat(token).isNotNull();                           // 읽을 때 토큰이 만들어졌다
        assertThat(UUID.fromString(token)).isNotNull();          // UUID 형식
        assertThat(redis.getExpire(verKey(postId))).isBetween(1L, 3600L);   // 버전 키 TTL = version-ttl
        assertThat(casRejected()).isEqualTo(rejectedBefore);
        Thread.sleep(1500);
        assertThat(redis.hasKey(bodyKey(postId))).isTrue();      // 지연 이중 삭제 같은 것이 없어 그대로 유지
        assertThat(postService.getPost(viewer, postId).getTitle()).isEqualTo("수정 없음");   // hit
        assertThat(redis.opsForValue().get(verKey(postId))).isEqualTo(token);   // hit 는 토큰을 바꾸지 않는다
    }
}
