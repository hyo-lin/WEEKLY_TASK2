package com.example.community.postview.buffer;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 조회수 버퍼 (Redis hash). 조회 요청 경로의 호출(get, getAll, increment)은 Redis 가 실패해도 예외를 던지지 않는다 (#55).
 * 읽기 실패는 버퍼 0(DB 에 반영된 조회수만 표시), 증가 실패는 그 조회수를 잃는다. 실패 횟수는 app.viewcount.redis.errors{operation} 로 남긴다.
 * 스케줄러가 쓰는 drainAll·isEmpty 는 예외를 그대로 던진다 (다음 주기에 다시 시도).
 */
@Slf4j
@Component
public class ViewCountBuffer {

    private static final String BUFFER_KEY = "view:buffer";
    private static final String ERROR_METRIC = "app.viewcount.redis.errors";
    private final StringRedisTemplate redisTemplate;
    private final Counter getErrors;
    private final Counter getAllErrors;
    private final Counter incrementErrors;

    public ViewCountBuffer(StringRedisTemplate redisTemplate, MeterRegistry meters) {
        this.redisTemplate = redisTemplate;
        // 장애 전에도 0 으로 노출되도록 미리 등록한다
        this.getErrors = meters.counter(ERROR_METRIC, "operation", "get");
        this.getAllErrors = meters.counter(ERROR_METRIC, "operation", "get_all");
        this.incrementErrors = meters.counter(ERROR_METRIC, "operation", "increment");
    }

    public void increment(Long postId) {
        try {
            redisTemplate.opsForHash().increment(BUFFER_KEY, postId.toString(), 1);
        } catch (DataAccessException e) {
            // 타임아웃이면 서버에는 반영됐을 수도 있다. 다시 보내지 않는다(중복 증가 방지).
            failed(incrementErrors, "increment", e);
        }
    }

    public int get(Long postId) {
        try {
            Object value = redisTemplate.opsForHash().get(BUFFER_KEY, postId.toString());
            return value != null ? Integer.parseInt((String) value) : 0;
        } catch (DataAccessException e) {
            failed(getErrors, "get", e);
            return 0;
        }
    }

    /** 여러 글의 버퍼 값을 HMGET 한 번으로 읽는다. 값이 없거나 읽기에 실패한 글은 Map 에 없다. */
    public Map<Long, Integer> getAll(Collection<Long> postIds) {
        if (postIds.isEmpty()) {
            return Map.of();
        }
        List<Long> ids = List.copyOf(postIds);
        try {
            List<Object> values = redisTemplate.opsForHash()
                    .multiGet(BUFFER_KEY, ids.stream().<Object>map(String::valueOf).toList());
            Map<Long, Integer> found = new HashMap<>();
            for (int i = 0; i < ids.size(); i++) {
                if (values.get(i) != null) {
                    found.put(ids.get(i), Integer.parseInt((String) values.get(i)));
                }
            }
            return found;
        } catch (DataAccessException e) {
            failed(getAllErrors, "get_all", e);
            return Map.of();
        }
    }

    private void failed(Counter counter, String operation, DataAccessException e) {
        counter.increment();
        log.warn("[viewcount] Redis {} 실패, 조회는 계속 진행 cause={}", operation, e.toString());
    }

    public Map<Long, Integer> drainAll() {
        String processingKey = BUFFER_KEY + ":processing:" + System.currentTimeMillis();

        Boolean renamed = redisTemplate.renameIfAbsent(BUFFER_KEY, processingKey);
        if (!Boolean.TRUE.equals(renamed)) {
            return Map.of();
        }

        Map<Object, Object> entries = redisTemplate.opsForHash().entries(processingKey);

        Map<Long, Integer> snapshot = new HashMap<>();
        entries.forEach((postId, count) ->
                snapshot.put(Long.valueOf((String) postId), Integer.valueOf((String) count))
        );

        redisTemplate.delete(processingKey);
        return snapshot;
    }

    public boolean isEmpty() {
        Long size = redisTemplate.opsForHash().size(BUFFER_KEY);
        return size == null || size == 0;
    }
}