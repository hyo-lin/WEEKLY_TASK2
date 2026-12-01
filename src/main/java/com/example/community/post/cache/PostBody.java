package com.example.community.post.cache;

import java.time.LocalDateTime;
import java.util.List;

/**
 * post:{id}:body 에 저장되는 게시글 본문. 수정·삭제 때만 바뀌는 값만 담는다.
 * 좋아요·댓글 수, 조회수, is_liked, 닉네임, 프로필 이미지는 넣지 않는다(매번 따로 합친다).
 */
public record PostBody(Long postId, String title, String content, Long userId,
                       LocalDateTime createdAt, List<String> imageUrls) {
}
