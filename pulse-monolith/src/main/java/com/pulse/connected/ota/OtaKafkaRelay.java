package com.pulse.connected.ota;

import com.pulse.connected.common.AsyncConfig;
import com.pulse.connected.messaging.dto.OtaInstructionEvent;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Outbox relay for OTA instructions: sends after the rollout transaction has committed, so a
 * vehicle can never report progress for an update-status row that does not exist yet.
 *
 * <p>Not an {@code @ApplicationModuleListener}: that runs in a transaction, which would hold a
 * database connection for as long as Kafka takes to answer.
 */
@Component
class OtaKafkaRelay {

    private final OtaKafkaProducer producer;

    OtaKafkaRelay(OtaKafkaProducer producer) {
        this.producer = producer;
    }

    @Async(AsyncConfig.KAFKA_SENDS)
    @TransactionalEventListener
    void on(OtaInstructionEvent event) {
        producer.dispatchOtaInstruction(event);
    }
}
