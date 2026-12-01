package com.example.community.global.cache;

import com.example.community.post.cache.PostBody;
import com.example.community.user.cache.UserSummary;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import java.util.List;
import org.springframework.data.redis.serializer.JacksonJsonRedisSerializer;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * 읽기 캐시 전용 Redis 설정. 조회수 버퍼가 쓰는 기본 연결(RedisConfig)과 분리했다.
 * - 캐시 연결은 명령 타임아웃을 짧게 두고, 연결이 끊긴 동안에는 명령을 큐에 쌓지 않고 즉시 실패시킨다
 *   (기본값이면 Redis 장애 때 요청마다 수십 초를 기다린다).
 * - 호스트·포트는 기본적으로 spring.data.redis.* 와 같고, app.cache.redis.host/port 로 따로 지정할 수 있다.
 * - 값은 JSON(Jackson 3). Jackson 3 는 java.time(LocalDateTime)을 기본 지원하며 ISO-8601 문자열로 쓴다.
 */
@Configuration
public class CacheConfig {

    @Bean
    public LettuceConnectionFactory cacheRedisConnectionFactory(
            CacheProperties props,
            @Value("${app.cache.redis.host:${spring.data.redis.host}}") String host,
            @Value("${app.cache.redis.port:${spring.data.redis.port}}") int port) {
        ClientOptions options = ClientOptions.builder()
                .socketOptions(SocketOptions.builder().connectTimeout(props.commandTimeout()).build())
                .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                .build();
        LettuceClientConfiguration client = LettuceClientConfiguration.builder()
                .commandTimeout(props.commandTimeout())
                .clientOptions(options)
                .build();
        return new LettuceConnectionFactory(new RedisStandaloneConfiguration(host, port), client);
    }

    @Bean
    public RedisTemplate<String, PostBody> postBodyRedisTemplate(
            @Qualifier("cacheRedisConnectionFactory") RedisConnectionFactory factory) {
        return jsonTemplate(factory, PostBody.class);
    }

    @Bean
    public RedisTemplate<String, UserSummary> userSummaryRedisTemplate(
            @Qualifier("cacheRedisConnectionFactory") RedisConnectionFactory factory) {
        return jsonTemplate(factory, UserSummary.class);
    }

    /** 비교 후 저장(CAS). RedisTemplate.execute 가 EVALSHA 로 실행하고 NOSCRIPT 이면 EVAL 로 한 번 올린다. */
    @Bean
    public DefaultRedisScript<Long> casSetScript() {
        return script("redis/cas_set.lua");
    }

    /** 새 토큰 SET + 값 DEL 을 원자적으로. */
    @Bean
    public DefaultRedisScript<Long> bumpVersionScript() {
        return script("redis/bump_version.lua");
    }

    /** 독자 읽기: 토큰 + 값을 한 번에, 키가 없으면 새 토큰 생성. */
    @Bean
    public DefaultRedisScript<List> readOrInitScript() {
        DefaultRedisScript<List> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource("redis/read_or_init.lua"));
        script.setResultType(List.class);
        return script;
    }

    /** compare-and-delete: 토큰이 그대로일 때만 버전 키 삭제. */
    @Bean
    public DefaultRedisScript<Long> deleteVersionIfScript() {
        return script("redis/delete_version_if.lua");
    }

    @Bean
    public RedisCache<PostBody> postBodyCache(RedisTemplate<String, PostBody> postBodyRedisTemplate,
                                              CacheProperties props, MeterRegistry meters,
                                              DefaultRedisScript<Long> casSetScript, DefaultRedisScript<Long> bumpVersionScript,
                                              DefaultRedisScript<List> readOrInitScript, DefaultRedisScript<Long> deleteVersionIfScript) {
        return new RedisCache<>("post_body", postBodyRedisTemplate, props, meters, casSetScript, bumpVersionScript, readOrInitScript, deleteVersionIfScript);
    }

    @Bean
    public RedisCache<UserSummary> userSummaryCache(RedisTemplate<String, UserSummary> userSummaryRedisTemplate,
                                                    CacheProperties props, MeterRegistry meters,
                                                    DefaultRedisScript<Long> casSetScript, DefaultRedisScript<Long> bumpVersionScript,
                                              DefaultRedisScript<List> readOrInitScript, DefaultRedisScript<Long> deleteVersionIfScript) {
        return new RedisCache<>("user_summary", userSummaryRedisTemplate, props, meters, casSetScript, bumpVersionScript, readOrInitScript, deleteVersionIfScript);
    }

    private DefaultRedisScript<Long> script(String classpathLocation) {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource(classpathLocation));
        script.setResultType(Long.class);
        return script;
    }

    private <T> RedisTemplate<String, T> jsonTemplate(RedisConnectionFactory factory, Class<T> type) {
        // 캐시 값에 필드가 추가·삭제된 배포가 섞여도(롤링 배포) 읽기가 깨지지 않도록 모르는 필드는 무시한다
        JsonMapper mapper = JsonMapper.builder()
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .build();
        RedisTemplate<String, T> template = new RedisTemplate<>();
        template.setConnectionFactory(factory);
        template.setKeySerializer(StringRedisSerializer.UTF_8);
        template.setValueSerializer(new JacksonJsonRedisSerializer<>(mapper, type));
        template.afterPropertiesSet();
        return template;
    }
}
