package com.pulse.connected.common.exception;

import java.time.Duration;

/** Too many failures for now; mapped to 429 with a Retry-After header. See {@code FailureThrottle}. */
public class ThrottledException extends RuntimeException {

    private final Duration retryAfter;

    public ThrottledException(String message, Duration retryAfter) {
        super(message);
        this.retryAfter = retryAfter;
    }

    public Duration retryAfter() {
        return retryAfter;
    }
}
