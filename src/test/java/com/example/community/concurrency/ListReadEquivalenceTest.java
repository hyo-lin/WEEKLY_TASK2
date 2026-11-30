package com.example.community.concurrency;

import com.example.community.comment.dto.response.CommentCursorResponse;
import com.example.community.comment.dto.response.CommentResponse;
import com.example.community.comment.service.CommentService;
import com.example.community.post.dto.response.PostCursorResponse;
import com.example.community.post.dto.response.PostResponse;
import com.example.community.post.service.PostService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 목록·댓글 응답이 쿼리 구조(N+1 제거) 전후로 같은지 확인한다.
 * 기대값은 서비스를 거치지 않고 SQL 로 직접 만든다: 개수, 순서, 닉네임, 프로필 이미지 URL(없으면 null, 소프트 삭제도 null).
 */
class ListReadEquivalenceTest extends ListReadSupport {

    @Autowired PostService postService;
    @Autowired CommentService commentService;

    @Test
    void postListMatchesDatabase() {
        seedListData(40, 60, 25);
        int size = 15;

        PostCursorResponse res = postService.getPosts(viewer, topCursor(), size);

        List<Map<String, Object>> expected = jdbc.queryForList(
                "select p.post_id, u.nickname, u.user_id, pi.image_url from post p join user u on u.user_id = p.user_id "
                        + "left join profile_image pi on pi.user_id = u.user_id and pi.deleted_at is null "
                        + "where p.deleted_at is null and p.post_id < ? order by p.post_id desc limit ?", topCursor(), size);

        assertThat(res.getPosts()).hasSize(size);
        assertThat(res.isHasNext()).isTrue();
        for (int i = 0; i < size; i++) {
            PostResponse a = res.getPosts().get(i);
            Map<String, Object> e = expected.get(i);
            assertThat(a.getPostId()).isEqualTo(((Number) e.get("post_id")).longValue());
            assertThat(a.getNickname()).isEqualTo(e.get("nickname"));
            assertThat(a.getUserId()).isEqualTo(((Number) e.get("user_id")).longValue());
            assertThat(a.getProfileImage()).isEqualTo(e.get("image_url"));
        }
        // 프로필 이미지가 없는 사용자의 글이 실제로 포함돼 있어야 검증 의미가 있다 (다른 페이지로 확인)
        PostCursorResponse all = postService.getPosts(viewer, topCursor(), 60);
        assertThat(all.getPosts()).anyMatch(p -> noImageUsers.contains(p.getUserId()) && p.getProfileImage() == null);
        assertThat(all.getPosts()).filteredOn(p -> !noImageUsers.contains(p.getUserId()))
                .allMatch(p -> p.getProfileImage() != null);
    }

    @Test
    void commentListMatchesDatabase() {
        seedListData(40, 60, 25);
        int size = 20;

        CommentCursorResponse res = commentService.getComments(hotPostId, null, size);

        List<Map<String, Object>> expected = jdbc.queryForList(
                "select c.comment_id, c.content, u.nickname, u.user_id, pi.image_url from comment c join user u on u.user_id = c.user_id "
                        + "left join profile_image pi on pi.user_id = u.user_id and pi.deleted_at is null "
                        + "where c.post_id = ? order by c.comment_id asc limit ?", hotPostId, size);

        assertThat(res.getComments()).hasSize(size);
        assertThat(res.isHasNext()).isTrue();
        for (int i = 0; i < size; i++) {
            CommentResponse a = res.getComments().get(i);
            Map<String, Object> e = expected.get(i);
            assertThat(a.getCommentId()).isEqualTo(((Number) e.get("comment_id")).longValue());
            assertThat(a.getContent()).isEqualTo(e.get("content"));
            assertThat(a.getNickname()).isEqualTo(e.get("nickname"));
            assertThat(a.getProfileImage()).isEqualTo(e.get("image_url"));
        }
        assertThat(res.getComments()).anyMatch(c -> noImageUsers.contains(c.getUserId()) && c.getProfileImage() == null);

        // 다음 페이지(마지막 페이지): 남은 5건, hasNext=false
        Long cursor = res.getComments().get(size - 1).getCommentId();
        CommentCursorResponse next = commentService.getComments(hotPostId, cursor, size);
        assertThat(next.getComments()).hasSize(5);
        assertThat(next.isHasNext()).isFalse();
    }
}
