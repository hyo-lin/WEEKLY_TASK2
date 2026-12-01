package com.example.community.concurrency;

import com.example.community.comment.dto.request.CommentCreateRequest;
import com.example.community.comment.dto.response.CommentResponse;
import com.example.community.comment.service.CommentService;
import com.example.community.global.exception.GeneralException;
import com.example.community.global.response.StatusCode;
import com.example.community.post.dto.request.PostCreateRequest;
import com.example.community.post.dto.request.PostUpdateRequest;
import com.example.community.post.dto.response.PostResponse;
import com.example.community.post.service.PostService;
import com.example.community.postlike.service.PostLikeService;
import com.example.community.postview.buffer.ViewCountBuffer;
import com.example.community.user.dto.request.UpdateUserRequest;
import com.example.community.user.service.UserService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 읽기 캐시(#53) 동작 검증: 키·TTL·값 구성, 무효화 시점(커밋 후), 삭제된 글, 카운터 즉시 반영, 조회수 이벤트. */
class ReadCacheTest extends ConcurrencyTestSupport {

    @Autowired PostService postService;
    @Autowired CommentService commentService;
    @Autowired PostLikeService likeService;
    @Autowired UserService userService;
    @Autowired ViewCountBuffer viewCountBuffer;
    @Autowired StringRedisTemplate redis;
    @Autowired PlatformTransactionManager txManager;

    private Long author, viewer;

    private Long newPost(String title) {
        if (author == null) { List<Long> u = createUsers(2); author = u.get(0); viewer = u.get(1); }
        PostCreateRequest r = new PostCreateRequest();
        ReflectionTestUtils.setField(r, "title", title);
        ReflectionTestUtils.setField(r, "content", "본문 " + title);
        return postService.createPost(author, r).getPostId();
    }

    private PostUpdateRequest updateReq(String title, String content) {
        PostUpdateRequest r = new PostUpdateRequest();
        ReflectionTestUtils.setField(r, "title", title);
        ReflectionTestUtils.setField(r, "content", content);
        return r;
    }

    private UpdateUserRequest userReq(String nickname, String image) {
        UpdateUserRequest r = new UpdateUserRequest();
        ReflectionTestUtils.setField(r, "nickname", nickname);
        ReflectionTestUtils.setField(r, "profileImageUrl", image);
        return r;
    }

    private static String bodyKey(Long id) { return "post:" + id + ":body"; }
    private static String userKey(Long id) { return "user:" + id + ":summary"; }

    @Test
    void bodyAndUserSummaryAreCachedWithTtlAndOnlyStableFields() {
        Long postId = newPost("캐시 구성");
        PostResponse first = postService.getPost(viewer, postId);

        assertThat(redis.hasKey(bodyKey(postId))).isTrue();
        assertThat(redis.hasKey(userKey(author))).isTrue();
        // TTL 10분 + 0~60초 지터
        assertThat(redis.getExpire(bodyKey(postId))).isBetween(590L, 660L);
        assertThat(redis.getExpire(userKey(author))).isBetween(590L, 660L);

        String body = redis.opsForValue().get(bodyKey(postId));
        assertThat(body).contains("title", "content", "userId", "createdAt", "imageUrls");
        assertThat(body).doesNotContain("likeCount", "commentCount", "viewCount", "isLiked", "nickname", "profileImage");
        String summary = redis.opsForValue().get(userKey(author));
        assertThat(summary).contains("nickname", "profileImageUrl");

        // LocalDateTime 이 캐시를 거쳐도 그대로 나온다 (두 번째 호출은 캐시 hit)
        PostResponse second = postService.getPost(viewer, postId);
        assertThat(second.getCreatedAt()).isEqualTo(first.getCreatedAt());
        assertThat(second.getTitle()).isEqualTo(first.getTitle());
        assertThat(second.getNickname()).isEqualTo(first.getNickname());
        // 조회수 버퍼는 TTL 이 없다
        assertThat(redis.getExpire("view:buffer")).isEqualTo(-1L);
    }

    @Test
    void updateIsVisibleRightAfterCommit() {
        Long postId = newPost("수정 전");
        postService.getPost(viewer, postId);
        assertThat(redis.hasKey(bodyKey(postId))).isTrue();
        String tokenBefore = redis.opsForValue().get("post:" + postId + ":ver");

        postService.updatePost(postId, author, updateReq("수정 후", "새 본문"));

        assertThat(redis.hasKey(bodyKey(postId))).isFalse();   // 커밋 후 삭제됨
        assertThat(redis.opsForValue().get("post:" + postId + ":ver")).isNotNull().isNotEqualTo(tokenBefore);   // 새 세대 토큰으로 바뀌었다
        assertThat(redis.getExpire("post:" + postId + ":ver")).isBetween(1L, 3600L);       // 버전 키 TTL = version-ttl
        PostResponse res = postService.getPost(viewer, postId);
        assertThat(res.getTitle()).isEqualTo("수정 후");
        assertThat(res.getContent()).isEqualTo("새 본문");
    }

    @Test
    void deletedPostIs404EvenIfStaleBodyIsInCache() {
        Long postId = newPost("삭제 대상");
        postService.getPost(viewer, postId);
        String staleBody = redis.opsForValue().get(bodyKey(postId));
        assertThat(staleBody).isNotNull();

        postService.deletePost(postId, author);

        assertThat(redis.hasKey(bodyKey(postId))).isFalse();
        assertThatThrownBy(() -> postService.getPost(viewer, postId))
                .isInstanceOfSatisfying(GeneralException.class, e -> assertThat(e.getStatusCode()).isEqualTo(StatusCode.POST_NOT_FOUND));

        // 캐시 삭제가 실패했거나 삭제 직전에 다른 요청이 채운 경우를 가정해 낡은 본문을 다시 넣어도, 삭제 여부를 DB 로 확인하므로 내려가지 않는다
        redis.opsForValue().set(bodyKey(postId), staleBody);
        assertThatThrownBy(() -> postService.getPost(viewer, postId))
                .isInstanceOfSatisfying(GeneralException.class, e -> assertThat(e.getStatusCode()).isEqualTo(StatusCode.POST_NOT_FOUND));
    }

    @Test
    void nicknameAndProfileImageChangeShowUpInListDetailAndComments() {
        Long postId = newPost("작성자 변경");
        commentService.createComment(postId, author, commentReq("작성자 댓글"));
        // 캐시를 채운다
        postService.getPost(viewer, postId);
        postService.getPosts(viewer, postId + 1, 5);
        commentService.getComments(postId, null, 10);
        assertThat(redis.hasKey(userKey(author))).isTrue();

        String nick = "n" + (System.nanoTime() % 1_000_000_000L);   // 공용 DB 에서 닉네임(unique)이 겹치지 않게
        userService.updateUser(author, userReq(nick, "https://x/new-profile.png"));

        assertThat(redis.hasKey(userKey(author))).isFalse();
        PostResponse detail = postService.getPost(viewer, postId);
        assertThat(detail.getNickname()).isEqualTo(nick);
        assertThat(detail.getProfileImage()).isEqualTo("https://x/new-profile.png");
        PostResponse inList = postService.getPosts(viewer, postId + 1, 5).getPosts().stream()
                .filter(p -> p.getPostId().equals(postId)).findFirst().orElseThrow();
        assertThat(inList.getNickname()).isEqualTo(nick);
        assertThat(inList.getProfileImage()).isEqualTo("https://x/new-profile.png");
        CommentResponse comment = commentService.getComments(postId, null, 10).getComments().get(0);
        assertThat(comment.getNickname()).isEqualTo(nick);
        assertThat(comment.getProfileImage()).isEqualTo("https://x/new-profile.png");

        // 이미지를 다시 바꿔도 반영된다 (이전 이미지는 소프트 삭제)
        userService.updateUser(author, userReq(nick, "https://x/second.png"));
        assertThat(postService.getPost(viewer, postId).getProfileImage()).isEqualTo("https://x/second.png");

        // 탈퇴하면 요약 캐시가 지워진다 (S3 삭제 호출을 피하려고 이미지는 DB 에서 먼저 소프트 삭제해 둔다 — 캐시는 건드리지 않는 경로)
        postService.getPost(viewer, postId);
        assertThat(redis.hasKey(userKey(author))).isTrue();
        jdbc.update("update profile_image set deleted_at = now() where user_id = ?", author);
        userService.deleteUser(author);
        assertThat(redis.hasKey(userKey(author))).isFalse();
    }

    @Test
    void rollbackDoesNotEvictAndCommitDoes() {
        Long postId = newPost("롤백 확인");
        postService.getPost(viewer, postId);
        assertThat(redis.hasKey(bodyKey(postId))).isTrue();

        new TransactionTemplate(txManager).executeWithoutResult(s -> {
            postService.updatePost(postId, author, updateReq("롤백될 제목", "롤백될 본문"));
            assertThat(redis.hasKey(bodyKey(postId))).isTrue();   // 커밋 전에는 지우지 않는다
            s.setRollbackOnly();
        });

        assertThat(redis.hasKey(bodyKey(postId))).isTrue();      // 롤백이므로 그대로
        assertThat(postService.getPost(viewer, postId).getTitle()).isEqualTo("롤백 확인");

        new TransactionTemplate(txManager).executeWithoutResult(s ->
                postService.updatePost(postId, author, updateReq("커밋된 제목", "커밋된 본문")));
        assertThat(redis.hasKey(bodyKey(postId))).isFalse();     // 커밋 후 삭제
        assertThat(postService.getPost(viewer, postId).getTitle()).isEqualTo("커밋된 제목");
    }

    @Test
    void likeAndCommentCountsAreNotCached() {
        Long postId = newPost("카운터");
        PostResponse before = postService.getPost(viewer, postId);
        assertThat(before.getLikeCount()).isZero();
        assertThat(before.getCommentCount()).isZero();
        assertThat(redis.hasKey(bodyKey(postId))).isTrue();   // 본문은 캐시된 상태에서

        likeService.like(postId, viewer);
        commentService.createComment(postId, viewer, commentReq("댓글"));

        PostResponse after = postService.getPost(viewer, postId);
        assertThat(after.getLikeCount()).isEqualTo(1);
        assertThat(after.isLiked()).isTrue();
        assertThat(after.getCommentCount()).isEqualTo(1);

        likeService.unlike(postId, viewer);
        assertThat(postService.getPost(viewer, postId).getLikeCount()).isZero();
        assertThat(postService.getPost(author, postId).isLiked()).isFalse();
    }

    @Test
    void viewEventIsPublishedOnCacheHitToo() {
        Long postId = newPost("조회수");
        int base = viewCountBuffer.get(postId);
        postService.getPost(viewer, postId);   // miss
        postService.getPost(viewer, postId);   // hit
        postService.getPost(viewer, postId);   // hit
        assertThat(viewCountBuffer.get(postId)).isEqualTo(base + 3);
        assertThat(postService.getPost(viewer, postId).getViewCount()).isEqualTo(base + 3);   // 조회 시점 값(DB 0 + 버퍼)
    }

    private CommentCreateRequest commentReq(String content) {
        CommentCreateRequest r = new CommentCreateRequest();
        ReflectionTestUtils.setField(r, "content", content);
        return r;
    }
}
