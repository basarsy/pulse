package com.pulse.connected.auth.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Public self-registration payload. Deliberately has no roles: every self-registered
 * account is an OWNER, and elevated roles must never be grantable by the caller.
 */
public record RegisterRequest(
        @NotBlank(message = "Email is required")
        @Email(message = "Invalid email format")
        String email,

        @NotBlank(message = "Password is required")
        @Size(min = 8, max = 72, message = "Password must be 8 to 72 characters")
        @MaxUtf8Bytes(value = 72, message = "Password is too long: accented letters and symbols count as more than one character")
        String password,

        @NotBlank(message = "Full name is required")
        String fullName) {
}
