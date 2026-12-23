package com.pulse.connected.ota.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record CreateSoftwareVersionRequest(
        @NotBlank(message = "Version label is required")
        @Size(max = 50, message = "Version label must be at most 50 characters")
        String versionLabel,

        String releaseNotes,

        @NotBlank(message = "Checksum is required")
        @Size(max = 64, message = "Checksum must be at most 64 characters")
        String checksum,

        @NotBlank(message = "Package URL is required")
        @Size(max = 500, message = "Package URL must be at most 500 characters")
        String packageUrl,

        boolean mandatory) {
}
