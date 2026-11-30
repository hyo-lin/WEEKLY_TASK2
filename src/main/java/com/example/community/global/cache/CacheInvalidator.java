package com.example.community.global.cache;

import com.example.community.post.cache.PostBody;
import com.example.community.user.cache.UserSummary;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.Instant;

/**
 * 캐시 무효화. 트랜잭션 안에서 호출하면 커밋 이후에 삭제한다(롤백되면 삭제하지 않는다).
 * 커밋 전에 지우면, 그 사이에 다른 요청이 아직 반영되지 않은 옛 값을 다시 캐시에 채울 수 있다.
 * 트랜잭션 밖에서 호출하면 바로 삭제한다. 삭제 실패는 RedisCache 가 로그만 남긴다.
 *
 * <p>지연 이중 삭제: 커밋 직후 삭제한 뒤, 같은 키를 app.cache.second-delete-delay(기본 1초) 뒤에 한 번 더 삭제한다.
 * "수정 커밋 순간에 다른 요청이 miss 상태로 옛 값을 읽어 캐시에 저장하는 중"이면 첫 삭제가 그 저장보다 먼저 끝나 옛 값이 남는데,
 * 두 번째 삭제가 그것을 지운다. 요청 스레드는 막지 않고 전용 스케줄러(스레드 1개)로 예약한다.
 * 한계: 채우기가 지연보다 오래 걸리면 못 막고, 예약 중 재시작하면 두 번째 삭제가 사라진다 — 마지막 안전장치는 TTL 이다.
 * 캐시가 꺼져 있으면(app.cache.enabled=false) 삭제도 예약도 하지 않는다.
 */
@Slf4j
@Component
public class CacheInvalidator {

    private final RedisCache<PostBody> postBodyCache;
    private final RedisCache<UserSummary> userSummaryCache;
    private final CacheProperties props;
    // 공용 taskScheduler(@Scheduled 조회수 동기화가 사용)와 분리한다. Redis 가 느려도 그쪽을 막지 않는다.
    private final ThreadPoolTaskScheduler scheduler;

    public CacheInvalidator(RedisCache<PostBody> postBodyCache, RedisCache<UserSummary> userSummaryCache, CacheProperties props) {
        this.postBodyCache = postBodyCache;
        this.userSummaryCache = userSummaryCache;
        this.props = props;
        this.scheduler = new ThreadPoolTaskScheduler();
        this.scheduler.setPoolSize(1);
        this.scheduler.setThreadNamePrefix("cache-evict-");
        this.scheduler.setDaemon(true);
        this.scheduler.setRemoveOnCancelPolicy(true);
        this.scheduler.initialize();
    }

    public void evictPostBody(Long postId) {
        String key = CacheKeys.postBody(postId);
        afterCommit(() -> deleteTwice(postBodyCache, key));
    }

    public void evictUserSummary(Long userId) {
        String key = CacheKeys.userSummary(userId);
        afterCommit(() -> deleteTwice(userSummaryCache, key));
    }

    /** 아직 실행되지 않은 두 번째 삭제 개수 (테스트·관찰용). */
    public int pendingSecondDeletes() {
        return scheduler.getScheduledThreadPoolExecutor().getQueue().size();
    }

    @PreDestroy
    void shutdown() {
        scheduler.shutdown();   // 남은 예약은 버려진다 — TTL 이 만료시킨다
    }

    private <T> void deleteTwice(RedisCache<T> cache, String key) {
        if (!cache.enabled()) return;
        cache.evict(key);
        Duration delay = props.secondDeleteDelay();
        if (delay == null || delay.isZero() || delay.isNegative()) return;
        try {
            scheduler.schedule(() -> cache.evict(key), Instant.now().plus(delay));
        } catch (RuntimeException e) {
            log.warn("[cache] 두 번째 삭제 예약 실패(TTL 로 만료됨) key={} cause={}", key, e.toString());
        }
    }

    private void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }
}
