package com.example.community.concurrency;

import com.example.community.global.cache.RedisCache;
import com.example.community.post.cache.PostBody;
import com.example.community.post.dto.response.PostResponse;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/**
 * CodeRabbit 시나리오 재현: 독자가 miss 로 옛 본문을 읽는 중에 작성자의 수정이 커밋되고 무효화가 끝난 뒤, 독자가 옛 본문을 저장하려 한다.
 *
 * 재현 방법(운영 코드에 훅 없음): RedisCache 빈을 Mockito spy 로 감싸 "CAS 저장(putIfVersion)" 호출만 래치로 멈춘다.
 * 즉 독자는 실제 서비스 경로(① 버전·캐시 읽기 → ② DB 읽기)를 그대로 지나 ③ 저장 직전에서 멈추고, 그 사이 실제 수정 트랜잭션이
 * 커밋·무효화(INCR+DEL)된 뒤 ③ 이 이어진다.
 */
class CacheFillCasRaceTest extends CachePostFixture {

    @MockitoSpyBean(name = "postBodyCache") RedisCache<PostBody> postBodyCache;
    @Autowired MeterRegistry meters;

    private double casRejected() {
        var c = meters.find("app.cache.requests").tag("cache", "post_body").tag("result", "cas_rejected").counter();
        return c == null ? 0 : c.count();
    }

    @Test
    void staleFillIsRejectedAndNextReadReturnsNewBody() throws Exception {
        givenPost("수정 전");
        CountDownLatch reachedStore = new CountDownLatch(1), proceed = new CountDownLatch(1);
        AtomicBoolean firstOnly = new AtomicBoolean(true);
        doAnswer(inv -> {
            if (firstOnly.compareAndSet(true, false)) {      // 독자(첫 저장 시도)만 ③ 직전에서 멈춘다
                reachedStore.countDown();
                proceed.await(10, TimeUnit.SECONDS);
            }
            return inv.callRealMethod();
        }).when(postBodyCache).putIfVersion(any(), any(), any(), any());

        double rejectedBefore = casRejected();
        ExecutorService reader = Executors.newSingleThreadExecutor();
        Future<PostResponse> readerResult = reader.submit(() -> postService.getPost(viewer, postId));   // ① ② 를 지나 ③ 직전에서 대기
        assertThat(reachedStore.await(10, TimeUnit.SECONDS)).isTrue();

        update("수정 후", "수정된 본문", null);                   // 수정 커밋 + 무효화(버전 INCR + DEL)
        assertThat(redis.opsForValue().get(verKey(postId))).isEqualTo("1");

        proceed.countDown();                                     // 독자의 ③ 을 이어 간다 (옛 본문, 옛 버전 "0")
        PostResponse stale = readerResult.get(10, TimeUnit.SECONDS);
        reader.shutdown();

        assertThat(stale.getTitle()).isEqualTo("수정 전");        // 그 독자 자신의 응답은 읽은 시점의 값 (정상)
        assertThat(redis.hasKey(bodyKey(postId))).isFalse();      // 그러나 옛 본문은 캐시에 들어가지 못했다
        assertThat(casRejected()).isEqualTo(rejectedBefore + 1);

        PostResponse next = postService.getPost(viewer, postId);  // 다음 조회는 DB 의 새 본문
        assertThat(next.getTitle()).isEqualTo("수정 후");
        assertThat(next.getContent()).isEqualTo("수정된 본문");
        assertThat(redis.opsForValue().get(bodyKey(postId))).contains("수정 후");   // 새 본문이 정상적으로 캐시됨
        assertThat(postService.getPost(viewer, postId).getTitle()).isEqualTo("수정 후");   // hit
    }

    @Test
    void fillWithoutConcurrentUpdateStillStoresAndKeeps() throws Exception {
        givenPost("수정 없음");
        postService.getPost(viewer, postId);
        assertThat(redis.hasKey(bodyKey(postId))).isTrue();
        assertThat(redis.hasKey(verKey(postId))).isFalse();      // 수정이 없으면 버전 키도 만들어지지 않는다
        Thread.sleep(1500);
        assertThat(redis.hasKey(bodyKey(postId))).isTrue();      // 지연 이중 삭제 같은 것이 없어 그대로 유지
        assertThat(postService.getPost(viewer, postId).getTitle()).isEqualTo("수정 없음");
    }
}
