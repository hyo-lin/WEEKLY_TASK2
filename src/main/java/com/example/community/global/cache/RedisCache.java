package com.example.community.global.cache;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.RedisStringCommands.SetOption;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.types.Expiration;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.data.redis.serializer.StringRedisSerializer;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 장애에 안전한 Cache-Aside 저장소. 읽기·쓰기·삭제가 실패해도 예외를 던지지 않고 로그만 남긴 뒤
 * 호출한 쪽이 DB 경로로 계속 진행하게 한다(읽기 실패는 miss 로 취급). 적중률은 app.cache.requests{cache,result} 카운터로 남긴다.
 */
@Slf4j
public class RedisCache<T> {

    private final String name;
    private final RedisTemplate<String, T> template;
    private final CacheProperties props;
    private final MeterRegistry meters;
    private final RedisScript<Long> casSetScript;
    private final RedisScript<Long> bumpVersionScript;

    public RedisCache(String name, RedisTemplate<String, T> template, CacheProperties props, MeterRegistry meters,
                      RedisScript<Long> casSetScript, RedisScript<Long> bumpVersionScript) {
        this.name = name;
        this.template = template;
        this.props = props;
        this.meters = meters;
        this.casSetScript = casSetScript;
        this.bumpVersionScript = bumpVersionScript;
    }

    /** 버전 키와 값 키를 한 번에(MGET) 읽은 결과. 버전 키가 없으면 "0", 값이 없으면 value 는 null(miss). */
    public record Versioned<V>(String version, V value) {
    }

    /**
     * 버전 키와 값 키를 한 번의 MGET 으로 읽는다. <b>채움 경쟁을 막으려면 DB 를 읽기 전에 호출해야 한다.</b>
     * 읽은 버전은 이후 {@link #putIfVersion} 의 기준이 된다. Redis 오류면 빈 Optional — 호출한 쪽은 캐시를 건너뛰고 DB 결과만 쓴다.
     */
    @SuppressWarnings("unchecked")
    public Optional<Versioned<T>> getWithVersion(String versionKey, String key) {
        if (!enabled()) return Optional.empty();
        try {
            RedisSerializer<String> keySerializer = (RedisSerializer<String>) template.getKeySerializer();
            RedisSerializer<T> valueSerializer = (RedisSerializer<T>) template.getValueSerializer();
            List<byte[]> raw = template.execute((RedisCallback<List<byte[]>>) connection ->
                    connection.stringCommands().mGet(keySerializer.serialize(versionKey), keySerializer.serialize(key)));
            String version = raw == null || raw.get(0) == null ? "0" : new String(raw.get(0), StandardCharsets.UTF_8);
            T value = null;
            if (raw != null && raw.get(1) != null) {
                try {
                    value = valueSerializer.deserialize(raw.get(1));
                } catch (Exception e) {
                    // 읽을 수 없는 값은 miss 로 보고 DB 값으로 덮어쓴다 (영원히 건너뛰지 않도록)
                    count("error", 1);
                    log.warn("[cache:{}] 값 역직렬화 실패, miss 로 처리 key={} cause={}", name, key, e.toString());
                }
            }
            count(value == null ? "miss" : "hit", 1);
            return Optional.of(new Versioned<>(version, value));
        } catch (Exception e) {
            count("error", 1);
            log.warn("[cache:{}] 버전·값 읽기 실패, 캐시를 건너뛰고 DB 로 대체 key={} cause={}", name, key, e.toString());
            return Optional.empty();
        }
    }

    /**
     * 비교 후 저장(CAS, Lua). 현재 버전이 expectedVersion 과 같을 때만 TTL+지터로 저장한다.
     * 다르면(그 사이 작성자가 수정·무효화함) 저장하지 않고 false. Redis 오류도 false(로그만).
     * 다른 키·다른 캐시에도 쓸 수 있도록 키를 인자로 받는다.
     */
    @SuppressWarnings("unchecked")
    public boolean putIfVersion(String versionKey, String key, String expectedVersion, T value) {
        if (!enabled()) return false;
        try {
            RedisSerializer<T> valueSerializer = (RedisSerializer<T>) template.getValueSerializer();
            String json = new String(valueSerializer.serialize(value), StandardCharsets.UTF_8);
            long ttlSeconds = Math.max(1, ttlWithJitter().toSeconds());
            Long result = template.execute(casSetScript, StringRedisSerializer.UTF_8, null,
                    List.of(versionKey, key), expectedVersion, json, String.valueOf(ttlSeconds));
            boolean stored = result != null && result == 1L;
            if (!stored) {
                count("cas_rejected", 1);   // 옛 값을 읽은 독자의 저장을 막았다
            }
            return stored;
        } catch (Exception e) {
            log.warn("[cache:{}] CAS 저장 실패(캐시 건너뜀) key={} cause={}", name, key, e.toString());
            return false;
        }
    }

    /** 버전을 올리고 값을 지운다 (INCR + DEL 을 Lua 한 스크립트로 원자 실행). 실패하면 로그만 — 값은 TTL 에 만료된다. */
    public void invalidate(String versionKey, String key) {
        if (!enabled()) return;
        try {
            template.execute(bumpVersionScript, StringRedisSerializer.UTF_8, null, List.of(versionKey, key));
        } catch (Exception e) {
            log.warn("[cache:{}] 무효화(버전 증가+삭제) 실패, TTL 로 만료됨 key={} cause={}", name, key, e.toString());
        }
    }

    public boolean enabled() {
        return props.enabled();
    }

    public Optional<T> get(String key) {
        if (!enabled()) return Optional.empty();
        try {
            T value = template.opsForValue().get(key);
            count(value == null ? "miss" : "hit", 1);
            return Optional.ofNullable(value);
        } catch (Exception e) {
            count("error", 1);
            log.warn("[cache:{}] 읽기 실패, DB 로 대체 key={} cause={}", name, key, e.toString());
            return Optional.empty();
        }
    }

    /** 있는 키만 담아 돌려준다. 실패하면 빈 Map (전부 miss 로 취급). */
    public Map<String, T> multiGet(List<String> keys) {
        Map<String, T> found = new HashMap<>();
        if (!enabled() || keys.isEmpty()) return found;
        try {
            List<T> values = template.opsForValue().multiGet(keys);
            for (int i = 0; i < keys.size(); i++) {
                T v = values == null ? null : values.get(i);
                if (v != null) found.put(keys.get(i), v);
            }
            count("hit", found.size());
            count("miss", keys.size() - found.size());
        } catch (Exception e) {
            found.clear();
            count("error", keys.size());
            log.warn("[cache:{}] 일괄 읽기 실패, DB 로 대체 keys={} cause={}", name, keys.size(), e.toString());
        }
        return found;
    }

    public void put(String key, T value) {
        if (!enabled()) return;
        try {
            template.opsForValue().set(key, value, ttlWithJitter());
        } catch (Exception e) {
            log.warn("[cache:{}] 쓰기 실패 key={} cause={}", name, key, e.toString());
        }
    }

    /** 여러 키를 한 번의 왕복(파이프라인)으로 쓴다. 키마다 TTL+지터를 따로 준다. */
    @SuppressWarnings("unchecked")
    public void putAll(Map<String, T> entries) {
        if (!enabled() || entries.isEmpty()) return;
        if (entries.size() == 1) {   // 파이프라인은 전용 연결을 쓰므로 1건이면 단건 쓰기가 더 빠르다
            entries.forEach(this::put);
            return;
        }
        try {
            RedisSerializer<String> keySerializer = (RedisSerializer<String>) template.getKeySerializer();
            RedisSerializer<T> valueSerializer = (RedisSerializer<T>) template.getValueSerializer();
            template.executePipelined((RedisCallback<Object>) connection -> {
                entries.forEach((key, value) -> connection.stringCommands().set(
                        keySerializer.serialize(key), valueSerializer.serialize(value),
                        Expiration.from(ttlWithJitter()), SetOption.UPSERT));
                return null;
            });
        } catch (Exception e) {
            log.warn("[cache:{}] 일괄 쓰기 실패 keys={} cause={}", name, entries.size(), e.toString());
        }
    }

    public void evict(String key) {
        if (!enabled()) return;
        try {
            template.delete(key);
        } catch (Exception e) {
            // 삭제 실패 시 TTL 이 지나야 사라진다. 게시글 삭제는 상세 조회에서 DB 로 삭제 여부를 다시 확인하므로 노출되지 않는다.
            log.warn("[cache:{}] 삭제 실패(TTL 로 만료됨) key={} cause={}", name, key, e.toString());
        }
    }

    /** TTL + 0~jitter 의 무작위 값. 같은 시각에 채워진 키들이 한꺼번에 만료되는 것을 피한다. */
    private Duration ttlWithJitter() {
        long jitterMs = props.ttlJitter().toMillis();
        long extra = jitterMs <= 0 ? 0 : ThreadLocalRandom.current().nextLong(jitterMs + 1);
        return props.ttl().plusMillis(extra);
    }

    private void count(String result, int n) {
        if (n > 0) meters.counter("app.cache.requests", "cache", name, "result", result).increment(n);
    }
}
