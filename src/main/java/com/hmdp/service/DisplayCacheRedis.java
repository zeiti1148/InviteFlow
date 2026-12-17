package com.hmdp.service;

import com.hmdp.config.InviteDisplayProperties;
import com.hmdp.dto.DisplayCacheInvalidated.Resource;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.RedisConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import javax.annotation.PreDestroy;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;

@Component
public class DisplayCacheRedis {
    private static final DefaultRedisScript<Long> FILL = script("display-cache-fill.lua");
    private static final DefaultRedisScript<Long> INVALIDATE = script("display-cache-invalidate.lua");
    private static final DefaultRedisScript<Long> UNLOCK = script("unlock.lua");
    private static final DefaultRedisScript<Long> BACKOFF = script("display-cache-backoff.lua");

    private final LettuceConnectionFactory connection;
    private final StringRedisTemplate redis;

    public DisplayCacheRedis(LettuceConnectionFactory main, InviteDisplayProperties settings) {
        // Use the existing Redis endpoint and database with a timeout local to display caching.
        LettuceClientConfiguration original = main.getClientConfiguration();
        Duration timeout = Duration.ofMillis(settings.getRedisTimeoutMs());
        ClientOptions options = original.getClientOptions().orElseGet(ClientOptions::create).mutate()
                .socketOptions(SocketOptions.builder().connectTimeout(timeout).build())
                .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                .requestQueueSize(128)
                .build();
        LettuceClientConfiguration.LettuceClientConfigurationBuilder client =
                LettuceClientConfiguration.builder().commandTimeout(timeout).clientOptions(options);
        original.getClientResources().ifPresent(client::clientResources);
        if (original.isUseSsl()) {
            LettuceClientConfiguration.LettuceSslClientConfigurationBuilder ssl = client.useSsl();
            if (!original.isVerifyPeer()) ssl.disablePeerVerification();
            if (original.isStartTls()) ssl.startTls();
        }
        RedisConfiguration server = main.getStandaloneConfiguration();
        if (main.getSentinelConfiguration() != null) server = main.getSentinelConfiguration();
        if (main.getClusterConfiguration() != null) server = main.getClusterConfiguration();
        if (main.getSocketConfiguration() != null) server = main.getSocketConfiguration();
        connection = new LettuceConnectionFactory(server, client.build());
        connection.afterPropertiesSet();
        redis = new StringRedisTemplate(connection);
    }

    public static String key(Resource resource) {
        return "invite:p1:display:{" + resource.getKind() + ":" + resource.getId() + "}:v1";
    }

    public String read(String key) {
        return redis.opsForValue().get(key);
    }

    public boolean acquire(String key, String token, long lockMs) {
        return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(lock(key), token, Duration.ofMillis(lockMs)));
    }

    public boolean fill(String key, String token, long deadline, String payload) {
        return Long.valueOf(1).equals(redis.execute(FILL, Arrays.asList(key, lock(key)),
                token, Long.toString(deadline), payload));
    }

    public void invalidate(String key) {
        if (redis.execute(INVALIDATE, Arrays.asList(key, lock(key))) == null) {
            throw new IllegalStateException("No Redis invalidation result");
        }
    }

    public void release(String key, String token) {
        redis.execute(UNLOCK, Collections.singletonList(lock(key)), token);
    }

    public void backoff(String key, String token, long retryMs) {
        redis.execute(BACKOFF, Collections.singletonList(lock(key)), token, Long.toString(retryMs));
    }

    @PreDestroy
    public void close() {
        connection.destroy();
    }

    private static String lock(String key) {
        return key + ":loading";
    }

    private static DefaultRedisScript<Long> script(String file) {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource(file));
        script.setResultType(Long.class);
        return script;
    }
}
