package com.example.community.fault;

import com.example.community.global.jwt.JwtProvider;
import com.example.community.post.dto.request.PostCreateRequest;
import com.example.community.post.service.PostService;
import com.example.community.user.model.User;
import com.example.community.user.repository.UserRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

/**
 * Redis 장애 시 상세·목록 조회를 HTTP 로 확인한다 (#55). Redis 를 일시정지(pause: TCP 는 살아 있는데 응답이 없음)하고, 이어서 중지한다.
 * 컨테이너를 멈추므로 다른 통합 테스트와 컨테이너·컨텍스트를 공유하지 않는다. ./gradlew faultTest 로 실행.
 */
@Tag("fault")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@DirtiesContext
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class RedisFaultTest {

    static final GenericContainer<?> MYSQL = new GenericContainer<>("mysql:8.4")
            .withEnv("MYSQL_ROOT_PASSWORD", "test")
            .withEnv("MYSQL_DATABASE", "community")
            .withExposedPorts(3306)
            .waitingFor(Wait.forLogMessage(".*ready for connections.*port: 3306.*\\s", 1)
                    .withStartupTimeout(Duration.ofMinutes(3)));
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7").withExposedPorts(6379);

    static {
        MYSQL.start();
        REDIS.start();
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", () -> "jdbc:mysql://" + MYSQL.getHost() + ":" + MYSQL.getMappedPort(3306)
                + "/community?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC");
        r.add("spring.datasource.username", () -> "root");
        r.add("spring.datasource.password", () -> "test");
        int port = REDIS.getMappedPort(6379);   // 중지한 뒤에는 조회할 수 없으므로 미리 읽는다
        r.add("spring.data.redis.host", REDIS::getHost);
        r.add("spring.data.redis.port", () -> port);
        r.add("scheduler.sync.fixed-delay", () -> "86400000");
    }

    static final int POSTS = 10;
    static final HttpClient HTTP = HttpClient.newHttpClient();
    static Long userId, postId;

    @Autowired PostService postService;
    @Autowired UserRepository userRepository;
    @Autowired JwtProvider jwtProvider;
    @Autowired MeterRegistry meters;
    @Autowired Environment env;

    record Result(int status, long ms) {
    }

    @Test
    @Order(1)
    void detailAndListAnswerWhileRedisIsPaused() throws Exception {
        seed();
        assertThat(get("/posts/" + postId).status()).isEqualTo(200);
        assertThat(get("/posts?size=" + POSTS).status()).isEqualTo(200);
        double before = errorCount();

        REDIS.getDockerClient().pauseContainerCmd(REDIS.getContainerId()).exec();
        Result detail1, detail2, list;
        try {
            detail1 = get("/posts/" + postId);
            detail2 = get("/posts/" + postId);
            list = get("/posts?size=" + POSTS);
        } finally {
            REDIS.getDockerClient().unpauseContainerCmd(REDIS.getContainerId()).exec();
        }
        System.out.println("[FAULT] pause detail1=" + detail1 + " detail2=" + detail2 + " list(" + POSTS + ")=" + list
                + " viewCountRedisErrors=" + (errorCount() - before));
        assertSoftly(s -> {
            s.assertThat(detail1.status()).isEqualTo(200);
            s.assertThat(detail2.status()).isEqualTo(200);
            s.assertThat(list.status()).isEqualTo(200);
            // 캐시 호출(300ms x 최대 3) + 조회수 get·increment(500ms x 2) = 약 1.9s. 측정 스크립트의 3s 타임아웃 안이어야 한다
            s.assertThat(detail1.ms()).isLessThan(3_000);
            s.assertThat(detail2.ms()).isLessThan(3_000);
            s.assertThat(list.ms()).as("글마다 조회수를 따로 읽지 않는다").isLessThan(3_000);
            s.assertThat(errorCount() - before).isGreaterThanOrEqualTo(5);   // 상세 2회 x (get + increment) + 목록 1회
        });
    }

    @Test
    @Order(2)
    void detailAndListSucceedWhileRedisIsStopped() throws Exception {
        seed();
        assertThat(get("/posts/" + postId).status()).isEqualTo(200);
        double before = errorCount();

        REDIS.getDockerClient().stopContainerCmd(REDIS.getContainerId()).exec();
        Thread.sleep(1_000);
        Result detail = get("/posts/" + postId);
        Result list = get("/posts?size=" + POSTS);
        System.out.println("[FAULT] stop detail=" + detail + " list(" + POSTS + ")=" + list
                + " viewCountRedisErrors=" + (errorCount() - before));
        assertSoftly(s -> {
            s.assertThat(detail.status()).isEqualTo(200);
            s.assertThat(list.status()).isEqualTo(200);
            s.assertThat(detail.ms()).isLessThan(3_000);
            s.assertThat(list.ms()).isLessThan(3_000);
            s.assertThat(errorCount() - before).isGreaterThanOrEqualTo(3);
        });
    }

    private void seed() {
        if (postId != null) return;
        userId = userRepository.save(User.create("fault@t.com", "pw", "fault")).getId();
        for (int i = 0; i < POSTS; i++) {
            PostCreateRequest c = new PostCreateRequest();
            ReflectionTestUtils.setField(c, "title", "장애 " + i);
            ReflectionTestUtils.setField(c, "content", "본문");
            postId = postService.createPost(userId, c).getPostId();
        }
    }

    private double errorCount() {
        return meters.find("app.viewcount.redis.errors").counters().stream().mapToDouble(Counter::count).sum();
    }

    private Result get(String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + env.getProperty("local.server.port") + path))
                .header("Authorization", "Bearer " + jwtProvider.createAccessToken(userId))
                .timeout(Duration.ofSeconds(150))   // 수정 전 수치를 재기 위해 길게 둔다
                .build();
        long start = System.nanoTime();
        int status = HTTP.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        return new Result(status, (System.nanoTime() - start) / 1_000_000);
    }
}
