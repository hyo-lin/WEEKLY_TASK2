package com.example.community.post.dto.projection;

import java.time.LocalDateTime;

/** 본문 캐시를 채울 때 읽는 컬럼만 담은 조회 결과. 엔티티를 읽을 때 따라오는 post_stats 즉시 로딩을 피한다. */
public interface PostBodyRow {
    Long getPostId();

    String getTitle();

    String getContent();

    Long getUserId();

    LocalDateTime getCreatedAt();
}
