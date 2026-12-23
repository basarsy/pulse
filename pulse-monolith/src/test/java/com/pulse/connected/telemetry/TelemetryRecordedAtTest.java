package com.pulse.connected.telemetry;

import com.pulse.connected.AbstractIntegrationTest;
import com.pulse.connected.messaging.dto.VehicleTelemetryEvent;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Against real Postgres: a mocked repository doesn't show what Hibernate writes to the row. */
class TelemetryRecordedAtTest extends AbstractIntegrationTest {

    @Autowired
    private TelemetryService telemetry;

    @Test
    void delayedReadingKeepsTheTimeItWasTaken() throws Exception {
        Instant taken = Instant.now().minus(Duration.ofHours(2)).truncatedTo(ChronoUnit.MILLIS);

        assertThat(recordedAt(taken)).isEqualTo(taken);
    }

    // Otherwise it would stay the "latest" reading until the real time catches up.
    @Test
    void readingFromAClockRunningAheadGetsServerTime() throws Exception {
        assertThat(recordedAt(Instant.now().plus(Duration.ofDays(1)))).isBeforeOrEqualTo(Instant.now());
    }

    @Test
    void readingWithoutTimeGetsServerTime() throws Exception {
        assertThat(recordedAt(null)).isBetween(Instant.now().minusSeconds(30), Instant.now());
    }

    private Instant recordedAt(Instant timestamp) throws Exception {
        UUID vehicle = UUID.fromString(createVehicle(registerAndGetToken("telemetry")));
        telemetry.ingestTelemetry(new VehicleTelemetryEvent(vehicle, 80.5, 12000.0, 40.0, 48.1, 11.6, timestamp));
        // The simulator may add a reading of its own.
        return telemetry.getSnapshotHistory(vehicle, 0, 10).stream()
                .filter(reading -> reading.odometerKm() == 12000.0)
                .findFirst().orElseThrow().recordedAt();
    }
}
