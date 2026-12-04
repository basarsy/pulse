package com.pulse.connected.auth;

import com.pulse.connected.common.FailureThrottle;
import com.pulse.connected.common.FailureThrottles;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

@Configuration
class AuthThrottleConfig {

    /**
     * Password guessing per account: after 5 failed sign-ins for one email within 15 minutes, every
     * attempt is refused until the window ends, even with the right password. Keyed by the
     * normalised email; unknown emails count too, so the response does not reveal whether an
     * account exists.
     */
    @Bean
    FailureThrottle loginThrottle(FailureThrottles throttles) {
        return throttles.create("login:failures:", 5, Duration.ofMinutes(15), "pulse.auth.login-throttle.skipped");
    }
}
