package com.pulse.connected.vehicle.dto;

/** Returned once, at registration: the claim code cannot be retrieved afterwards. */
public record RegisteredVehicleResponse(VehicleResponse vehicle, String claimCode) {
}
