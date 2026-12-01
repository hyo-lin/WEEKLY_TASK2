package com.example.community.concurrency;

import com.example.community.comment.dto.request.CommentCreateRequest;
import com.example.community.comment.service.CommentService;
import com.example.community.post.dto.request.PostCreateRequest;
import com.example.community.post.dto.request.PostUpdateRequest;
import com.example.community.post.dto.response.PostResponse;
import com.example.community.post.service.PostService;
import com.example.community.user.dto.request.UpdateUserRequest;
import com.example.community.user.service.UserService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 캐시 Redis 에 연결할 수 없을 때(연결 실패)도 상세·목록·댓글과 수정·삭제가 DB 로 정상 처리되는지 확인한다.
 * 캐시 연결만 닫힌 포트로 돌린다 (조회수 버퍼가 쓰는 기본 Redis 는 정상).
 */
@TestPropertySource(properties = "app.cache.redis.port=1")
class ReadCacheRedisDownTest extends ConcurrencyTestSupport {

    @Autowired PostService postService;
    @Autowired CommentService commentService;
    @Autowired UserService userService;

    @Test
    void readsAndWritesFallBackToDatabase() {
        List<Long> users = createUsers(2);
        Long author = users.get(0), viewer = users.get(1);
        PostCreateRequest c = new PostCreateRequest();
        ReflectionTestUtils.setField(c, "title", "장애 시 조회");
        ReflectionTestUtils.setField(c, "content", "본문");
        Long postId = postService.createPost(author, c).getPostId();
        CommentCreateRequest cc = new CommentCreateRequest();
        ReflectionTestUtils.setField(cc, "content", "댓글");
        commentService.createComment(postId, author, cc);

        long start = System.nanoTime();
        PostResponse detail = postService.getPost(viewer, postId);
        assertThat(detail.getTitle()).isEqualTo("장애 시 조회");
        assertThat(detail.getNickname()).startsWith("nick");
        assertThat(detail.getCommentCount()).isEqualTo(1);
        assertThat(postService.getPosts(viewer, postId + 1, 5).getPosts()).extracting(PostResponse::getPostId).contains(postId);
        assertThat(commentService.getComments(postId, null, 10).getComments()).hasSize(1);
        assertThat(commentService.getComments(postId, null, 10).getComments().get(0).getNickname()).startsWith("nick");
        long ms = (System.nanoTime() - start) / 1_000_000;
        assertThat(ms).as("연결 실패는 빨리 포기하고 DB 로 넘어가야 한다").isLessThan(5_000);

        // 수정·닉네임 변경·삭제도 캐시 삭제 실패와 무관하게 성공한다
        PostUpdateRequest u = new PostUpdateRequest();
        ReflectionTestUtils.setField(u, "title", "수정됨");
        ReflectionTestUtils.setField(u, "content", "새 본문");
        postService.updatePost(postId, author, u);
        assertThat(postService.getPost(viewer, postId).getTitle()).isEqualTo("수정됨");
        UpdateUserRequest ur = new UpdateUserRequest();
        ReflectionTestUtils.setField(ur, "nickname", "changed");
        userService.updateUser(author, ur);
        assertThat(postService.getPost(viewer, postId).getNickname()).isEqualTo("changed");
        postService.deletePost(postId, author);
    }
}
