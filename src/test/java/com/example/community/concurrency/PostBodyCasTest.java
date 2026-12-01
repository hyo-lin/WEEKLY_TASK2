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
import java.util.UUID;
import java.util.concurrent.*;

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
    void absentVersionKeyGetsNewTokenOnRead() {
        Long id = newId();
        String ver = CacheKeys.postVersion(id), key = CacheKeys.postBody(id);

        RedisCache.Versioned<PostBody> read = cache.getWithVersion(ver, key).orElseThrow();
        assertThat(UUID.fromString(read.version())).isNotNull();                  // 키가 없으면 읽을 때 새 토큰(UUID)을 만든다
        assertThat(redis.opsForValue().get(ver)).isEqualTo(read.version());       // 그 토큰이 버전 키로 저장됐다
        assertThat(redis.getExpire(ver)).isBetween(1L, 3600L);                    // 생성 시 TTL(version-ttl)
        assertThat(read.value()).isNull();                                        // miss

        assertThat(cache.putIfVersion(ver, key, read.version(), body(id, "첫 저장"))).isTrue();
        assertThat(redis.getExpire(key)).isBetween(590L, 660L);                   // TTL 10분 + 지터
        assertThat(redis.getExpire(ver)).isGreaterThanOrEqualTo(redis.getExpire(key));   // 저장 직후 버전 키 TTL ≥ 본문 TTL

        RedisCache.Versioned<PostBody> hit = cache.getWithVersion(ver, key).orElseThrow();
        assertThat(hit.version()).isEqualTo(read.version());                      // 토큰은 그대로
        assertThat(hit.value().title()).isEqualTo("첫 저장");
        assertThat(hit.value().createdAt()).isEqualTo(LocalDateTime.of(2026, 11, 30, 12, 0, 1, 123_456_000));   // Lua 로 저장한 JSON 도 그대로 읽힌다
        assertThat(hit.value().imageUrls()).containsExactly("https://x/a.png");
    }

    @Test
    void concurrentReadersOfAbsentKeyShareOneToken() throws Exception {
        Long id = newId();
        String ver = CacheKeys.postVersion(id), key = CacheKeys.postBody(id);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CyclicBarrier barrier = new CyclicBarrier(2);
        Callable<String> read = () -> {
            barrier.await(5, TimeUnit.SECONDS);
            return cache.getWithVersion(ver, key).orElseThrow().version();
        };
        Future<String> a = pool.submit(read), b = pool.submit(read);
        String ta = a.get(10, TimeUnit.SECONDS), tb = b.get(10, TimeUnit.SECONDS);
        pool.shutdown();

        assertThat(ta).isEqualTo(tb);                                             // 같은 토큰을 공유한다
        assertThat(redis.opsForValue().get(ver)).isEqualTo(ta);
    }

    @Test
    void storeIsRejectedWhenVersionChangedAfterRead() {
        Long id = newId();
        String ver = CacheKeys.postVersion(id), key = CacheKeys.postBody(id);

        // 독자: DB 를 읽기 전에 토큰을 받는다
        String readVersion = cache.getWithVersion(ver, key).orElseThrow().version();
        // 작성자: 수정 커밋 후 새 토큰 + 삭제
        cache.invalidate(ver, key);
        // 독자: 옛 본문을 저장하려 한다 → 거부
        assertThat(cache.putIfVersion(ver, key, readVersion, body(id, "옛 본문"))).isFalse();
        assertThat(redis.hasKey(key)).isFalse();

        // 새 토큰을 읽은 독자는 저장할 수 있다
        String newVersion = cache.getWithVersion(ver, key).orElseThrow().version();
        assertThat(newVersion).isNotEqualTo(readVersion);
        assertThat(cache.putIfVersion(ver, key, newVersion, body(id, "새 본문"))).isTrue();
        assertThat(cache.getWithVersion(ver, key).orElseThrow().value().title()).isEqualTo("새 본문");
    }

    @Test
    void invalidateReplacesTokenAndDeletesValueAtomically() {
        Long id = newId();
        String ver = CacheKeys.postVersion(id), key = CacheKeys.postBody(id);
        String first = cache.getWithVersion(ver, key).orElseThrow().version();
        assertThat(cache.putIfVersion(ver, key, first, body(id, "v0"))).isTrue();

        cache.invalidate(ver, key);
        String second = redis.opsForValue().get(ver);
        assertThat(second).isNotNull().isNotEqualTo(first);   // 새 토큰
        assertThat(redis.hasKey(key)).isFalse();
        assertThat(redis.getExpire(ver)).isBetween(3595L, 3600L);   // 새 토큰도 version-ttl(기본 1시간)

        cache.invalidate(ver, key);                           // 값이 이미 없어도 토큰은 바뀐다
        assertThat(redis.opsForValue().get(ver)).isNotEqualTo(second);

        redis.delete(ver);
        cache.invalidate(ver, key);                           // 버전 키가 없던 상태에서도 새 토큰을 만든다
        assertThat(redis.opsForValue().get(ver)).isNotNull();
    }

    @Test
    void casRejectsWhenVersionKeyIsMissing() {
        // 이전 규칙은 "없는 키 = 0" 이라 독자가 "0" 을 읽은 뒤 Redis 상태가 사라지면 옛 본문이 통과했다.
        // 새 규칙: 키가 없으면 어떤 토큰이든 무조건 거부한다.
        Long id = newId();
        String ver = CacheKeys.postVersion(id), key = CacheKeys.postBody(id);
        assertThat(cache.putIfVersion(ver, key, "0", body(id, "x"))).isFalse();
        assertThat(cache.putIfVersion(ver, key, "3", body(id, "x"))).isFalse();
        assertThat(redis.hasKey(key)).isFalse();

        // 토큰을 읽은 뒤 키가 사라진 경우(Redis 재시작)도 거부
        String token = cache.getWithVersion(ver, key).orElseThrow().version();
        redis.delete(ver);
        assertThat(cache.putIfVersion(ver, key, token, body(id, "x"))).isFalse();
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

    @Test
    void deleteVersionIfSameKeepsTokenChangedByAnotherRequest() {
        Long id = newId();
        String ver = CacheKeys.postVersion(id), key = CacheKeys.postBody(id);
        String mine = cache.getWithVersion(ver, key).orElseThrow().version();

        cache.invalidate(ver, key);                    // 다른 요청이 토큰을 바꿨다
        String theirs = redis.opsForValue().get(ver);
        cache.deleteVersionIfSame(ver, mine);
        assertThat(redis.opsForValue().get(ver)).isEqualTo(theirs);   // 다른 토큰은 지우지 않는다

        cache.deleteVersionIfSame(ver, theirs);        // 같은 토큰이면 지운다
        assertThat(redis.hasKey(ver)).isFalse();
        cache.deleteVersionIfSame(ver, theirs);        // 이미 없어도 무해
    }

    @Test
    void bodyLeftWithoutVersionKeyIsNotReturnedAndIsCleaned() {
        Long id = newId();
        String ver = CacheKeys.postVersion(id), key = CacheKeys.postBody(id);
        redis.opsForValue().set(key, "{\"postId\":" + id + "}");     // 버전 키 없이 남은 본문

        RedisCache.Versioned<PostBody> read = cache.getWithVersion(ver, key).orElseThrow();
        assertThat(read.value()).isNull();             // miss 로 처리
        assertThat(redis.hasKey(key)).isFalse();       // 같은 스크립트에서 정리
        assertThat(redis.hasKey(ver)).isTrue();
    }
}
