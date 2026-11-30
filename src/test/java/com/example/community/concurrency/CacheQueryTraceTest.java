package com.example.community.concurrency;

import com.example.community.post.dto.request.PostCreateRequest;
import com.example.community.post.service.PostService;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.*;

/**
 * 상세 조회 1건이 MySQL 에 보내는 문장을 전부 기록한다 (MySQL general_log 테이블). 트랜잭션 시작·종료(SET autocommit, commit 등)도
 * 서버 왕복이므로 같이 보여 준다. 캐시 on/off 는 APP_CACHE_ENABLED 로 정한다.
 */
@Tag("benchmark")
class CacheQueryTraceTest extends ConcurrencyTestSupport {

    @Autowired PostService postService;
    @Autowired StringRedisTemplate redis;

    private List<String> trace(Runnable request) {
        jdbc.execute("SET GLOBAL log_output='TABLE'");
        jdbc.execute("TRUNCATE TABLE mysql.general_log");
        jdbc.execute("SET GLOBAL general_log=1");
        try {
            request.run();
        } finally {
            jdbc.execute("SET GLOBAL general_log=0");
        }
        List<String> rows = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList(
                "select command_type, cast(argument as char) as argument from mysql.general_log order by event_time, thread_id")) {
            String sql = String.valueOf(r.get("argument")).replaceAll("\\s+", " ").trim();
            if (sql.contains("general_log") || sql.isEmpty()) continue;
            rows.add(r.get("command_type") + " | " + (sql.length() > 260 ? sql.substring(0, 260) + "…" : sql));
        }
        return rows;
    }

    private void print(String title, List<String> rows) {
        System.out.println("[TRACE] === " + title + " (" + rows.size() + " statements)");
        int n = 0;
        for (String r : rows) System.out.println("[TRACE] " + (++n) + ". " + r);
    }

    @Test
    void detailTrace() {
        String mode = Optional.ofNullable(System.getenv("APP_CACHE_ENABLED")).orElse("true");
        List<Long> users = createUsers(2);
        PostCreateRequest c = new PostCreateRequest();
        ReflectionTestUtils.setField(c, "title", "trace");
        ReflectionTestUtils.setField(c, "content", "본문");
        Long postId = postService.createPost(users.get(0), c).getPostId();
        for (int i = 0; i < 20; i++) postService.getPost(users.get(1), postId);   // 클래스 로딩·풀 워밍업

        for (String pattern : List.of("post:*", "user:*")) {
            Set<String> keys = redis.keys(pattern);
            if (keys != null && !keys.isEmpty()) redis.delete(keys);
        }
        print("detail cold, cache=" + mode, trace(() -> postService.getPost(users.get(1), postId)));
        print("detail warm, cache=" + mode, trace(() -> postService.getPost(users.get(1), postId)));
    }
}
