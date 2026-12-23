package com.pulse.connected.command;

import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.stubbing.OngoingStubbing;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class CommandRateLimiterTest {

    @Mock
    private StringRedisTemplate redisTemplate;

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    // Opens after 2 calls if they all failed, so the test can see it open.
    private final CircuitBreakerRegistry breakers = CircuitBreakerRegistry.of(CircuitBreakerConfig.custom()
            .slidingWindowSize(2)
            .minimumNumberOfCalls(2)
            .waitDurationInOpenState(Duration.ofMinutes(1))
            .recordExceptions(DataAccessException.class)
            .build());

    private CommandRateLimiter service;

    @BeforeEach
    void setUp() {
        service = new CommandRateLimiter(redisTemplate, breakers, meters);
    }

    @SuppressWarnings("unchecked")
    private OngoingStubbing<Long> whenCounted() {
        return when(redisTemplate.execute((RedisScript<Long>) any(RedisScript.class), anyList(), anyString()));
    }

    @Test
    void rateLimit_RejectsAfterTenCommandsInWindow() {
        whenCounted().thenReturn(11L);

        assertThat(service.checkRateLimit(UUID.randomUUID())).isFalse();
    }

    @Test
    void redisDown_SkipsTheLimit_AndCountsIt() {
        whenCounted()
                .thenThrow(new RedisConnectionFailureException("down"));

        assertThat(service.checkRateLimit(UUID.randomUUID())).isTrue();
        assertThat(meters.counter("pulse.commands.ratelimit.skipped").count()).isEqualTo(1);
    }

    @Test
    @SuppressWarnings("unchecked")
    void redisDown_BreakerOpens_AndLaterCallsSkipRedis() {
        whenCounted()
                .thenThrow(new RedisConnectionFailureException("down"));

        for (int i = 0; i < 5; i++) {
            assertThat(service.checkRateLimit(UUID.randomUUID())).isTrue();
        }

        verify(redisTemplate, times(2)).execute(any(RedisScript.class), anyList(), anyString());
        assertThat(meters.counter("pulse.commands.ratelimit.skipped").count()).isEqualTo(5);
    }

    @Test
    void otherFailures_StillPropagate() {
        whenCounted().thenThrow(new IllegalStateException("bug"));

        assertThatThrownBy(() -> service.checkRateLimit(UUID.randomUUID())).isInstanceOf(IllegalStateException.class);
        assertThat(meters.counter("pulse.commands.ratelimit.skipped").count()).isZero();
    }
}
