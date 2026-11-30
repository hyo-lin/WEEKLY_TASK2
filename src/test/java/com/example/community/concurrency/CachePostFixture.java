package com.example.community.concurrency;

import com.example.community.post.dto.request.PostCreateRequest;
import com.example.community.post.dto.request.PostUpdateRequest;
import com.example.community.post.service.PostService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

/** 본문 캐시 테스트 공통: 작성자·조회자·게시글 생성/수정 도우미와 캐시 키 이름. */
abstract class CachePostFixture extends ConcurrencyTestSupport {

    @Autowired protected PostService postService;
    @Autowired protected StringRedisTemplate redis;

    protected Long author, viewer, postId;

    protected static String bodyKey(Long id) { return "post:" + id + ":body"; }
    protected static String verKey(Long id) { return "post:" + id + ":ver"; }

    protected void givenPost(String title) {
        List<Long> users = createUsers(2);
        author = users.get(0);
        viewer = users.get(1);
        postId = createPostAs(author, title, null);
    }

    protected Long createPostAs(Long userId, String title, String attachFileUrl) {
        PostCreateRequest c = new PostCreateRequest();
        ReflectionTestUtils.setField(c, "title", title);
        ReflectionTestUtils.setField(c, "content", "본문");
        ReflectionTestUtils.setField(c, "attachFileUrl", attachFileUrl);
        return postService.createPost(userId, c).getPostId();
    }

    protected void update(String title, String content, String attachFileUrl) {
        PostUpdateRequest u = new PostUpdateRequest();
        ReflectionTestUtils.setField(u, "title", title);
        ReflectionTestUtils.setField(u, "content", content);
        ReflectionTestUtils.setField(u, "attachFileUrl", attachFileUrl);
        postService.updatePost(postId, author, u);
    }
}
