package com.pulse.connected.vehicle;

import com.fasterxml.jackson.databind.JsonNode;
import com.pulse.connected.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class VehicleClaimTest extends AbstractIntegrationTest {

    @Autowired
    private JdbcTemplate jdbc;

    private static final String CODE_FORMAT = "^[0-9A-HJKMNP-TV-Z]{4}-[0-9A-HJKMNP-TV-Z]{4}$";
    private static final String INVALID = "Invalid VIN or claim code";

    private record Registered(String vin, String code, String vehicleId) {}

    private static String newVin() {
        return ("WBA" + UUID.randomUUID().toString().replace("-", "")).substring(0, 17).toUpperCase();
    }

    private Registered registerByStaff() throws Exception {
        String vin = newVin();
        String response = mvc.perform(post("/api/v1/vehicles")
                        .header("Authorization", "Bearer " + staffToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"vin\":\"%s\",\"model\":\"BMW iX\",\"modelYear\":2026}".formatted(vin)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        JsonNode body = json.readTree(response);
        return new Registered(vin, body.get("claimCode").asText(), body.get("vehicle").get("id").asText());
    }

    private MvcResult claim(String token, String vin, String code) throws Exception {
        return mvc.perform(post("/api/v1/vehicles/claim")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"vin\":\"%s\",\"claimCode\":\"%s\"}".formatted(vin, code)))
                .andReturn();
    }

    private void claimRejected(String token, String vin, String code) throws Exception {
        MvcResult result = claim(token, vin, code);
        assertThat(result.getResponse().getStatus()).isEqualTo(400);
        assertThat(json.readTree(result.getResponse().getContentAsString()).get("message").asText()).isEqualTo(INVALID);
    }

    @Test
    void staffRegistersAnUnownedVehicleAndGetsACode() throws Exception {
        String vin = newVin();
        mvc.perform(post("/api/v1/vehicles")
                        .header("Authorization", "Bearer " + staffToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"vin\":\"%s\",\"model\":\"BMW iX\",\"modelYear\":2026}".formatted(vin)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.vehicle.vin").value(vin))
                .andExpect(jsonPath("$.vehicle.ownerId").doesNotExist())
                .andExpect(jsonPath("$.claimCode").value(org.hamcrest.Matchers.matchesPattern(CODE_FORMAT)));
    }

    @Test
    void ownerCannotRegisterVehicles() throws Exception {
        mvc.perform(post("/api/v1/vehicles")
                        .header("Authorization", "Bearer " + registerAndGetToken("owner"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"vin\":\"WBA00000000000001\",\"model\":\"BMW iX\",\"modelYear\":2026}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void ownerClaimsWithVinAndCode() throws Exception {
        Registered reg = registerByStaff();
        JsonNode owner = register(uniqueEmail("claimer"));
        String token = owner.get("accessToken").asText();

        MvcResult result = claim(token, reg.vin(), reg.code());
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        JsonNode vehicle = json.readTree(result.getResponse().getContentAsString());
        assertThat(vehicle.get("id").asText()).isEqualTo(reg.vehicleId());
        assertThat(vehicle.get("ownerId").asText()).isEqualTo(owner.get("user").get("id").asText());

        String list = mvc.perform(get("/api/v1/vehicles").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(list).contains(reg.vehicleId());

        String detail = mvc.perform(get("/api/v1/vehicles/{id}", reg.vehicleId())
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(detail).doesNotContainIgnoringCase("claimCode").doesNotContainIgnoringCase("hash");
    }

    @Test
    void aCodeNeverTransfersAnOwnedVehicle() throws Exception {
        UUID vehicleId = UUID.fromString(createVehicle(registerAndGetToken("holder")));
        String vin = jdbc.queryForObject("SELECT vin FROM vehicles WHERE id = ?", String.class, vehicleId);
        jdbc.update("UPDATE vehicles SET claim_code_hash = ? WHERE id = ?", ClaimCodes.hashOf("7K2Q-M9XD"), vehicleId);
        UUID ownerBefore = jdbc.queryForObject("SELECT owner_id FROM vehicles WHERE id = ?", UUID.class, vehicleId);

        claimRejected(registerAndGetToken("thief"), vin, "7K2Q-M9XD");

        UUID ownerAfter = jdbc.queryForObject("SELECT owner_id FROM vehicles WHERE id = ?", UUID.class, vehicleId);
        assertThat(ownerAfter).isEqualTo(ownerBefore);
    }

    @Test
    void codeWorksOnce() throws Exception {
        Registered reg = registerByStaff();
        String first = registerAndGetToken("first");
        String second = registerAndGetToken("second");

        assertThat(claim(first, reg.vin(), reg.code()).getResponse().getStatus()).isEqualTo(200);
        claimRejected(first, reg.vin(), reg.code());
        claimRejected(second, reg.vin(), reg.code());
    }

    @Test
    void wrongCodeUnknownVinAndClaimedVehicleLookTheSame() throws Exception {
        Registered reg = registerByStaff();
        Registered claimed = registerByStaff();
        String token = registerAndGetToken("probe");
        String other = registerAndGetToken("other");
        assertThat(claim(other, claimed.vin(), claimed.code()).getResponse().getStatus()).isEqualTo(200);

        claimRejected(token, reg.vin(), "0000-0000");
        claimRejected(token, "WBAUNKNOWN0000000", reg.code());
        claimRejected(token, claimed.vin(), claimed.code());
    }

    @Test
    void codeIsForgivingAboutCaseSpacesAndDash() throws Exception {
        String token = registerAndGetToken("forgiving");

        Registered a = registerByStaff();
        assertThat(claim(token, a.vin(), a.code().toLowerCase()).getResponse().getStatus()).isEqualTo(200);

        Registered b = registerByStaff();
        String spaced = b.code().substring(0, 4) + "  " + b.code().substring(5) + " ";
        assertThat(claim(token, b.vin().toLowerCase(), spaced).getResponse().getStatus()).isEqualTo(200);

        Registered c = registerByStaff();
        assertThat(claim(token, c.vin(), c.code().replace("-", "")).getResponse().getStatus()).isEqualTo(200);
    }

    @Test
    void fiveFailedClaimsThrottleTheUser() throws Exception {
        Registered reg = registerByStaff();
        String token = registerAndGetToken("guesser");

        for (int i = 0; i < 5; i++) {
            claimRejected(token, reg.vin(), "0000-000" + i);
        }

        MvcResult sixth = claim(token, reg.vin(), reg.code());
        assertThat(sixth.getResponse().getStatus()).isEqualTo(429);
        long retryAfter = Long.parseLong(sixth.getResponse().getHeader("Retry-After"));
        assertThat(retryAfter).isBetween(1L, 900L);
        assertThat(json.readTree(sixth.getResponse().getContentAsString()).get("message").asText())
                .isEqualTo("Too many failed claim attempts. Try again later.");
    }

    @Test
    void concurrentClaimsOfOneVehicle_ExactlyOneWins() throws Exception {
        Registered reg = registerByStaff();
        JsonNode ownerA = register(uniqueEmail("race-a"));
        JsonNode ownerB = register(uniqueEmail("race-b"));
        String tokenA = ownerA.get("accessToken").asText();
        String tokenB = ownerB.get("accessToken").asText();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<MvcResult>> futures = List.of(tokenA, tokenB).stream().map(t -> pool.submit(() -> {
                ready.countDown();
                assertThat(go.await(30, TimeUnit.SECONDS)).isTrue();
                return claim(t, reg.vin(), reg.code());
            })).toList();
            assertThat(ready.await(30, TimeUnit.SECONDS)).isTrue();
            go.countDown();

            MvcResult resultA = futures.get(0).get(60, TimeUnit.SECONDS);
            MvcResult resultB = futures.get(1).get(60, TimeUnit.SECONDS);
            int statusA = resultA.getResponse().getStatus();
            int statusB = resultB.getResponse().getStatus();
            assertThat(List.of(statusA, statusB)).containsExactlyInAnyOrder(200, 400);

            String winnerToken = statusA == 200 ? tokenA : tokenB;
            String winnerId = (statusA == 200 ? ownerA : ownerB).get("user").get("id").asText();
            mvc.perform(get("/api/v1/vehicles/{id}", reg.vehicleId()).header("Authorization", "Bearer " + winnerToken))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.ownerId").value(winnerId));
        } finally {
            pool.shutdownNow();
        }
    }
}
