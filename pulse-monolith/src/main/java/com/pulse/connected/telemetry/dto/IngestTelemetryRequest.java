package com.pulse.connected.telemetry.dto;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;

/** A full reading: every field is written to the vehicle, so a missing one would erase its value. */
public record IngestTelemetryRequest(
        @NotNull @DecimalMin("0") @DecimalMax("100") Double batteryOrFuelLevel,
        @NotNull @DecimalMin("0") Double odometerKm,
        @NotNull @DecimalMin("-60") @DecimalMax("200") Double engineTempC,
        @NotNull @DecimalMin("-90") @DecimalMax("90") Double lat,
        @NotNull @DecimalMin("-180") @DecimalMax("180") Double lng) {
}
