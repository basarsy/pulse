package com.pulse.connected.ota;

import com.pulse.connected.domain.CampaignStatus;
import com.pulse.connected.messaging.dto.OtaInstructionEvent;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Optional;
import java.util.UUID;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OtaKafkaRelayTest {

    // A send retried after a Kafka outage must not start an update of a rollout aborted meanwhile.
    @ParameterizedTest
    @CsvSource({"IN_PROGRESS,1", "PAUSED,1", "ABORTED,0"})
    void sendsUnlessTheRolloutWasAborted(CampaignStatus status, int sends) {
        OtaKafkaProducer producer = mock(OtaKafkaProducer.class);
        VehicleUpdateStatusRepository updates = mock(VehicleUpdateStatusRepository.class);
        OtaInstructionEvent instruction = new OtaInstructionEvent(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), "v1.2.0", "https://ota.pulse.test/v1.2.0.bin", "abc");
        when(updates.findCampaignStatusById(instruction.updateStatusId())).thenReturn(Optional.of(status));

        new OtaKafkaRelay(producer, updates).on(instruction);

        verify(producer, times(sends)).dispatchOtaInstruction(instruction);
    }
}
