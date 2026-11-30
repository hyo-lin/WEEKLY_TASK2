package com.example.community.concurrency;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * 목록 조회(GET /posts, GET /posts/{id}/comments) 테스트용 시드. 프로필 이미지가 없는 사용자도 섞는다.
 * 같은 DB 에 다른 테스트 데이터가 있어도 영향받지 않도록, 시드한 게시글 범위(firstPostId..lastPostId)와 cursor 로만 조회한다.
 */
abstract class ListReadSupport extends ConcurrencyTestSupport {

    protected Long viewer;
    protected Long lastPostId;      // 시드 게시글 중 가장 큰 id
    protected Long firstPostId;
    protected Long hotPostId;       // 댓글이 많은 게시글
    protected final List<Long> noImageUsers = new ArrayList<>();

    /** @param users 사용자 수(10% 는 프로필 이미지 없음), posts 게시글 수, hotComments 인기 글의 댓글 수(서로 다른 사용자) */
    protected void seedListData(int users, int posts, int hotComments) {
        List<Long> ids = createUsers(users);
        viewer = ids.get(0);
        for (int i = 0; i < ids.size(); i++) {
            if (i % 10 == 9) { noImageUsers.add(ids.get(i)); continue; }
            jdbc.update("insert into profile_image(user_id, image_url, created_at) values (?, ?, now())", ids.get(i), "https://x/p" + ids.get(i) + ".png");
        }
        // 소프트 삭제된 이미지가 있는 사용자 (이미지 없음으로 보여야 한다)
        Long softDeleted = ids.get(1);
        jdbc.update("update profile_image set deleted_at = now() where user_id = ?", softDeleted);
        noImageUsers.add(softDeleted);

        Random rnd = new Random(7);
        long maxBefore = jdbc.queryForObject("select coalesce(max(post_id), 0) from post", Long.class);
        List<Object[]> rows = new ArrayList<>();
        for (int i = 0; i < posts; i++) rows.add(new Object[]{ids.get(rnd.nextInt(users)), "읽기 게시글 " + i, "content " + i});
        jdbc.batchUpdate("insert into post(user_id, title, content, view_count, created_at) values (?,?,?, 0, now())", rows);
        List<Long> postIds = jdbc.queryForList("select post_id from post where post_id > ? order by post_id", Long.class, maxBefore);
        List<Object[]> st = new ArrayList<>();
        for (Long p : postIds) st.add(new Object[]{p, rnd.nextInt(10), rnd.nextInt(5)});
        jdbc.batchUpdate("insert into post_stats(post_id, like_count, comment_count) values (?,?,?)", st);
        firstPostId = postIds.get(0);
        lastPostId = postIds.get(postIds.size() - 1);
        hotPostId = postIds.get(postIds.size() / 2);

        List<Object[]> cm = new ArrayList<>();
        for (int i = 0; i < hotComments; i++) cm.add(new Object[]{hotPostId, ids.get(i % users), "댓글 " + i});
        jdbc.batchUpdate("insert into comment(post_id, user_id, content, created_at) values (?,?,?, now())", cm);
        jdbc.update("update post_stats set comment_count = ? where post_id = ?", hotComments, hotPostId);
    }

    /** 시드 게시글만 대상으로 첫 페이지가 되도록 하는 cursor */
    protected Long topCursor() { return lastPostId + 1; }
}
