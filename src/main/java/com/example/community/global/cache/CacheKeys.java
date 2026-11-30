package com.example.community.global.cache;

public final class CacheKeys {

    private CacheKeys() {
    }

    public static String postBody(Long postId) {
        return "post:" + postId + ":body";
    }

    public static String userSummary(Long userId) {
        return "user:" + userId + ":summary";
    }
}
