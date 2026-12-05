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
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Throttles guessing per key: at most {@code maxAttempts} unsuccessful attempts for one key within a
 * fixed {@code window}. Counted in Redis under {@code keyPrefix + key}. Obtain instances from
 * {@link FailureThrottles}.
 *
 * <p>Call {@link #attempt} before the check it guards and {@link #reset} after a success. The
 * attempt is counted up front, in one atomic Redis call, so parallel attempts can't all slip in
 * while the slow check (e.g. bcrypt) runs: only {@code maxAttempts} of them get through.
 *
 * <p>Fails open like {@code CommandRateLimiter}: when Redis is unreachable the throttle is skipped
 * (counted in the skip metric, warned about at most once a minute), so a Redis outage never blocks
 * the guarded action. All throttles share the {@code redisRateLimit} circuit breaker: they fail on
 * the same Redis.
 */
public class FailureThrottle {

    private static final Logger log = LoggerFactory.getLogger(FailureThrottle.class);
    private static final long WARN_INTERVAL_MS = 60_000;

    /**
     * Counts one attempt and returns {count, milliseconds left in the window}. The window starts
     * with the first attempt; INCR and PEXPIRE run together, so a counter never lacks an expiry.
     */
    @SuppressWarnings({"rawtypes", "unchecked"})
    private static final RedisScript<List> COUNT_ATTEMPT = (RedisScript<List>) (RedisScript) RedisScript.of("""
            local count = redis.call('INCR', KEYS[1])
            if count == 1 then
              redis.call('PEXPIRE', KEYS[1], ARGV[1])
            end
            return {count, redis.call('PTTL', KEYS[1])}
            """, List.class);

    private final StringRedisTemplate redisTemplate;
    private final CircuitBreaker breaker;
    private final Counter skipped;
    private final String keyPrefix;
    private final int maxAttempts;
    private final Duration window;
    private final String skippedMetric;
    private final AtomicLong lastWarnAt = new AtomicLong(-WARN_INTERVAL_MS);

    FailureThrottle(StringRedisTemplate redisTemplate, CircuitBreakerRegistry breakers, MeterRegistry meters,
                    String keyPrefix, int maxAttempts, Duration window, String skippedMetric) {
        this.redisTemplate = redisTemplate;
        this.breaker = breakers.circuitBreaker("redisRateLimit");
        this.skipped = meters.counter(skippedMetric);
        this.keyPrefix = keyPrefix;
        this.maxAttempts = maxAttempts;
        this.window = window;
        this.skippedMetric = skippedMetric;
    }

    /**
     * Counts an attempt for this key. Returns how long the key stays locked if it has used up its
     * attempts (the caller must refuse without checking), or empty if this attempt may proceed.
     */
    @SuppressWarnings("unchecked")
    public Optional<Duration> attempt(String key) {
        return orSkip(() -> {
            List<Long> result = redisTemplate.execute(COUNT_ATTEMPT, List.of(keyPrefix + key),
                    Long.toString(window.toMillis()));
            if (result == null || result.get(0) <= maxAttempts) {
                return Optional.<Duration>empty();
            }
            long secondsLeft = Math.ceilDiv(Math.max(result.get(1), 0L), 1000L);
            return Optional.of(Duration.ofSeconds(Math.max(1, secondsLeft)));
        }, Optional.empty());
    }

    /** A success clears the earlier attempts. */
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
