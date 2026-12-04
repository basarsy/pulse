package com.pulse.connected.common;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Throttles guessing per key: after {@code maxFailures} failures for one key within a fixed
 * {@code window}, {@link #lockedFor} reports the key as locked until the window ends. Counted in
 * Redis under {@code keyPrefix + key}. Obtain instances from {@link FailureThrottles}.
 *
 * <p>Fails open like {@code CommandRateLimiter}: when Redis is unreachable the throttle is skipped
 * (counted in the skip metric, warned about at most once a minute), so a Redis outage never blocks
 * the guarded action. All throttles share the {@code redisRateLimit} circuit breaker: they fail on
 * the same Redis.
 *
 * <p>The check ({@code lockedFor}) and the count ({@code recordFailure}) are separate Redis calls,
 * so parallel attempts from one key can exceed the limit slightly; that is fine for the code space
 * and passwords this guards.
 */
public class FailureThrottle {

    private static final Logger log = LoggerFactory.getLogger(FailureThrottle.class);
    private static final long WARN_INTERVAL_MS = 60_000;

    private final StringRedisTemplate redisTemplate;
    private final CircuitBreaker breaker;
    private final Counter skipped;
    private final String keyPrefix;
    private final int maxFailures;
    private final Duration window;
    private final String skippedMetric;
    private final AtomicLong lastWarnAt = new AtomicLong(-WARN_INTERVAL_MS);

    FailureThrottle(StringRedisTemplate redisTemplate, CircuitBreakerRegistry breakers, MeterRegistry meters,
                    String keyPrefix, int maxFailures, Duration window, String skippedMetric) {
        this.redisTemplate = redisTemplate;
        this.breaker = breakers.circuitBreaker("redisRateLimit");
        this.skipped = meters.counter(skippedMetric);
        this.keyPrefix = keyPrefix;
        this.maxFailures = maxFailures;
        this.window = window;
        this.skippedMetric = skippedMetric;
    }

    /** How long this key stays locked; empty if it is allowed. */
    public Optional<Duration> lockedFor(String key) {
        return orSkip(() -> {
            String redisKey = keyPrefix + key;
            String failures = redisTemplate.opsForValue().get(redisKey);
            if (failures == null || Long.parseLong(failures) < maxFailures) {
                return Optional.<Duration>empty();
            }
            Long secondsLeft = redisTemplate.getExpire(redisKey, TimeUnit.SECONDS);
            return Optional.of(Duration.ofSeconds(Math.max(1, secondsLeft == null ? 1 : secondsLeft)));
        }, Optional.empty());
    }

    /**
     * Counts a failure. The window key is created with its TTL (SET NX EX) before incrementing, so a
     * crash can't leave a counter without expiry that locks the key forever.
     */
    public void recordFailure(String key) {
        orSkip(() -> {
            String redisKey = keyPrefix + key;
            redisTemplate.opsForValue().setIfAbsent(redisKey, "0", window);
            return redisTemplate.opsForValue().increment(redisKey);
        }, null);
    }

    /** A success clears the earlier failures. */
    public void reset(String key) {
        orSkip(() -> redisTemplate.delete(keyPrefix + key), null);
    }

    private <T> T orSkip(Supplier<T> redisCall, T whenSkipped) {
        try {
            return breaker.executeSupplier(redisCall);
        } catch (DataAccessException | CallNotPermittedException e) {
            skipped.increment();
            long now = System.currentTimeMillis();
            long last = lastWarnAt.get();
            if (now - last >= WARN_INTERVAL_MS && lastWarnAt.compareAndSet(last, now)) {
                log.warn("Redis unavailable, skipping the failure throttle {}: {}", skippedMetric, e.toString());
            }
            return whenSkipped;
        }
    }
}
