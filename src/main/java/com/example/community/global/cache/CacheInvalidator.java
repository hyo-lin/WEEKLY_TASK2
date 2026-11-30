package com.example.community.global.cache;

import com.example.community.post.cache.PostBody;
import com.example.community.user.cache.UserSummary;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 캐시 무효화. 트랜잭션 안에서 호출하면 커밋 이후에 삭제한다(롤백되면 삭제하지 않는다).
 * 커밋 전에 지우면, 그 사이에 다른 요청이 아직 반영되지 않은 옛 값을 다시 캐시에 채울 수 있다.
 * 트랜잭션 밖에서 호출하면 바로 삭제한다. 삭제 실패는 RedisCache 가 로그만 남긴다.
 */
@Component
@RequiredArgsConstructor
public class CacheInvalidator {

    private final RedisCache<PostBody> postBodyCache;
    private final RedisCache<UserSummary> userSummaryCache;

    public void evictPostBody(Long postId) {
        afterCommit(() -> postBodyCache.evict(CacheKeys.postBody(postId)));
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
