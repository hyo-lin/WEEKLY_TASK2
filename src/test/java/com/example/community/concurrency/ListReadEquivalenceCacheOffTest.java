package com.example.community.concurrency;

import org.springframework.test.context.TestPropertySource;

/** 캐시를 끈 기존 경로에서도 목록·댓글 응답이 DB 기대값과 같은지 (ListReadEquivalenceTest 를 그대로 재사용). */
@TestPropertySource(properties = "app.cache.enabled=false")
class ListReadEquivalenceCacheOffTest extends ListReadEquivalenceTest {
}
