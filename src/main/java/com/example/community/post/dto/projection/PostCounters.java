package com.example.community.post.dto.projection;

/** 상세 조회용 카운터. post.view_count 와 post_stats 를 한 쿼리로 읽는다(카운터 행이 없으면 0). */
public interface PostCounters {
    int getViewCount();

    int getLikeCount();

    int getCommentCount();
}
