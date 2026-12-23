package com.pulse.connected.command;

import com.pulse.connected.domain.CommandStatus;
import com.pulse.connected.domain.CommandType;
import com.pulse.connected.messaging.dto.VehicleCommandEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CommandKafkaRelayTest {

    @Mock
    private CommandKafkaProducer producer;

    @Mock
    private RemoteCommandRepository commandRepository;

    private CommandKafkaRelay relay;
    private VehicleCommandEvent event;

    @BeforeEach
    void setUp() {
        relay = new CommandKafkaRelay(producer, commandRepository);
        event = unlockExpiring(Instant.now().plusSeconds(60));
    }

    @Test
    void sendsCommandThatIsStillWaitingToBeSent() {
        when(commandRepository.findById(event.commandId())).thenReturn(Optional.of(commandIn(CommandStatus.SENT)));

        relay.on(event);

        verify(producer).dispatchCommand(event);
    }

    // A publication retried after a Kafka outage must not deliver a command the user already saw end.
    @ParameterizedTest
    @EnumSource(value = CommandStatus.class, names = "SENT", mode = EnumSource.Mode.EXCLUDE)
    void skipsCommandThatMovedOnBeforeItCouldBeSent(CommandStatus status) {
        when(commandRepository.findById(event.commandId())).thenReturn(Optional.of(commandIn(status)));

        relay.on(event);

        verify(producer, never()).dispatchCommand(event);
    }

    // The timeout job runs every 30 s, so an expired command can still be SENT.
    @Test
    void skipsExpiredCommandThatIsNotMarkedTimedOutYet() {
        VehicleCommandEvent expired = unlockExpiring(Instant.now().minusMillis(1));
        when(commandRepository.findById(expired.commandId())).thenReturn(Optional.of(commandIn(CommandStatus.SENT)));

        relay.on(expired);

        verify(producer, never()).dispatchCommand(expired);
    }

    @Test
    void skipsCommandThatNoLongerExists() {
        when(commandRepository.findById(event.commandId())).thenReturn(Optional.empty());

        relay.on(event);

        verify(producer, never()).dispatchCommand(event);
    }

    private static VehicleCommandEvent unlockExpiring(Instant expiresAt) {
        return new VehicleCommandEvent(UUID.randomUUID(), UUID.randomUUID(), CommandType.UNLOCK, Instant.now(), expiresAt, null);
    }

    private static RemoteCommand commandIn(CommandStatus status) {
        RemoteCommand command = new RemoteCommand();
        command.setStatus(status);
        return command;
    }
}
