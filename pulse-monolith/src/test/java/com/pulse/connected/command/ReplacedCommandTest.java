package com.pulse.connected.command;

import com.pulse.connected.AbstractIntegrationTest;
import com.pulse.connected.auth.Role;
import com.pulse.connected.auth.User;
import com.pulse.connected.auth.UserRepository;
import com.pulse.connected.domain.CommandStatus;
import com.pulse.connected.domain.CommandType;
import com.pulse.connected.domain.ConnectivityState;
import com.pulse.connected.vehicle.Vehicle;
import com.pulse.connected.vehicle.VehicleRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Which newer commands stop an older one from being sent, against real Postgres; rolled back. */
@Transactional
class ReplacedCommandTest extends AbstractIntegrationTest {

    @Autowired
    private UserRepository users;

    @Autowired
    private VehicleRepository vehicles;

    @Autowired
    private RemoteCommandRepository commands;

    @Autowired
    private CommandService service;

    private User owner;
    private Vehicle vehicle;

    @BeforeEach
    void setUp() {
        owner = users.save(User.builder().email(uniqueEmail("replaced")).passwordHash("not-a-real-hash")
                .fullName("Replaced Test").roles(Set.of(Role.OWNER)).build());
        vehicle = saveVehicle();
    }

    @ParameterizedTest
    @CsvSource({
            "LOCK,   UNLOCK,       SENT,         true",
            "LOCK,   UNLOCK,       ACKNOWLEDGED, true",
            "UNLOCK, LOCK,         COMPLETED,    true",
            "LOCK,   UNLOCK,       PENDING,      false",
            "LOCK,   UNLOCK,       CANCELLED,    false",
            "LOCK,   UNLOCK,       FAILED,       false",
            "LOCK,   LOCK,         SENT,         false",
            "LOCK,   FLASH_LIGHTS, SENT,         false"})
    void olderCommandIsReplacedOnlyByItsOppositeSentLater(CommandType older, CommandType newer, CommandStatus newerStatus,
                                                          boolean replaced) throws Exception {
        RemoteCommand first = save(vehicle, older, CommandStatus.SENT);
        Thread.sleep(5);
        RemoteCommand second = save(vehicle, newer, newerStatus);

        assertThat(service.cancelIfReplaced(first.getId())).isEqualTo(replaced);
        assertThat(first.getStatus()).isEqualTo(replaced ? CommandStatus.CANCELLED : CommandStatus.SENT);

        // The newer one always goes out.
        assertThat(service.cancelIfReplaced(second.getId())).isFalse();
    }

    @Test
    void anotherVehiclesCommandDoesNotReplaceIt() throws Exception {
        RemoteCommand lock = save(vehicle, CommandType.LOCK, CommandStatus.SENT);
        Thread.sleep(5);
        save(saveVehicle(), CommandType.UNLOCK, CommandStatus.SENT);

        assertThat(service.cancelIfReplaced(lock.getId())).isFalse();
    }

    private RemoteCommand save(Vehicle target, CommandType type, CommandStatus status) {
        return commands.saveAndFlush(RemoteCommand.builder().vehicle(target).issuedBy(owner).type(type).status(status).build());
    }

    private Vehicle saveVehicle() {
        String vin = ("WBA" + UUID.randomUUID().toString().replace("-", "")).substring(0, 17).toUpperCase();
        return vehicles.saveAndFlush(Vehicle.builder().vin(vin).model("BMW iX xDrive50").modelYear(2026).owner(owner)
                .connectivityState(ConnectivityState.OFFLINE).currentSoftwareVersion("1.0.0").build());
    }
}
