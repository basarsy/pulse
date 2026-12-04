package com.pulse.connected.vehicle;

import com.pulse.connected.common.FailureThrottle;
import com.pulse.connected.common.FailureThrottles;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

@Configuration
class VehicleThrottleConfig {

    /**
     * Claim-code guessing per user: after 5 failed claims within 15 minutes every claim is refused
     * until the window ends, even with the right code. Keyed by user id.
     */
    @Bean
    FailureThrottle claimThrottle(FailureThrottles throttles) {
        return throttles.create("vehicle-claim:failures:", 5, Duration.ofMinutes(15),
                "pulse.vehicles.claim-throttle.skipped");
    }
}
