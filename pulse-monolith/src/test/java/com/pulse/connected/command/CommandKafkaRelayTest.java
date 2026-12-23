package com.pulse.connected.command;

import com.pulse.connected.domain.CommandStatus;
import com.pulse.connected.domain.CommandType;
import com.pulse.connected.messaging.dto.VehicleCommandEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CommandKafkaRelayTest {

    @Mock
    private CommandKafkaProducer producer;

    @Mock
    private RemoteCommandRepository commandRepository;

    @Mock
    private CommandService commandService;

    private CommandKafkaRelay relay;
    private VehicleCommandEvent event;

    @BeforeEach
    void setUp() {
        relay = new CommandKafkaRelay(producer, commandRepository, commandService);
        event = unlockExpiring(Instant.now().plusSeconds(60));
    }

    @Test
    void sendsCommandThatIsStillWaitingToBeSent() {
        when(commandRepository.findById(event.commandId())).thenReturn(Optional.of(commandIn(CommandStatus.SENT)));

        assertThat(relayWouldSend(event)).isTrue();
    }

    // A publication retried after a Kafka outage must not deliver a command the user already saw end.
    @ParameterizedTest
    @EnumSource(value = CommandStatus.class, names = "SENT", mode = EnumSource.Mode.EXCLUDE)
    void skipsCommandThatMovedOnBeforeItCouldBeSent(CommandStatus status) {
        when(commandRepository.findById(event.commandId())).thenReturn(Optional.of(commandIn(status)));

        assertThat(relayWouldSend(event)).isFalse();
    }

    // The timeout job runs every 30 s, so an expired command can still be SENT.
    @Test
    void skipsExpiredCommandThatIsNotMarkedTimedOutYet() {
        VehicleCommandEvent expired = unlockExpiring(Instant.now().minusMillis(1));
        when(commandRepository.findById(expired.commandId())).thenReturn(Optional.of(commandIn(CommandStatus.SENT)));

        assertThat(relayWouldSend(expired)).isFalse();
    }

    @Test
    void skipsCommandThatNoLongerExists() {
        when(commandRepository.findById(event.commandId())).thenReturn(Optional.empty());

        assertThat(relayWouldSend(event)).isFalse();
    }

    @Test
    void skipsCommandReplacedByItsOpposite() {
        when(commandRepository.findById(event.commandId())).thenReturn(Optional.of(commandIn(CommandStatus.SENT)));
        when(commandService.cancelIfReplaced(event.commandId())).thenReturn(true);

        assertThat(relayWouldSend(event)).isFalse();
    }

    // The attempts of one send can take half a minute, enough for the user to change their mind.
    @Test
    void asksAgainBeforeEachRetry() {
        when(commandRepository.findById(event.commandId())).thenReturn(Optional.of(commandIn(CommandStatus.SENT)));
        when(commandService.cancelIfReplaced(event.commandId())).thenReturn(false, true);

        BooleanSupplier stillWanted = checkGivenToProducer(event);

        assertThat(stillWanted.getAsBoolean()).isTrue();
        assertThat(stillWanted.getAsBoolean()).isFalse();
    }

    private boolean relayWouldSend(VehicleCommandEvent event) {
        return checkGivenToProducer(event).getAsBoolean();
    }

    private BooleanSupplier checkGivenToProducer(VehicleCommandEvent event) {
        relay.on(event);
        ArgumentCaptor<BooleanSupplier> check = ArgumentCaptor.forClass(BooleanSupplier.class);
        verify(producer).dispatchCommand(eq(event), check.capture());
        return check.getValue();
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
