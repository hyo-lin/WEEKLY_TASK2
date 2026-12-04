package com.example.community.global.config;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.TimeoutOptions;
import io.lettuce.core.resource.ClientResources;
import io.lettuce.core.resource.Delay;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/** 조회수 버퍼 연결과 캐시 연결이 함께 쓰는 Lettuce 설정. 타임아웃 값만 연결마다 다르다. */
public final class RedisClientSettings {

    private RedisClientSettings() {
    }

    /** 재연결 간격 상한을 낮춘다. 기본값(최대 30s)이면 Redis 가 돌아온 뒤에도 최대 30s 동안 연결을 시도하지 않는다. */
    public static ClientResources.Builder clientResources(RedisConnectionProperties props) {
        return ClientResources.builder()
                .reconnectDelay(Delay.exponential(Duration.ofMillis(100), props.reconnectMaxDelay(), 2, TimeUnit.MILLISECONDS));
    }

    public static LettuceClientConfiguration clientConfiguration(Duration commandTimeout, Duration connectTimeout,
                                                                 RedisConnectionProperties props, ClientResources resources) {
        SocketOptions socket = SocketOptions.builder()
                .connectTimeout(connectTimeout)
                // 유휴 연결에서 상대가 사라진 것을 감지 (idle + interval x count)
                .keepAlive(SocketOptions.KeepAliveOptions.builder()
                        .enable()
                        .idle(props.keepAliveIdle())
                        .interval(props.keepAliveInterval())
                        .count(props.keepAliveCount())
                        .build())
                // 명령을 보내는 중인 연결은 keepalive 가 동작하지 않으므로, ACK 없는 시간을 제한한다
                .tcpUserTimeout(SocketOptions.TcpUserTimeoutOptions.builder()
                        .enable()
                        .tcpUserTimeout(props.tcpUserTimeout())
                        .build())
                .build();
        ClientOptions options = ClientOptions.builder()
                .socketOptions(socket)
                // 끊긴 동안 명령을 큐에 쌓지 않고 즉시 실패시킨다
                .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                // 타임아웃된 명령을 만료시켜, 재연결 뒤에 뒤늦게 다시 전송되지 않게 한다
                .timeoutOptions(TimeoutOptions.enabled())
                .build();
        return LettuceClientConfiguration.builder()
                .commandTimeout(commandTimeout)
                .clientOptions(options)
                .clientResources(resources)
                .build();
    }
}
