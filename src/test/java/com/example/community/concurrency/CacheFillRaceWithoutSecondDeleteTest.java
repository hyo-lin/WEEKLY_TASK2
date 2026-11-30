package com.example.community.concurrency;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/** 문제 재현: 지연 이중 삭제가 없으면(지연 0) 채움 경쟁에서 들어간 옛 값이 TTL 까지 남는다. */
@Import(CacheFillRaceSupport.HookConfig.class)
@TestPropertySource(properties = "app.cache.second-delete-delay=0s")
class CacheFillRaceWithoutSecondDeleteTest extends CacheFillRaceSupport {

    @Test
    void staleBodyStaysInCacheAfterRace() throws Exception {
        givenPost("수정 전");
        Future<?> fill = startFillAndPause(bodyKey(postId));   // 옛 본문을 읽은 채 저장 직전에서 대기

        updateTitle("수정 후");                                  // 수정 커밋 + 즉시 삭제 (아직 캐시에 아무것도 없음)
        resume(fill);                                           // 이제 옛 본문이 캐시에 저장된다

        assertThat(redis.opsForValue().get(bodyKey(postId))).contains("수정 전");
        assertThat(postService.getPost(viewer, postId).getTitle()).isEqualTo("수정 전");   // 재현됨: 수정 후인데 옛 값
        Thread.sleep(1500);
        assertThat(postService.getPost(viewer, postId).getTitle()).isEqualTo("수정 전");   // 시간이 지나도 TTL 까지 그대로
        assertThat(redis.getExpire(bodyKey(postId))).isGreaterThan(500L);
    }

    @Test
    void staleUserSummaryStaysInCacheAfterRace() throws Exception {
        givenPost("작성자 요약 경쟁");
        Future<?> fill = startFillAndPause(userKey(author));

        String nick = uniqueNick();
        changeNickname(nick);
        resume(fill);

        assertThat(redis.opsForValue().get(userKey(author))).doesNotContain(nick);
        assertThat(postService.getPost(viewer, postId).getNickname()).isNotEqualTo(nick);   // 재현됨: 옛 닉네임
    }
}
