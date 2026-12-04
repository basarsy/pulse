package com.pulse.connected.auth;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.ResultActions;
import com.pulse.connected.AbstractIntegrationTest;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class RefreshTokenFlowTest extends AbstractIntegrationTest {

    @Autowired
    private JdbcTemplate jdbc;

    private ResultActions send(String path, String refreshToken) throws Exception {
        return mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON)
                .content("{\"refreshToken\":\"%s\"}".formatted(refreshToken)));
    }

    private JsonNode refresh(String refreshToken) throws Exception {
        String body = send("/api/v1/auth/refresh", refreshToken).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return json.readTree(body);
    }

    private void expectRefreshRejected(String refreshToken) throws Exception {
        send("/api/v1/auth/refresh", refreshToken)
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message", is("Invalid or expired refresh token")));
    }

    @Test
    void refresh_ReturnsANewRefreshToken_AndTheOldOneStopsWorking() throws Exception {
        String a = register(uniqueEmail("rotate")).get("refreshToken").asText();

        String b = refresh(a).get("refreshToken").asText();
        assertThat(b).isNotEqualTo(a);

        expectRefreshRejected(a); // within the grace window: rejected, but the session survives
        refresh(b);
    }

    @Test
    void reusingAnOldToken_RevokesTheWholeSession() throws Exception {
        String a = register(uniqueEmail("reuse")).get("refreshToken").asText();
        String b = refresh(a).get("refreshToken").asText();

        int updated = jdbc.update("UPDATE refresh_tokens SET replaced_at = replaced_at - interval '11 seconds' WHERE token_hash = ?",
                hash(a));
        assertThat(updated).isEqualTo(1);

        expectRefreshRejected(a);
        expectRefreshRejected(b);
    }

    @Test
    void logout_RevokesTheSession() throws Exception {
        String token = register(uniqueEmail("logout")).get("refreshToken").asText();

        send("/api/v1/auth/logout", token).andExpect(status().isNoContent());

        expectRefreshRejected(token);
    }

    @Test
    void logout_WithUnknownToken_Is204() throws Exception {
        send("/api/v1/auth/logout", "never-issued").andExpect(status().isNoContent());
    }

    @Test
    void refresh_WithAnOldJwtStyleOrGarbageToken_Is401() throws Exception {
        expectRefreshRejected("not-a-token");
        expectRefreshRejected("eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.c2lnbmF0dXJl");
    }

    private static String hash(String raw) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8)));
    }
}
