package com.example.community.fault;

import com.example.community.global.config.RedisClientSettings;
import com.example.community.global.config.RedisConnectionProperties;
import com.example.community.global.config.RedisTransportProbe;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.resource.ClientResources;
import io.lettuce.core.resource.DnsResolvers;
import io.lettuce.core.resource.MappingSocketAddressResolver;
import io.lettuce.core.resource.SocketAddressResolver;
import io.lettuce.core.internal.HostAndPort;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * {@link RedisReconnectTest} 가 Linux 컨테이너 안에서 실행하는 프로브. 200ms 마다 GET who 를 보내고 결과를 한 줄씩 출력한다.
 * mode: legacy-default(수정 전 조회수 연결), legacy-cache(수정 전 캐시 연결), improved(수정 후, 운영 코드의 설정을 그대로 사용).
 */
public final class RedisProbe {

    static final Path TARGET_FILE = Path.of("/tmp/redis-ip");

    private static String currentTarget(String oldIp) {
        try {
            return Files.exists(TARGET_FILE) ? Files.readString(TARGET_FILE).strip() : oldIp;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static void main(String[] args) throws Exception {
        String mode = args[0], oldIp = args[1], host = "redis";
        RedisStandaloneConfiguration server = new RedisStandaloneConfiguration(host, 6379);
        // 운영의 Redis 주소(Service 이름 → ClusterIP)는 장애 중에도 항상 풀리고, 그 뒤의 대상만 바뀐다. 이를 흉내 내어
        // 논리 이름 "redis" 를 파일에 적힌 IP 로 바꿔 접속한다 (파일이 없으면 옛 IP). Docker DNS 는 컨테이너가 없으면 이름이 풀리지 않아 쓰지 않는다.
        SocketAddressResolver resolver = MappingSocketAddressResolver.create(DnsResolvers.JVM_DEFAULT,
                address -> HostAndPort.of(currentTarget(oldIp), address.getPort()));
        ClientResources legacy = ClientResources.builder().socketAddressResolver(resolver).build();
        RedisTransportProbe transport = new RedisTransportProbe();
        LettuceConnectionFactory factory = switch (mode) {
            // 수정 전의 new LettuceConnectionFactory(host, port) 와 같은 기본값
            case "legacy-default" -> new LettuceConnectionFactory(server,
                    LettuceClientConfiguration.builder().clientResources(legacy).build());
            case "legacy-cache" -> new LettuceConnectionFactory(server, LettuceClientConfiguration.builder()
                    .commandTimeout(Duration.ofMillis(300))
                    .clientResources(legacy)
                    .clientOptions(ClientOptions.builder()
                            .socketOptions(SocketOptions.builder().connectTimeout(Duration.ofMillis(300)).build())
                            .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                            .build())
                    .build());
            case "improved" -> {
                RedisConnectionProperties props = new Binder(new MapConfigurationPropertySource(Map.of()))
                        .bindOrCreate("app.redis", RedisConnectionProperties.class);
                yield new LettuceConnectionFactory(server, RedisClientSettings.clientConfiguration(
                        props.commandTimeout(), props.connectTimeout(), props,
                        RedisClientSettings.clientResources(props).socketAddressResolver(resolver).nettyCustomizer(transport).build()));
            }
            default -> throw new IllegalArgumentException(mode);
        };
        factory.afterPropertiesSet();
        factory.start();
        StringRedisTemplate redis = new StringRedisTemplate(factory);
        if (mode.equals("improved")) {
            redis.hasKey("who");   // 소켓을 만든 뒤에 읽는다
            System.out.println("transport " + transport.describe());
        }

        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        while (true) {
            pool.submit(() -> {
                try {
                    System.out.println("OK " + redis.opsForValue().get("who"));
                } catch (Exception e) {
                    System.out.println("ERR " + e.getClass().getSimpleName());
                }
            });
            Thread.sleep(200);
        }
    }
}
