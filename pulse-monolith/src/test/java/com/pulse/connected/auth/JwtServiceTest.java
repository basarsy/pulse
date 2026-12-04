package com.pulse.connected.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class JwtServiceTest {

    private static final String SECRET = "test-secret-key-that-is-at-least-32-bytes-long!!";

    private final JwtService jwtService = new JwtService(SECRET, 60_000);

    private User user() {
        User user = new User();
        user.setId(UUID.randomUUID());
        user.setEmail("driver@pulse.test");
        user.setFullName("Test Driver");
        user.setRoles(Set.of(Role.OWNER));
        return user;
    }

    @Test
    void accessToken_IsAcceptedAsAccessToken() {
        User user = user();
        String token = jwtService.generateAccessToken(user);

        assertThat(jwtService.parseAccessToken(token)).contains(user.getId());
    }

    @Test
    void verifyAccessToken_ReturnsTheTokensExpiry() throws Exception {
        String token = jwtService.generateAccessToken(user());
        String payload = new String(Base64.getUrlDecoder().decode(token.split("\\.")[1]), StandardCharsets.UTF_8);
        long exp = new ObjectMapper().readTree(payload).get("exp").asLong();

        assertThat(jwtService.verifyAccessToken(token)).get()
                .extracting(JwtService.AccessToken::expiresAt).isEqualTo(Instant.ofEpochSecond(exp));
    }

    @Test
    void tokenSignedWithAnotherKey_IsRejected() {
        JwtService other = new JwtService("another-secret-key-that-is-also-32-bytes-long!", 60_000);
        String foreignToken = other.generateAccessToken(user());

        assertThat(jwtService.parseAccessToken(foreignToken)).isEmpty();
    }

    @Test
    void garbageToken_IsRejected() {
        assertThat(jwtService.parseAccessToken("not-a-jwt")).isEmpty();
    }
}
