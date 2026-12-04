package com.pulse.connected.auth;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Throttles password guessing per account: after {@value #MAX_FAILURES} failed sign-ins for one
 * email within a {@link #WINDOW} fixed window, every attempt is refused until the window ends, even
 * with the right password. Counted in Redis, keyed by the normalised email; unknown emails count too,
 * so the response doesn't reveal whether an account exists.
 *
 * <p>Fails open like {@code CommandRateLimiter}: when Redis is unreachable the throttle is skipped
 * (counted in {@code pulse.auth.login-throttle.skipped}), so a Redis outage never stops sign-ins. It
 * shares that limiter's {@code redisRateLimit} circuit breaker: both fail on the same Redis.
 */
@Component
class LoginThrottle {

    static final int MAX_FAILURES = 5;
    static final Duration WINDOW = Duration.ofMinutes(15);

    private static final Logger log = LoggerFactory.getLogger(LoginThrottle.class);
    private static final String KEY_PREFIX = "login:failures:";
    private static final long WARN_INTERVAL_MS = 60_000;

    private final StringRedisTemplate redisTemplate;
    private final CircuitBreaker breaker;
    private final Counter skipped;
    private final AtomicLong lastWarnAt = new AtomicLong(-WARN_INTERVAL_MS);

    LoginThrottle(StringRedisTemplate redisTemplate, CircuitBreakerRegistry breakers, MeterRegistry meters) {
        this.redisTemplate = redisTemplate;
        this.breaker = breakers.circuitBreaker("redisRateLimit");
        this.skipped = meters.counter("pulse.auth.login-throttle.skipped");
    }

    /** How long sign-ins for this (normalised) email stay refused; empty if they're allowed. */
    Optional<Duration> lockedFor(String email) {
        return orSkip(() -> {
            String key = KEY_PREFIX + email;
            String failures = redisTemplate.opsForValue().get(key);
            if (failures == null || Long.parseLong(failures) < MAX_FAILURES) {
                return Optional.<Duration>empty();
            }
            Long secondsLeft = redisTemplate.getExpire(key, TimeUnit.SECONDS);
            return Optional.of(Duration.ofSeconds(Math.max(1, secondsLeft == null ? 1 : secondsLeft)));
        }, Optional.empty());
    }

    /**
     * Counts a failed sign-in. The window key is created with its TTL (SET NX EX) before
     * incrementing, so a crash can't leave a counter without expiry that locks the account forever.
     */
    void recordFailure(String email) {
        orSkip(() -> {
            String key = KEY_PREFIX + email;
            redisTemplate.opsForValue().setIfAbsent(key, "0", WINDOW);
            return redisTemplate.opsForValue().increment(key);
        }, null);
    }

    /** A successful sign-in clears the earlier failures. */
    void reset(String email) {
        orSkip(() -> redisTemplate.delete(KEY_PREFIX + email), null);
    }

    private <T> T orSkip(Supplier<T> redisCall, T whenSkipped) {
        try {
            return breaker.executeSupplier(redisCall);
        } catch (DataAccessException | CallNotPermittedException e) {
            skipped.increment();
            long now = System.currentTimeMillis();
            long last = lastWarnAt.get();
            if (now - last >= WARN_INTERVAL_MS && lastWarnAt.compareAndSet(last, now)) {
                log.warn("Redis unavailable, skipping the login throttle: {}", e.toString());
            }
            return whenSkipped;
        }
    }
}
