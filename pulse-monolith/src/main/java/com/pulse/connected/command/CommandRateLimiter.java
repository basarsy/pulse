package com.pulse.connected.command;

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
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Per-user fixed-window rate limit for issuing commands, in Redis. (Idempotency is decided by the
 * database, see {@link CommandService#issueCommand}.)
 *
 * <p>Fails open: when Redis is unreachable the limit is skipped, so a Redis outage never stops
 * remote commands. Each skip is counted ({@code pulse.commands.ratelimit.skipped}). A circuit
 * breaker ({@code redisRateLimit}) stops calling Redis after repeated failures, so commands don't
 * each wait out the Redis timeout during an outage.
 */
@Service
public class CommandRateLimiter {

    private static final Logger log = LoggerFactory.getLogger(CommandRateLimiter.class);
    private static final String RATELIMIT_PREFIX = "ratelimit:commands:";
    private static final int MAX_COMMANDS_PER_MINUTE = 10;
    private static final Duration RATE_LIMIT_WINDOW = Duration.ofSeconds(60);
    private static final long WARN_INTERVAL_MS = 60_000;

    /**
     * Counts one command. One script, because a key that expired between two calls would come back
     * without an expiry and lock the user out for good. A counter found without one gets it here.
     */
    private static final RedisScript<Long> COUNT_COMMAND = RedisScript.of("""
            local count = redis.call('INCR', KEYS[1])
            if redis.call('PTTL', KEYS[1]) < 0 then
              redis.call('PEXPIRE', KEYS[1], ARGV[1])
            end
            return count
            """, Long.class);

    private final StringRedisTemplate redisTemplate;
    private final CircuitBreaker breaker;
    private final Counter skipped;
    private final AtomicLong lastWarnAt = new AtomicLong(-WARN_INTERVAL_MS);

    public CommandRateLimiter(StringRedisTemplate redisTemplate, CircuitBreakerRegistry breakers, MeterRegistry meters) {
        this.redisTemplate = redisTemplate;
        this.breaker = breakers.circuitBreaker("redisRateLimit");
        this.skipped = meters.counter("pulse.commands.ratelimit.skipped");
    }

    /** True if the user may issue another command now. */
    public boolean checkRateLimit(UUID userId) {
        try {
            return breaker.executeSupplier(() -> withinLimit(userId));
        } catch (DataAccessException | CallNotPermittedException e) {
            skipped.increment();
            warnAtMostOncePerInterval(e);
            return true;
        }
    }

    private boolean withinLimit(UUID userId) {
        Long count = redisTemplate.execute(COUNT_COMMAND, List.of(RATELIMIT_PREFIX + userId),
                Long.toString(RATE_LIMIT_WINDOW.toMillis()));
        return count != null && count <= MAX_COMMANDS_PER_MINUTE;
    }

    private void warnAtMostOncePerInterval(RuntimeException e) {
        long now = System.currentTimeMillis();
        long last = lastWarnAt.get();
        if (now - last >= WARN_INTERVAL_MS && lastWarnAt.compareAndSet(last, now)) {
            log.warn("Redis unavailable, skipping the command rate limit: {}", e.toString());
        }
    }
}
