package com.example.community.global.cache;

public final class CacheKeys {

    private CacheKeys() {
    }

    public static String postBody(Long postId) {
        return "post:" + postId + ":body";
    }

    /** 본문 캐시의 버전 키. TTL 이 없다. 값은 숫자가 아니라 세대 토큰(UUID)이며 본문이 바뀔 때마다 새 토큰으로 바뀐다. 채움 경쟁을 막는 CAS 의 기준이 된다. */
    public static String postVersion(Long postId) {
        return "post:" + postId + ":ver";
    }

    public static String userSummary(Long userId) {
        return "user:" + userId + ":summary";
    }
}
