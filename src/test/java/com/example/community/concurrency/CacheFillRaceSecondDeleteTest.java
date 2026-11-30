package com.example.community.concurrency;

import com.example.community.global.cache.CacheInvalidator;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import java.time.Duration;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** 지연 이중 삭제(1초) 적용: 같은 경쟁이 일어나도 두 번째 삭제가 옛 값을 지워 이후 조회가 새 값을 준다. */
@Import(CacheFillRaceSupport.HookConfig.class)
@TestPropertySource(properties = "app.cache.second-delete-delay=1s")
class CacheFillRaceSecondDeleteTest extends CacheFillRaceSupport {

    @Autowired CacheInvalidator invalidator;

    @Test
    void secondDeleteRemovesStaleBody() throws Exception {
        givenPost("수정 전");
        Future<?> fill = startFillAndPause(bodyKey(postId));

        updateTitle("수정 후");
        assertThat(invalidator.pendingSecondDeletes()).isEqualTo(1);   // 두 번째 삭제가 예약됨 (요청 스레드는 막히지 않음)
        resume(fill);

        // 경쟁이 실제로 일어났다: 옛 본문이 캐시에 들어갔다 (두 번째 삭제 전까지의 창)
        assertThat(redis.opsForValue().get(bodyKey(postId))).contains("수정 전");

        // 1초 + 여유 안에 캐시가 지워지고, 이후 상세 조회는 새 값
        await().atMost(Duration.ofSeconds(4)).untilAsserted(() ->
                assertThat(redis.hasKey(bodyKey(postId))).isFalse());
        assertThat(postService.getPost(viewer, postId).getTitle()).isEqualTo("수정 후");
        assertThat(invalidator.pendingSecondDeletes()).isZero();
    }

    @Test
    void secondDeleteRemovesStaleUserSummary() throws Exception {
        givenPost("작성자 요약 경쟁");
        Future<?> fill = startFillAndPause(userKey(author));

        String nick = uniqueNick();
        changeNickname(nick);
        resume(fill);
        assertThat(redis.opsForValue().get(userKey(author))).doesNotContain(nick);   // 경쟁 발생

        await().atMost(Duration.ofSeconds(4)).untilAsserted(() ->
                assertThat(redis.hasKey(userKey(author))).isFalse());
        assertThat(postService.getPost(viewer, postId).getNickname()).isEqualTo(nick);
    }

    @Test
    void cacheIsFilledAndKeptWhenThereIsNoUpdate() throws Exception {
        givenPost("수정 없음");
        Future<?> fill = startFillAndPause(bodyKey(postId));
        resume(fill);

        assertThat(redis.hasKey(bodyKey(postId))).isTrue();
        Thread.sleep(2000);   // 두 번째 삭제 지연(1초)보다 오래 기다려도 무효화가 없으면 그대로 유지된다
        assertThat(redis.hasKey(bodyKey(postId))).isTrue();
        assertThat(redis.hasKey(userKey(author))).isTrue();
        assertThat(invalidator.pendingSecondDeletes()).isZero();
        assertThat(postService.getPost(viewer, postId).getTitle()).isEqualTo("수정 없음");
    }
}
