package com.pulse.connected.simulator;

import com.pulse.connected.domain.CommandType;
import com.pulse.connected.messaging.KafkaTopics;
import com.pulse.connected.messaging.dto.VehicleCommandEvent;
import com.pulse.connected.vehicle.VehicleRepository;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.KafkaTemplate;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class VehicleSimulatorRunnerTest {

    private final ObjectMapper json = JsonMapper.builder().build();

    @SuppressWarnings("unchecked")
    private final KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);

    private final VehicleSimulatorRunner vehicle =
            new VehicleSimulatorRunner(mock(VehicleRepository.class), kafka, json, 0, 0, 0, 0, 0);

    @Test
    void executesCommandInTime() {
        vehicle.handleIncomingCommand(unlockExpiring(Instant.now().plusSeconds(60)));

        verify(kafka).send(eq(KafkaTopics.VEHICLE_COMMAND_RESULTS), any(), any());
    }

    // The message waited in Kafka: the user has already been told that the command timed out.
    @Test
    void ignoresExpiredCommand() {
        vehicle.handleIncomingCommand(unlockExpiring(Instant.now().minusMillis(1)));

        verifyNoInteractions(kafka);
    }

    // A send that seemed to fail can still have arrived, and is then retried.
    @Test
    void executesCommandDeliveredTwiceOnlyOnce() {
        String command = unlockExpiring(Instant.now().plusSeconds(60));

        vehicle.handleIncomingCommand(command);
        vehicle.handleIncomingCommand(command);

        verify(kafka, times(1)).send(eq(KafkaTopics.VEHICLE_COMMAND_RESULTS), any(), any());
    }

    private String unlockExpiring(Instant expiresAt) {
        return json.writeValueAsString(new VehicleCommandEvent(
                UUID.randomUUID(), UUID.randomUUID(), CommandType.UNLOCK, Instant.now(), expiresAt, null));
    }
}
