package com.example.community.global.config;

import io.lettuce.core.resource.ClientResources;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

@Configuration
public class RedisConfig {

    @Value("${spring.data.redis.host}")
    private String host;

    @Value("${spring.data.redis.port}")
    private int port;

    /** 두 연결이 공유하는 Lettuce 자원 (이벤트 루프, 재연결 간격). */
    @Bean(destroyMethod = "shutdown")
    public ClientResources lettuceClientResources(RedisConnectionProperties props, RedisTransportProbe redisTransportProbe) {
        return RedisClientSettings.clientResources(props).nettyCustomizer(redisTransportProbe).build();
    }

    @Bean
    public static RedisTransportProbe redisTransportProbe() {
        return new RedisTransportProbe();
    }

    // 캐시 전용 연결(CacheConfig)이 추가되어 기본 연결(조회수 버퍼)을 Primary 로 지정한다.
    @Primary
    @Bean
    public RedisConnectionFactory redisConnectionFactory(RedisConnectionProperties props, ClientResources lettuceClientResources) {
        return new LettuceConnectionFactory(new RedisStandaloneConfiguration(host, port),
                RedisClientSettings.clientConfiguration(props.commandTimeout(), props.connectTimeout(), props, lettuceClientResources));
    }

    @Bean
    public StringRedisTemplate stringRedisTemplate(RedisConnectionFactory connectionFactory) {
        return new StringRedisTemplate(connectionFactory);
    }
}