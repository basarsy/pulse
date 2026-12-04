package com.pulse.connected.common;

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;

/** Creates {@link FailureThrottle}s; a module declares its throttle as a bean with one call to {@link #create}. */
@Component
public class FailureThrottles {

    private final StringRedisTemplate redisTemplate;
    private final CircuitBreakerRegistry breakers;
    private final MeterRegistry meters;

    FailureThrottles(StringRedisTemplate redisTemplate, CircuitBreakerRegistry breakers, MeterRegistry meters) {
        this.redisTemplate = redisTemplate;
        this.breakers = breakers;
        this.meters = meters;
    }

    /**
     * @param keyPrefix     Redis key prefix, e.g. {@code "login:failures:"}
     * @param skippedMetric counter incremented whenever the throttle is skipped because Redis is down
     */
    public FailureThrottle create(String keyPrefix, int maxFailures, Duration window, String skippedMetric) {
        return new FailureThrottle(redisTemplate, breakers, meters, keyPrefix, maxFailures, window, skippedMetric);
    }
}
