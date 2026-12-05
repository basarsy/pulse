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
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/** Each attempt is counted up front; a Redis outage never stops people signing in or claiming. */
@ExtendWith(MockitoExtension.class)
class FailureThrottleTest {

    private static final String KEY = "login:failures:ada@example.com";

    @Mock
    private StringRedisTemplate redisTemplate;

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

    @SuppressWarnings("unchecked")
    private void countIs(long count, long millisLeft) {
        when(redisTemplate.execute(any(RedisScript.class), eq(List.of(KEY)), eq("900000")))
                .thenReturn(List.of(count, millisLeft));
    }

    @Test
    void attemptWithinTheLimit_MayProceed() {
        countIs(5, 600_000);

        assertThat(throttle.attempt("ada@example.com")).isEmpty();
    }

    @Test
    void attemptOverTheLimit_IsLockedForTheTimeLeft() {
        countIs(6, 119_200);

        assertThat(throttle.attempt("ada@example.com")).contains(Duration.ofSeconds(120));
    }

    @Test
    @SuppressWarnings("unchecked")
    void redisDown_DoesNotLockAnyone() {
        when(redisTemplate.execute(any(RedisScript.class), any(List.class), anyString()))
                .thenThrow(new RedisConnectionFailureException("down"));

        assertThat(throttle.attempt("ada@example.com")).isEmpty();
        assertThat(meters.counter("pulse.auth.login-throttle.skipped").count()).isEqualTo(1.0);
    }

    @Test
    void redisDown_ResetIsSkippedQuietly() {
        when(redisTemplate.delete(anyString())).thenThrow(new RedisConnectionFailureException("down"));

        assertThatCode(() -> throttle.reset("ada@example.com")).doesNotThrowAnyException();
    }
}
