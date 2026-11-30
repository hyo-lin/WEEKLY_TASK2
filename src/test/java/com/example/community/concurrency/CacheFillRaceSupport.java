package com.example.community.concurrency;

import com.example.community.global.cache.CacheFillHook;
import com.example.community.post.dto.request.PostCreateRequest;
import com.example.community.post.dto.request.PostUpdateRequest;
import com.example.community.post.service.PostService;
import com.example.community.user.dto.request.UpdateUserRequest;
import com.example.community.user.service.UserService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 캐시 채움 경쟁 재현 도구. 채우기 경로("DB 조회 후 ~ 캐시 저장 전")에서 한 스레드를 멈춰 두고,
 * 그 사이에 수정 커밋(+즉시 삭제)을 실행한 뒤 채우기를 이어 가게 해 옛 값이 캐시에 들어가는 상황을 만든다.
 */
abstract class CacheFillRaceSupport extends ConcurrencyTestSupport {

    /** 지정한 키를 채우는 첫 스레드를 멈춘다. */
    static class RaceHook implements CacheFillHook {
        private final AtomicReference<String> armed = new AtomicReference<>();
        private volatile CountDownLatch reached = new CountDownLatch(1);
        private volatile CountDownLatch proceed = new CountDownLatch(1);

        void arm(String key) {
            reached = new CountDownLatch(1);
            proceed = new CountDownLatch(1);
            armed.set(key);
        }

        void awaitReached() throws InterruptedException {
            if (!reached.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("채우기 경로에 도달하지 못했다");
        }

        void release() { proceed.countDown(); }

        @Override
        public void beforeStore(String cacheKey) {
            String key = armed.get();
            if (cacheKey.equals(key) && armed.compareAndSet(key, null)) {   // 문자열은 equals 로 비교하고, 첫 스레드만 멈춘다
                reached.countDown();
                try {
                    proceed.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    @TestConfiguration
    static class HookConfig {
        @Bean
        @Primary
        RaceHook raceHook() { return new RaceHook(); }
    }

    @Autowired protected RaceHook hook;
    @Autowired protected PostService postService;
    @Autowired protected UserService userService;
    @Autowired protected StringRedisTemplate redis;

    protected Long author, viewer, postId;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    protected static String bodyKey(Long id) { return "post:" + id + ":body"; }
    protected static String userKey(Long id) { return "user:" + id + ":summary"; }

    protected void givenPost(String title) {
        List<Long> users = createUsers(2);
        author = users.get(0);
        viewer = users.get(1);
        PostCreateRequest c = new PostCreateRequest();
        ReflectionTestUtils.setField(c, "title", title);
        ReflectionTestUtils.setField(c, "content", "본문");
        postId = postService.createPost(author, c).getPostId();   // 생성은 캐시를 채우지 않는다
    }

    protected void updateTitle(String title) {
        PostUpdateRequest u = new PostUpdateRequest();
        ReflectionTestUtils.setField(u, "title", title);
        ReflectionTestUtils.setField(u, "content", "수정된 본문");
        postService.updatePost(postId, author, u);
    }

    protected static String uniqueNick() { return "r" + (System.nanoTime() % 1_000_000_000L); }

    protected void changeNickname(String nickname) {
        UpdateUserRequest r = new UpdateUserRequest();
        ReflectionTestUtils.setField(r, "nickname", nickname);
        userService.updateUser(author, r);
    }

    /** key 를 채우는 요청(상세 조회)을 다른 스레드에서 시작하고, 저장 직전에 멈출 때까지 기다린다. */
    protected Future<?> startFillAndPause(String key) throws InterruptedException {
        hook.arm(key);
        Future<?> fill = executor.submit(() -> postService.getPost(viewer, postId));
        hook.awaitReached();
        return fill;
    }

    protected void resume(Future<?> fill) throws Exception {
        hook.release();
        fill.get(10, TimeUnit.SECONDS);
    }
}
