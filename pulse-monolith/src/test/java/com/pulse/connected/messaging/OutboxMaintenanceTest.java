package com.pulse.connected.messaging;

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.modulith.events.CompletedEventPublications;
import org.springframework.modulith.events.FailedEventPublications;

import java.time.Duration;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class OutboxMaintenanceTest {

    private final FailedEventPublications failed = mock(FailedEventPublications.class);
    private final CircuitBreakerRegistry breakers = CircuitBreakerRegistry.ofDefaults();
    private final OutboxMaintenance maintenance =
            new OutboxMaintenance(failed, mock(CompletedEventPublications.class), breakers, Duration.ofDays(7));

    @Test
    void resubmitsOnlyWhileKafkaMayAnswer() {
        breakers.circuitBreaker("kafkaCircuitBreaker").transitionToOpenState();
        maintenance.resubmitFailedPublications();
        verifyNoInteractions(failed);

        // The trial sends that close the breaker again are resubmitted messages.
        breakers.circuitBreaker("kafkaCircuitBreaker").transitionToHalfOpenState();
        maintenance.resubmitFailedPublications();
        verify(failed).resubmit(any());
    }
}
