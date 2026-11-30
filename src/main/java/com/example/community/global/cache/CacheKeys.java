package com.example.community.global.cache;

public final class CacheKeys {

    private CacheKeys() {
    }

    public static String postBody(Long postId) {
        return "post:" + postId + ":body";
    }

    /** 본문 캐시의 버전 키. TTL 이 없다. 본문이 바뀔 때마다(INCR) 올라가며, 채움 경쟁을 막는 CAS 의 기준이 된다. */
    public static String postVersion(Long postId) {
        return "post:" + postId + ":ver";
    }

    public static String userSummary(Long userId) {
        return "user:" + userId + ":summary";
    }
}
