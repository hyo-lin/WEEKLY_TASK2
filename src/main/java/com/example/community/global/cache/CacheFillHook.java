package com.example.community.global.cache;

/**
 * 캐시를 채우는 경로에서 "DB 에서 읽은 뒤 ~ 캐시에 저장하기 전" 시점에 호출되는 훅. 운영에서는 아무 일도 하지 않는다(NoopCacheFillHook).
 * 채움 경쟁(수정 커밋과 채우기가 겹치는 경우)을 테스트에서 결정적으로 재현하기 위한 용도다.
 */
@FunctionalInterface
public interface CacheFillHook {

    void beforeStore(String cacheKey);
}
