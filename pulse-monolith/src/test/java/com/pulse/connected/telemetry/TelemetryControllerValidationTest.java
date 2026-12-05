package com.pulse.connected.telemetry;

import com.pulse.connected.common.GlobalExceptionHandler;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.UUID;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Paging parameters PageRequest would reject are a client mistake: 400 before the service runs, not a 500. */
class TelemetryControllerValidationTest {

    private final TelemetryService service = mock(TelemetryService.class);

    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new TelemetryController(service))
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();

    @Test
    void zeroPageSize_Is400() throws Exception {
        mvc.perform(get("/api/v1/vehicles/{id}/telemetry/history", UUID.randomUUID()).param("size", "0"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }

    @Test
    void pageSizeAboveLimit_Is400() throws Exception {
        mvc.perform(get("/api/v1/vehicles/{id}/telemetry/history", UUID.randomUUID()).param("size", "201"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }

    @Test
    void negativePage_Is400() throws Exception {
        mvc.perform(get("/api/v1/vehicles/{id}/telemetry/history", UUID.randomUUID()).param("page", "-1"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }
}
