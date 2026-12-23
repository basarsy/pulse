package com.pulse.connected.command;

import com.pulse.connected.common.AsyncConfig;
import com.pulse.connected.domain.CommandStatus;
import com.pulse.connected.messaging.dto.VehicleCommandEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.Instant;

/**
 * Outbox relay for commands. {@link CommandService} publishes a {@link VehicleCommandEvent} inside
 * its transaction; Spring Modulith persists the publication in the same transaction and invokes
 * this listener only after commit. If sending fails, the publication stays incomplete and is
 * resubmitted (see {@code OutboxMaintenance}), so commands are neither sent for rolled-back
 * transactions nor lost after successful ones.
 *
 * <p>A resubmission can come long after the command was issued, e.g. once Kafka recovers from an
 * outage. By then the command may have been cancelled or timed out, and the user has seen it end.
 * So the relay sends only a command that is still {@code SENT} and has not expired (the timeout job
 * may not have marked it yet); anything else completes the publication without reaching the vehicle.
 * Nor does it send a {@code LOCK} after a newer {@code UNLOCK}, or the other way round: the retried
 * command would arrive last and undo what the user asked for last.
 *
 * <p>Not an {@code @ApplicationModuleListener}: that runs in a transaction, which would hold a
 * database connection for as long as Kafka takes to answer.
 */
@Component
class CommandKafkaRelay {

    private static final Logger log = LoggerFactory.getLogger(CommandKafkaRelay.class);

    private final CommandKafkaProducer producer;
    private final RemoteCommandRepository commandRepository;
    private final CommandService commandService;

    CommandKafkaRelay(CommandKafkaProducer producer, RemoteCommandRepository commandRepository, CommandService commandService) {
        this.producer = producer;
        this.commandRepository = commandRepository;
        this.commandService = commandService;
    }

    @Async(AsyncConfig.KAFKA_SENDS)
    @TransactionalEventListener
    void on(VehicleCommandEvent event) {
        producer.dispatchCommand(event, () -> isStillWanted(event));
    }

    private boolean isStillWanted(VehicleCommandEvent event) {
        CommandStatus status = commandRepository.findById(event.commandId())
                .map(RemoteCommand::getStatus)
                .orElse(null);
        if (status != CommandStatus.SENT) {
            log.warn("Not sending command [{}] to vehicle [{}]: it is {} now", event.commandId(), event.vehicleId(),
                    status == null ? "gone" : status);
            return false;
        }
        if (event.isExpired(Instant.now())) {
            log.warn("Not sending command [{}] to vehicle [{}]: it expired at {}", event.commandId(), event.vehicleId(),
                    event.expiresAt());
            return false;
        }
        return !commandService.cancelIfReplaced(event.commandId());
    }
}
