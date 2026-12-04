package com.pulse.connected.auth;

import java.time.Duration;

/** Sign-ins for an account are refused for now after too many failures; see {@link LoginThrottle}. */
class LoginThrottledException extends RuntimeException {

    private final Duration retryAfter;

    LoginThrottledException(Duration retryAfter) {
        super("Too many failed sign-in attempts. Try again later.");
        this.retryAfter = retryAfter;
    }

    Duration retryAfter() {
        return retryAfter;
    }
}
