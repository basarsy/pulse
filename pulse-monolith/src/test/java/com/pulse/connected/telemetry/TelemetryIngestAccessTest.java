package com.pulse.connected.telemetry;

import com.pulse.connected.AbstractIntegrationTest;
import com.pulse.connected.auth.Role;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Vehicles report telemetry over Kafka. The HTTP endpoint is an operator tool: an owner or family
 * member must not be able to overwrite a car's readings or keep a silent car looking online.
 */
class TelemetryIngestAccessTest extends AbstractIntegrationTest {

    private static final String VALID = """
            {"batteryOrFuelLevel":80.5,"odometerKm":12000,"engineTempC":40,"lat":48.1,"lng":11.6}
            """;

    private ResultActions ingest(String token, String vehicleId, String body) throws Exception {
        return mvc.perform(post("/api/v1/vehicles/{id}/telemetry", vehicleId)
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    @Test
    void ownerCannotPostTelemetryForOwnVehicle() throws Exception {
        String owner = registerAndGetToken("owner");
        String vehicleId = createVehicle(owner);

        ingest(owner, vehicleId, VALID).andExpect(status().isForbidden());
    }

    @Test
    void systemAdminCanPostTelemetry() throws Exception {
        String vehicleId = createVehicle(registerAndGetToken("owner"));

        ingest(tokenFor(Role.SYSTEM_ADMIN), vehicleId, VALID).andExpect(status().isAccepted());
    }

    @Test
    void emptyReadingIsRejected() throws Exception {
        String vehicleId = createVehicle(registerAndGetToken("owner"));

        ingest(tokenFor(Role.SYSTEM_ADMIN), vehicleId, "{}").andExpect(status().isBadRequest());
    }

    @Test
    void outOfRangeReadingIsRejected() throws Exception {
        String vehicleId = createVehicle(registerAndGetToken("owner"));
        String body = VALID.replace("80.5", "150").replace("48.1", "91");

        ingest(tokenFor(Role.SYSTEM_ADMIN), vehicleId, body).andExpect(status().isBadRequest());
    }
}
