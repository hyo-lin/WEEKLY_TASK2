package com.example.community.concurrency;

import com.example.community.global.cache.CacheInvalidator;
import com.example.community.post.dto.request.PostCreateRequest;
import com.example.community.post.dto.request.PostUpdateRequest;
import com.example.community.post.dto.response.PostResponse;
import com.example.community.post.service.PostService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** app.cache.enabled=false 면 캐시 키를 만들지 않고 기존 경로로 같은 응답을 준다. */
@TestPropertySource(properties = "app.cache.enabled=false")
class ReadCacheDisabledTest extends ConcurrencyTestSupport {

    @Autowired PostService postService;
    @Autowired StringRedisTemplate redis;
    @Autowired CacheInvalidator invalidator;

    @Test
    void noCacheKeysAreWritten() {
        List<Long> users = createUsers(2);
        PostCreateRequest c = new PostCreateRequest();
        ReflectionTestUtils.setField(c, "title", "캐시 끔");
        ReflectionTestUtils.setField(c, "content", "본문");
        Long postId = postService.createPost(users.get(0), c).getPostId();

        PostResponse detail = postService.getPost(users.get(1), postId);
        postService.getPosts(users.get(1), postId + 1, 5);

        assertThat(detail.getTitle()).isEqualTo("캐시 끔");
        assertThat(redis.hasKey("post:" + postId + ":body")).isFalse();
        assertThat(redis.hasKey("user:" + users.get(0) + ":summary")).isFalse();
    }

    @Test
    void noSecondDeleteIsScheduledWhenDisabled() {
        List<Long> users = createUsers(2);
        PostCreateRequest c = new PostCreateRequest();
        ReflectionTestUtils.setField(c, "title", "예약 없음");
        ReflectionTestUtils.setField(c, "content", "본문");
        Long postId = postService.createPost(users.get(0), c).getPostId();
        PostUpdateRequest u = new PostUpdateRequest();
        ReflectionTestUtils.setField(u, "title", "수정");
        ReflectionTestUtils.setField(u, "content", "수정 본문");

        postService.updatePost(postId, users.get(0), u);   // 무효화 경로를 지나도

        assertThat(invalidator.pendingSecondDeletes()).isZero();   // 삭제도 예약도 하지 않는다
    }
}
