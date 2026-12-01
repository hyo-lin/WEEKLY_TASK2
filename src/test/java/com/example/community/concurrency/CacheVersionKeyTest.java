package com.example.community.concurrency;

import com.example.community.global.exception.GeneralException;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 버전 키 정리: TTL, 없는/삭제된 글, 버전 키 없이 남은 본문. */
class CacheVersionKeyTest extends CachePostFixture {

    private static final long VERSION_TTL_SECONDS = 3600;

    private Set<String> versionKeys() {
        Set<String> keys = redis.keys("post:*:ver");
        return keys == null ? Set.of() : keys;
    }

    @Test
    void unknownPostIdsLeaveNoVersionKeys() {
        givenPost("존재하는 글");
        Set<String> before = versionKeys();
        long base = 9_100_000_000L + (System.nanoTime() % 1_000_000L) * 1000;   // 존재하지 않는 ID 범위

        for (int i = 0; i < 1000; i++) {
            long id = base + i;
            assertThatThrownBy(() -> postService.getPost(viewer, id)).isInstanceOf(GeneralException.class);
        }

        assertThat(versionKeys()).isEqualTo(before);   // 없는 ID 1000개 → 남은 post:*:ver 키 0개(늘지 않음)
        for (int i = 0; i < 1000; i++) assertThat(redis.hasKey(verKey(base + i))).isFalse();
    }

    @Test
    void deletedPostLeavesNoVersionKey() {
        givenPost("삭제 대상");
        postService.getPost(viewer, postId);
        assertThat(redis.hasKey(verKey(postId))).isTrue();

        postService.deletePost(postId, author);                       // 무효화가 새 토큰을 만든다
        assertThatThrownBy(() -> postService.getPost(viewer, postId)).isInstanceOf(GeneralException.class);

        assertThat(redis.hasKey(verKey(postId))).isFalse();           // 삭제된 글 조회는 버전 키를 남기지 않는다
        assertThat(redis.hasKey(bodyKey(postId))).isFalse();
    }

    @Test
    void versionKeyHasTtlAfterCreateInvalidateAndStore() {
        givenPost("TTL 확인");

        postService.getPost(viewer, postId);                           // 생성(읽을 때) + CAS 저장
        long verTtl = redis.getExpire(verKey(postId)), bodyTtl = redis.getExpire(bodyKey(postId));
        assertThat(verTtl).isBetween(1L, VERSION_TTL_SECONDS);         // 생성 시 TTL
        assertThat(verTtl).isGreaterThanOrEqualTo(bodyTtl);            // 저장 직후 버전 키 TTL ≥ 본문 TTL

        update("수정", "수정 본문", null);                             // 무효화
        assertThat(redis.getExpire(verKey(postId))).isBetween(VERSION_TTL_SECONDS - 5, VERSION_TTL_SECONDS);   // 새 토큰도 TTL

        postService.getPost(viewer, postId);                           // 다시 저장 → TTL 연장
        assertThat(redis.getExpire(verKey(postId))).isGreaterThanOrEqualTo(redis.getExpire(bodyKey(postId)));
    }

    /** 버전 키만 사라지고(만료·축출) 본문이 남은 경우: 옛 본문을 내보내지 않고 DB 값을 반환한 뒤 새 토큰으로 다시 채운다. */
    @Test
    void bodyWithoutVersionKeyIsTreatedAsMissAndRefilled() {
        givenPost("수정 전");
        postService.getPost(viewer, postId);
        String oldBodyJson = redis.opsForValue().get(bodyKey(postId));
        assertThat(oldBodyJson).contains("수정 전");

        update("수정 후", "수정된 본문", null);                         // 무효화: 본문 삭제 + 새 토큰
        redis.opsForValue().set(bodyKey(postId), oldBodyJson);         // 옛(수정 전) 본문이 남아 있는 상황을 만든다
        redis.delete(verKey(postId));                                  // 버전 키만 만료·축출

        var res = postService.getPost(viewer, postId);
        assertThat(res.getTitle()).isEqualTo("수정 후");                // 캐시의 옛 본문이 아니라 DB 의 새 본문
        assertThat(res.getContent()).isEqualTo("수정된 본문");
        assertThat(redis.opsForValue().get(bodyKey(postId))).contains("수정 후").doesNotContain("수정 전");   // 새 토큰으로 다시 채워짐
        assertThat(redis.hasKey(verKey(postId))).isTrue();

        assertThat(postService.getPost(viewer, postId).getTitle()).isEqualTo("수정 후");   // 다음 조회는 hit
    }
}
