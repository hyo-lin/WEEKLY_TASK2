package com.example.community.global.config;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.stereotype.Component;

/** 시작할 때 Redis 전송 방식을 INFO 한 줄로 남긴다. 배포 후 kubectl logs 로 확인한다 (#55). */
@Slf4j
@Component
@RequiredArgsConstructor
public class RedisTransportLogger implements ApplicationRunner {

    private final RedisConnectionFactory redisConnectionFactory;   // @Primary: 조회수 버퍼 연결
    private final RedisTransportProbe probe;

    @Override
    public void run(ApplicationArguments args) {
        String redis = "reachable";
        // 소켓이 만들어져야 값을 읽을 수 있어 한 번 접속한다. Redis 가 없어도 시작은 계속한다
        try (RedisConnection connection = redisConnectionFactory.getConnection()) {
            connection.ping();
        } catch (Exception e) {
            redis = "unreachable";
        }
        log.info("Redis transport: {} redis={}", probe.describe(), redis);
    }
}
