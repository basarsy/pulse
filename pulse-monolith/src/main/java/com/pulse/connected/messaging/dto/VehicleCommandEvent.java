package com.pulse.connected.messaging.dto;

import com.pulse.connected.domain.CommandType;

import java.time.Instant;
import java.util.UUID;

/**
 * A command for a vehicle.
 *
 * @param expiresAt the vehicle must not execute the command after this: by then the user has been told
 *                  it timed out. Checking it here can't be enough, since a message can wait in Kafka.
 *                  Null on events recorded before the field existed.
 */
public record VehicleCommandEvent(
        UUID commandId,
        UUID vehicleId,
        CommandType type,
        Instant issuedAt,
        Instant expiresAt,
        String idempotencyKey) {

    public boolean isExpired(Instant now) {
        return expiresAt != null && !now.isBefore(expiresAt);
    }
}
