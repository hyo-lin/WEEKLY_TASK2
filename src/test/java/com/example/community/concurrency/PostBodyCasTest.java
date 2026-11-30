package com.example.community.concurrency;

import com.example.community.global.cache.CacheKeys;
import com.example.community.global.cache.RedisCache;
import com.example.community.post.cache.PostBody;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/** 버전 키 + Lua CAS 의 단위 동작 (DB 없이 RedisCache 만 호출). */
class PostBodyCasTest extends ConcurrencyTestSupport {

    @Autowired RedisCache<PostBody> cache;
    @Autowired StringRedisTemplate redis;

    private static long seq = 8_000_000_000L + (System.nanoTime() % 1_000_000L) * 1000;

    private static synchronized Long newId() { return ++seq; }

    private PostBody body(Long id, String title) {
        return new PostBody(id, title, "본문", 1L, LocalDateTime.of(2026, 11, 30, 12, 0, 1, 123_456_000), List.of("https://x/a.png"));
    }

    @Test
    void versionKeyAbsentBehavesAsZero() {
        Long id = newId();
        String ver = CacheKeys.postVersion(id), key = CacheKeys.postBody(id);

        RedisCache.Versioned<PostBody> read = cache.getWithVersion(ver, key).orElseThrow();
        assertThat(read.version()).isEqualTo("0");   // 버전 키가 없으면 "0"
        assertThat(read.value()).isNull();           // miss

        assertThat(cache.putIfVersion(ver, key, "0", body(id, "첫 저장"))).isTrue();   // 없는 버전 = "0" 과 같다
        assertThat(redis.hasKey(ver)).isFalse();                                       // 저장이 버전 키를 만들지는 않는다
        assertThat(redis.getExpire(key)).isBetween(590L, 660L);                        // TTL 10분 + 지터

        RedisCache.Versioned<PostBody> hit = cache.getWithVersion(ver, key).orElseThrow();
        assertThat(hit.value().title()).isEqualTo("첫 저장");
        assertThat(hit.value().createdAt()).isEqualTo(LocalDateTime.of(2026, 11, 30, 12, 0, 1, 123_456_000));   // Lua 로 저장한 JSON 도 그대로 읽힌다
        assertThat(hit.value().imageUrls()).containsExactly("https://x/a.png");
    }

    @Test
    void storeIsRejectedWhenVersionChangedAfterRead() {
        Long id = newId();
        String ver = CacheKeys.postVersion(id), key = CacheKeys.postBody(id);

        // 독자: DB 를 읽기 전에 버전을 읽는다
        String readVersion = cache.getWithVersion(ver, key).orElseThrow().version();
        // 작성자: 수정 커밋 후 버전 증가 + 삭제
        cache.invalidate(ver, key);
        // 독자: 옛 본문을 저장하려 한다 → 거부
        assertThat(cache.putIfVersion(ver, key, readVersion, body(id, "옛 본문"))).isFalse();
        assertThat(redis.hasKey(key)).isFalse();

        // 새 버전을 읽은 독자는 저장할 수 있다
        String newVersion = cache.getWithVersion(ver, key).orElseThrow().version();
        assertThat(newVersion).isEqualTo("1");
        assertThat(cache.putIfVersion(ver, key, newVersion, body(id, "새 본문"))).isTrue();
        assertThat(cache.getWithVersion(ver, key).orElseThrow().value().title()).isEqualTo("새 본문");
    }

    @Test
    void invalidateBumpsVersionAndDeletesValueAtomically() {
        Long id = newId();
        String ver = CacheKeys.postVersion(id), key = CacheKeys.postBody(id);
        assertThat(cache.putIfVersion(ver, key, "0", body(id, "v0"))).isTrue();

        cache.invalidate(ver, key);                         // 버전 키가 없던 상태에서도 INCR 은 1 로 만든다
        assertThat(redis.opsForValue().get(ver)).isEqualTo("1");
        assertThat(redis.hasKey(key)).isFalse();
        assertThat(redis.getExpire(ver)).isEqualTo(-1L);    // 버전 키는 TTL 이 없다 (volatile-lru 대상이 아님)

        cache.invalidate(ver, key);                         // 값이 이미 없어도 버전은 오른다
        assertThat(redis.opsForValue().get(ver)).isEqualTo("2");
    }

    @Test
    void casRejectsEvenIfVersionKeyIsMissingButReaderSawNonZero() {
        // 독자가 "3" 을 읽었는데 그 사이 버전 키가 사라진 경우(예: Redis 재시작) → 현재 "0" 과 달라 저장하지 않는다
        Long id = newId();
        String ver = CacheKeys.postVersion(id), key = CacheKeys.postBody(id);
        assertThat(cache.putIfVersion(ver, key, "3", body(id, "x"))).isFalse();
        assertThat(redis.hasKey(key)).isFalse();
    }

    @Test
    void getWithVersionTreatsUnreadableValueAsMiss() {
        Long id = newId();
        String ver = CacheKeys.postVersion(id), key = CacheKeys.postBody(id);
        redis.opsForValue().set(key, "이건 JSON 이 아니다");

        Optional<RedisCache.Versioned<PostBody>> read = cache.getWithVersion(ver, key);
        assertThat(read).isPresent();
        assertThat(read.get().value()).isNull();                                      // miss 로 취급
        assertThat(cache.putIfVersion(ver, key, read.get().version(), body(id, "복구"))).isTrue();   // DB 값으로 덮어쓴다
        assertThat(cache.getWithVersion(ver, key).orElseThrow().value().title()).isEqualTo("복구");
    }
}
