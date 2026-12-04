package com.pulse.connected.common;

import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/** A Redis outage must never stop people signing in or claiming: the throttle fails open. */
@ExtendWith(MockitoExtension.class)
class FailureThrottleTest {

    @Mock
    private StringRedisTemplate redisTemplate;

    @Mock
    private ValueOperations<String, String> valueOps;

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    private final CircuitBreakerRegistry breakers = CircuitBreakerRegistry.of(CircuitBreakerConfig.custom()
            .recordExceptions(DataAccessException.class)
            .build());

    private FailureThrottle throttle;

    @BeforeEach
    void setUp() {
        throttle = new FailureThrottle(redisTemplate, breakers, meters, "login:failures:", 5,
                Duration.ofMinutes(15), "pulse.auth.login-throttle.skipped");
    }

    @Test
    void redisDown_DoesNotLockAnyone() {
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.get(anyString())).thenThrow(new RedisConnectionFailureException("down"));

        assertThat(throttle.lockedFor("ada@example.com")).isEmpty();
        assertThat(meters.counter("pulse.auth.login-throttle.skipped").count()).isEqualTo(1.0);
    }

    @Test
    void redisDown_FailuresAndResetsAreSkippedQuietly() {
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent(anyString(), anyString(), org.mockito.ArgumentMatchers.any(Duration.class)))
                .thenThrow(new RedisConnectionFailureException("down"));
        when(redisTemplate.delete(anyString())).thenThrow(new RedisConnectionFailureException("down"));

        assertThatCode(() -> throttle.recordFailure("ada@example.com")).doesNotThrowAnyException();
        assertThatCode(() -> throttle.reset("ada@example.com")).doesNotThrowAnyException();
    }

    @Test
    void lockedFor_ReturnsTheTimeLeftOnceTheLimitIsReached() {
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.get("login:failures:ada@example.com")).thenReturn("5");
        when(redisTemplate.getExpire("login:failures:ada@example.com", TimeUnit.SECONDS)).thenReturn(120L);

        assertThat(throttle.lockedFor("ada@example.com")).contains(Duration.ofSeconds(120));
    }
}
