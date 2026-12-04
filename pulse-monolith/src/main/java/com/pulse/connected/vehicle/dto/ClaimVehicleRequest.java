package com.pulse.connected.vehicle.dto;

import jakarta.validation.constraints.NotBlank;

public record ClaimVehicleRequest(
        @NotBlank(message = "VIN is required")
        String vin,

        @NotBlank(message = "Claim code is required")
        String claimCode) {
}
