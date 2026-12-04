package com.example.community.global.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * Redis 연결의 장애 감지·복구 설정 (app.redis.*, #55). 근거는 docs/portfolio/09-node-failure-experiment.md.
 *
 * @param commandTimeout    조회수 버퍼 연결의 명령 타임아웃 (캐시 연결은 app.cache.command-timeout)
 * @param connectTimeout    조회수 버퍼 연결의 TCP 연결 타임아웃
 * @param keepAliveIdle     유휴 연결에 첫 keepalive 를 보내기까지의 시간
 * @param keepAliveInterval keepalive 재전송 간격
 * @param keepAliveCount    응답 없는 keepalive 를 몇 번까지 허용할지
 * @param tcpUserTimeout    보낸 데이터가 이 시간 동안 ACK 되지 않으면 커널이 연결을 끊는다 (Linux epoll 에서만 적용)
 * @param reconnectMaxDelay 재연결 지수 백오프의 상한 (Lettuce 기본 30s)
 */
@ConfigurationProperties(prefix = "app.redis")
public record RedisConnectionProperties(
        @DefaultValue("500ms") Duration commandTimeout,
        @DefaultValue("500ms") Duration connectTimeout,
        @DefaultValue("5s") Duration keepAliveIdle,
        @DefaultValue("1s") Duration keepAliveInterval,
        @DefaultValue("3") int keepAliveCount,
        @DefaultValue("5s") Duration tcpUserTimeout,
        @DefaultValue("2s") Duration reconnectMaxDelay
) {
}
