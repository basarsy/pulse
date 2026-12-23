package com.pulse.connected;

import com.pulse.connected.auth.dto.LoginRequest;
import com.pulse.connected.auth.dto.RefreshTokenRequest;
import com.pulse.connected.auth.dto.RegisterRequest;
import com.pulse.connected.ota.dto.CreateCampaignRequest;
import com.pulse.connected.ota.dto.CreateSoftwareVersionRequest;
import com.pulse.connected.vehicle.dto.AuthorizeUserRequest;
import com.pulse.connected.vehicle.dto.CreateVehicleRequest;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/**
 * The constraints on request records must still reach Bean Validation: each valid request has no
 * violations, and breaking one field reports exactly that field's message.
 * (CreateCampaignRequest's other fields and IssueCommandRequest have their own tests.)
 */
class RequestValidationTest {

    private static final String VIN = "WVWZZZ1JZXW000001";
    /** 256 characters, and valid otherwise: every part of the domain is at most 63 long. */
    private static final String LONG_EMAIL = "a".repeat(62) + "@" + ("b".repeat(63) + ".").repeat(3) + "c";

    private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

    static Stream<Arguments> validRequests() {
        return Stream.of(
                Arguments.of(new LoginRequest("a@example.com", "secret")),
                Arguments.of(new RefreshTokenRequest("refresh-token")),
                Arguments.of(new RegisterRequest("a@example.com", "secret12", "Ada Lovelace")),
                Arguments.of(new AuthorizeUserRequest("family@example.com")),
                Arguments.of(new CreateVehicleRequest(VIN, "Model X", 2024)),
                Arguments.of(new CreateSoftwareVersionRequest("v2.1.0", null, "sha256:abc", "https://example.com/v.bin", false)));
    }

    static Stream<Arguments> invalidRequests() {
        return Stream.of(
                Arguments.of(new LoginRequest("not-an-email", "secret"), "email", "Invalid email format"),
                Arguments.of(new LoginRequest("a@example.com", " "), "password", "Password is required"),
                Arguments.of(new RefreshTokenRequest(""), "refreshToken", "Refresh token is required"),
                Arguments.of(new RegisterRequest("a@example.com", "1234567", "Ada"), "password", "Password must be 8 to 72 characters"),
                Arguments.of(new RegisterRequest("a@example.com", "x".repeat(73), "Ada"), "password", "Password must be 8 to 72 characters"),
                Arguments.of(new RegisterRequest("a@example.com", "é".repeat(40), "Ada"), "password",
                        "Password is too long: accented letters and symbols count as more than one character"),
                Arguments.of(new RegisterRequest("a@example.com", "secret12", null), "fullName", "Full name is required"),
                Arguments.of(new AuthorizeUserRequest("nope"), "userEmail", "Invalid email format"),
                Arguments.of(new CreateVehicleRequest("SHORTVIN", "Model X", 2024), "vin", "VIN must be exactly 17 characters"),
                Arguments.of(new CreateVehicleRequest(VIN, "Model X", 1800), "modelYear", "Invalid model year"),
                Arguments.of(new CreateVehicleRequest(VIN, "Model X", null), "modelYear", "Model year is required"),
                Arguments.of(new CreateSoftwareVersionRequest("v2.1.0", null, "", "https://example.com/v.bin", false), "checksum", "Checksum is required"),
                // Longer than the column: used to reach the database and come back as a 409.
                Arguments.of(new RegisterRequest("a@example.com", "secret12", "x".repeat(256)), "fullName", "Full name must be at most 255 characters"),
                Arguments.of(new RegisterRequest(LONG_EMAIL, "secret12", "Ada"), "email", "Email must be at most 255 characters"),
                Arguments.of(new CreateVehicleRequest(VIN, "x".repeat(101), 2024), "model", "Model must be at most 100 characters"),
                Arguments.of(new CreateSoftwareVersionRequest("x".repeat(51), null, "abc", "https://example.com/v.bin", false), "versionLabel",
                        "Version label must be at most 50 characters"),
                Arguments.of(new CreateSoftwareVersionRequest("v2", null, "x".repeat(65), "https://example.com/v.bin", false), "checksum",
                        "Checksum must be at most 64 characters"),
                Arguments.of(new CreateSoftwareVersionRequest("v2", null, "abc", "x".repeat(501), false), "packageUrl",
                        "Package URL must be at most 500 characters"),
                Arguments.of(new CreateCampaignRequest(UUID.randomUUID(), "x".repeat(101), null, null), "targetModel",
                        "Target model must be at most 100 characters"));
    }

    @ParameterizedTest
    @MethodSource("validRequests")
    void validRequest_hasNoViolations(Object request) {
        assertThat(validator.validate(request)).isEmpty();
    }

    @ParameterizedTest
    @MethodSource("invalidRequests")
    void invalidField_isReported(Object request, String field, String message) {
        assertThat(validator.validate(request))
                .extracting(v -> v.getPropertyPath().toString(), ConstraintViolation::getMessage)
                .containsExactly(tuple(field, message));
    }
}
