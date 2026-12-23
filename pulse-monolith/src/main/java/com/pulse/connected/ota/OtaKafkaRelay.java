package com.pulse.connected.ota;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.pulse.connected.common.AsyncConfig;
import com.pulse.connected.domain.CampaignStatus;
import com.pulse.connected.messaging.dto.OtaInstructionEvent;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Outbox relay for OTA instructions: sends after the rollout transaction has committed, so a
 * vehicle can never report progress for an update-status row that does not exist yet.
 *
 * <p>A send that is retried after a Kafka outage can come after the rollout was aborted; it is then
 * dropped. A paused rollout still sends: pausing stops the next stage, not the current one.
 *
 * <p>Not an {@code @ApplicationModuleListener}: that runs in a transaction, which would hold a
 * database connection for as long as Kafka takes to answer.
 */
@Component
class OtaKafkaRelay {

    private static final Logger log = LoggerFactory.getLogger(OtaKafkaRelay.class);

    private final OtaKafkaProducer producer;
    private final VehicleUpdateStatusRepository updateRepository;

    OtaKafkaRelay(OtaKafkaProducer producer, VehicleUpdateStatusRepository updateRepository) {
        this.producer = producer;
        this.updateRepository = updateRepository;
    }

    @Async(AsyncConfig.KAFKA_SENDS)
    @TransactionalEventListener
    void on(OtaInstructionEvent event) {
        if (updateRepository.findCampaignStatusById(event.updateStatusId()).orElse(null) == CampaignStatus.ABORTED) {
            log.warn("Not sending update [{}] to vehicle [{}]: its rollout was aborted", event.updateStatusId(), event.vehicleId());
            return;
        }
        producer.dispatchOtaInstruction(event);
    }
}
