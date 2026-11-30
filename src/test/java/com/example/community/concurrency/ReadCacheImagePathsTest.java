package com.example.community.concurrency;

import com.example.community.global.exception.GeneralException;
import com.example.community.global.response.StatusCode;
import com.example.community.image.service.S3Service;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 본문 캐시(PostBody)의 imageUrls 를 바꾸는 경로마다, 캐시가 채워진 상태에서 변경한 뒤 상세 조회가 바뀐 값을 돌려주는지 확인한다.
 * 경로: 수정 시 이미지 추가 / 교체 / 이미지 유지(제목만 수정) / 게시글 삭제(이미지 소프트 삭제) / 생성 시 이미지(캐시가 아직 없음).
 */
class ReadCacheImagePathsTest extends CachePostFixture {

    @MockitoBean S3Service s3Service;   // 이미지 교체·삭제 시의 실제 S3 삭제 호출을 막는다

    @Test
    void addKeepAndReplaceImageOnUpdate() {
        givenPost("이미지 경로");
        assertThat(postService.getPost(viewer, postId).getImageUrls()).isEmpty();
        assertThat(redis.hasKey(bodyKey(postId))).isTrue();

        // 추가: 이미지가 없던 글에 이미지를 붙인다
        update("이미지 경로", "본문", "https://x/a.png");
        assertThat(redis.hasKey(bodyKey(postId))).isFalse();
        assertThat(postService.getPost(viewer, postId).getImageUrls()).containsExactly("https://x/a.png");

        // 유지: 제목만 수정하면 이미지는 그대로, 제목은 새 값
        postService.getPost(viewer, postId);   // 캐시 hit 상태
        update("제목만 수정", "본문", null);
        var kept = postService.getPost(viewer, postId);
        assertThat(kept.getTitle()).isEqualTo("제목만 수정");
        assertThat(kept.getImageUrls()).containsExactly("https://x/a.png");

        // 교체: 다른 이미지로 바꾼다 (이전 이미지는 소프트 삭제)
        update("제목만 수정", "본문", "https://x/b.png");
        assertThat(postService.getPost(viewer, postId).getImageUrls()).containsExactly("https://x/b.png");
        assertThat(redis.opsForValue().get(bodyKey(postId))).contains("https://x/b.png").doesNotContain("https://x/a.png");
        assertThat(redis.opsForValue().get(verKey(postId))).isEqualTo("5");   // 수정 3회 × (PostService + PostImageService 무효화)에서 이미지가 바뀐 2회는 2번씩 → 2+1+2
    }

    @Test
    void createWithImageShowsImageOnFirstRead() {
        givenPost("생성 이미지");
        Long withImage = createPostAs(author, "이미지 있는 글", "https://x/c.png");
        // 생성은 커밋 전에는 아무도 읽을 수 없으므로 캐시 무효화가 필요 없다
        assertThat(redis.hasKey(verKey(withImage))).isFalse();
        assertThat(postService.getPost(viewer, withImage).getImageUrls()).containsExactly("https://x/c.png");
        assertThat(postService.getPost(viewer, withImage).getImageUrls()).containsExactly("https://x/c.png");   // hit
    }

    @Test
    void deleteSoftDeletesImagesAndBodyIsGone() {
        givenPost("삭제 경로");
        update("삭제 경로", "본문", "https://x/d.png");
        assertThat(postService.getPost(viewer, postId).getImageUrls()).containsExactly("https://x/d.png");
        assertThat(redis.hasKey(bodyKey(postId))).isTrue();

        postService.deletePost(postId, author);

        assertThat(redis.hasKey(bodyKey(postId))).isFalse();
        assertThatThrownBy(() -> postService.getPost(viewer, postId))
                .isInstanceOfSatisfying(GeneralException.class, e -> assertThat(e.getStatusCode()).isEqualTo(StatusCode.POST_NOT_FOUND));
        assertThat(jdbc.queryForObject("select count(*) from post_image where post_id=? and deleted_at is null", Integer.class, postId)).isZero();
    }
}
