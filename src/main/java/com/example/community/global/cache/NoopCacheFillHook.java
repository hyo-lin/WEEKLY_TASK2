package com.example.community.global.cache;

import org.springframework.stereotype.Component;

@Component
public class NoopCacheFillHook implements CacheFillHook {

    @Override
    public void beforeStore(String cacheKey) {
        // 운영 경로에서는 아무것도 하지 않는다
    }
}
