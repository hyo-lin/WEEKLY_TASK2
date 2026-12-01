package com.example.community.global.cache;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * 읽기 캐시 설정 (app.cache.*). enabled=false 면 캐시를 읽지도 쓰지도 지우지도 않고 기존 DB 경로만 탄다.
 * TTL 은 캐시 키에만 적용한다(조회수 버퍼 view:buffer 는 TTL 이 없다). version-ttl 은 버전 키(post:{id}:ver)의 TTL 이며 본문 최대 TTL 보다 커야 한다.
 */
@ConfigurationProperties(prefix = "app.cache")
public record CacheProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("10m") Duration ttl,
        @DefaultValue("60s") Duration ttlJitter,
        @DefaultValue("300ms") Duration commandTimeout,
        @DefaultValue("1h") Duration versionTtl
) {
    /**
     * 버전 키 TTL 은 본문이 가질 수 있는 최대 TTL(ttl + jitter)보다 커야 한다. 그래야 본문이 살아 있는 동안 버전 키가 먼저 사라지지 않는다.
     * 지키지 못하는 설정이면 애플리케이션이 뜨지 않는다.
     */
    public CacheProperties {
        Duration maxBodyTtl = ttl.plus(ttlJitter);
        if (versionTtl.compareTo(maxBodyTtl) <= 0) {
            throw new IllegalArgumentException("app.cache.version-ttl(" + versionTtl + ")은 본문 최대 TTL(ttl + jitter = " + maxBodyTtl + ")보다 커야 한다");
        }
    }
}
