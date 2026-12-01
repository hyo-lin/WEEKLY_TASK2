package com.example.community.concurrency;

import com.example.community.global.cache.CacheProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;

/** app.cache.version-ttl 이 본문 최대 TTL(ttl + jitter)보다 크지 않으면 애플리케이션이 뜨지 않는다 (Docker 불필요). */
class CacheVersionTtlStartupTest {

    @Configuration
    @EnableConfigurationProperties(CacheProperties.class)
    static class Cfg {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(Cfg.class);

    @Test
    void defaultVersionTtlIsOneHourAndStarts() {
        runner.run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx.getBean(CacheProperties.class).versionTtl()).hasHours(1);
        });
    }

    @Test
    void versionTtlNotGreaterThanMaxBodyTtlFailsStartup() {
        runner.withPropertyValues("app.cache.ttl=10m", "app.cache.ttl-jitter=60s", "app.cache.version-ttl=10m").run(ctx -> assertThat(ctx).hasFailed());
        runner.withPropertyValues("app.cache.ttl=10m", "app.cache.ttl-jitter=60s", "app.cache.version-ttl=11m").run(ctx -> assertThat(ctx).hasFailed());   // 최대값과 같아도 실패
        runner.withPropertyValues("app.cache.ttl=10m", "app.cache.ttl-jitter=60s", "app.cache.version-ttl=661s").run(ctx -> assertThat(ctx).hasNotFailed());
    }
}
