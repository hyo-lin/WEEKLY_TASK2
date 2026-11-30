package com.example.community.global.cache;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.RedisStringCommands.SetOption;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.types.Expiration;
import org.springframework.data.redis.serializer.RedisSerializer;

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

    public RedisCache(String name, RedisTemplate<String, T> template, CacheProperties props, MeterRegistry meters) {
        this.name = name;
        this.template = template;
        this.props = props;
        this.meters = meters;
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
