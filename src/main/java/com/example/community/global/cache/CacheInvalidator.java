package com.example.community.global.cache;

import com.example.community.post.cache.PostBody;
import com.example.community.user.cache.UserSummary;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 캐시 무효화. 트랜잭션 안에서 호출하면 커밋 이후에 실행한다(롤백되면 실행하지 않는다).
 * 커밋 전에 지우면, 그 사이에 다른 요청이 아직 반영되지 않은 옛 값을 다시 캐시에 채울 수 있다.
 * 트랜잭션 밖에서 호출하면 바로 실행한다. 실패는 RedisCache 가 로그만 남기고 값은 TTL 에 만료된다.
 *
 * <ul>
 *   <li>게시글 본문: 버전 키를 INCR 하고 값을 DEL 한다 (Lua 한 스크립트, 원자적). 버전이 올라가므로, 무효화 전에 옛 본문을 읽은 독자가
 *       나중에 캐시에 저장하려 해도 CAS 에서 거부된다 (채움 경쟁 방지).</li>
 *   <li>작성자 요약: DEL 만 한다 (TTL 이 안전장치. 버전 방식은 적용 범위 밖).</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
public class CacheInvalidator {

    private final RedisCache<PostBody> postBodyCache;
    private final RedisCache<UserSummary> userSummaryCache;

    public void evictPostBody(Long postId) {
        afterCommit(() -> postBodyCache.invalidate(CacheKeys.postVersion(postId), CacheKeys.postBody(postId)));
    }

    public void evictUserSummary(Long userId) {
        afterCommit(() -> userSummaryCache.evict(CacheKeys.userSummary(userId)));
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
