package com.example.community.global.cache;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * 읽기 캐시 설정 (app.cache.*). enabled=false 면 캐시를 읽지도 쓰지도 지우지도 않고 기존 DB 경로만 탄다.
 * TTL 은 캐시 키에만 적용한다(조회수 버퍼 view:buffer 는 TTL 이 없다).
 * secondDeleteDelay: 무효화(커밋 후 삭제) 뒤에 같은 키를 한 번 더 지우는 지연. 0 이하면 두 번째 삭제를 하지 않는다.
 */
@ConfigurationProperties(prefix = "app.cache")
public record CacheProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("10m") Duration ttl,
        @DefaultValue("60s") Duration ttlJitter,
        @DefaultValue("300ms") Duration commandTimeout,
        @DefaultValue("1s") Duration secondDeleteDelay
) {
}
