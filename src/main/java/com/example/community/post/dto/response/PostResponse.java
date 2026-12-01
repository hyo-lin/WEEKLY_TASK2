package com.example.community.post.dto.response;

import com.example.community.post.cache.PostBody;
import com.example.community.post.model.Post;
import com.example.community.user.cache.UserSummary;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Getter;

import java.time.LocalDateTime;
import java.util.List;

@Getter
@AllArgsConstructor
public class PostResponse {

    @JsonProperty("post_id")
    private Long postId;

    private String title;

    @JsonProperty("post_content")
    private String content;

    @JsonProperty("user_id")
    private Long userId;

    private String nickname;

    @JsonProperty("is_liked")
    private boolean isLiked;

    @JsonProperty("like_count")
    private int likeCount;

    @JsonProperty("view_count")
    private int viewCount;

    @JsonProperty("comment_count")
    private int commentCount;

    @JsonProperty("profile_image")
    private String profileImage;

    @JsonProperty("image_urls")
    private List<String> imageUrls;

    @JsonProperty("created_at")
    private LocalDateTime createdAt;

    // 엔티티 기반 - createPost, getPosts, getPost, updatePost용
    public static PostResponse from(Post post, int viewCount, List<String> imageUrls, String profileImageUrl, boolean isLiked) {
        return new PostResponse(
                post.getId(),
                post.getTitle(),
                post.getContent(),
                post.getUser().getId(),
                post.getUser().getNickname(),
                isLiked,
                post.getLikeCount(),
                viewCount,
                post.getCommentCount(),
                profileImageUrl,
                imageUrls,
                post.getCreatedAt()
        );
    }

    // 목록(캐시 경로) - 닉네임·프로필 이미지는 작성자 요약 캐시에서 온다. post.getUser() 는 id 만 읽는다.
    public static PostResponse from(Post post, UserSummary author, int viewCount) {
        return new PostResponse(
                post.getId(),
                post.getTitle(),
                post.getContent(),
                post.getUser().getId(),
                author.nickname(),
                false,
                post.getLikeCount(),
                viewCount,
                post.getCommentCount(),
                author.profileImageUrl(),
                List.of(),
                post.getCreatedAt()
        );
    }

    // 상세(캐시 경로) - 본문 캐시 + 작성자 요약 + 카운터를 합친다
    public static PostResponse from(PostBody body, UserSummary author, boolean isLiked,
                                    int likeCount, int viewCount, int commentCount) {
        return new PostResponse(
                body.postId(),
                body.title(),
                body.content(),
                body.userId(),
                author.nickname(),
                isLiked,
                likeCount,
                viewCount,
                commentCount,
                author.profileImageUrl(),
                body.imageUrls(),
                body.createdAt()
        );
    }

    // 검색 결과 기반 - searchPosts용
    public static PostResponse from(Long postId, String title, Long userId, String nickname,
                                    boolean isLiked, int likeCount, int viewCount, int commentCount,
                                    String profileImage, LocalDateTime createdAt) {
        return new PostResponse(
                postId, title, null, userId, nickname, isLiked, likeCount,
                viewCount, commentCount, profileImage, List.of(), createdAt
        );
    }
}
