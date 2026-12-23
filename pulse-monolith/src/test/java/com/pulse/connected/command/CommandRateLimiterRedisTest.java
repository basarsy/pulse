package com.pulse.connected.command;

import com.pulse.connected.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Against real Redis: the counter must always expire, or its user could never send a command again. */
class CommandRateLimiterRedisTest extends AbstractIntegrationTest {

    @Autowired
    private CommandRateLimiter limiter;

    @Autowired
    private StringRedisTemplate redis;

    private final UUID user = UUID.randomUUID();
    private final String key = "ratelimit:commands:" + user;

    @Test
    void allowsTenCommandsPerWindow() {
        for (int i = 0; i < 10; i++) {
            assertThat(limiter.checkRateLimit(user)).isTrue();
        }

        assertThat(limiter.checkRateLimit(user)).isFalse();
        assertThat(redis.getExpire(key)).isBetween(1L, 60L);
    }

    // Left behind by the earlier version, when the key expired between its two Redis calls.
    @Test
    void counterWithoutExpiryGetsOne() {
        redis.opsForValue().set(key, "50");

        assertThat(limiter.checkRateLimit(user)).isFalse();

        assertThat(redis.getExpire(key)).isBetween(1L, 60L);
    }
}
