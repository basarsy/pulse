package com.pulse.connected.common;

import com.pulse.connected.common.exception.BadRequestException;
import com.pulse.connected.common.exception.ConflictException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class GlobalExceptionHandlerTest {

    @RestController
    static class TestController {
        @PostMapping("/conflict")
        void conflict() {
            throw new ObjectOptimisticLockingFailureException("RemoteCommand", "id");
        }

        @PostMapping("/constraint")
        void constraint() {
            throw new DataIntegrityViolationException("duplicate key value violates unique constraint \"users_email_key\"");
        }

        @GetMapping("/things/{id}")
        String thing(@PathVariable UUID id) {
            return id.toString();
        }

        @GetMapping("/search")
        String search(@RequestParam String q) {
            return q;
        }

        @PostMapping(value = "/json", consumes = MediaType.APPLICATION_JSON_VALUE)
        void json(@RequestBody Map<String, Object> body) {
        }

        @PostMapping("/library-bug")
        void libraryBug() {
            throw new IllegalArgumentException("secret-detail from inside a library");
        }

        @PostMapping("/state-bug")
        void stateBug() {
            throw new IllegalStateException("secret-detail from inside a library");
        }

        @PostMapping("/bad-request")
        void badRequest() {
            throw new BadRequestException("User is already the owner of this vehicle");
        }

        @PostMapping("/invalid-transition")
        void invalidTransition() {
            throw new ConflictException("Cannot pause campaign in status: COMPLETED");
        }
    }

    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new TestController())
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();

    /** E.g. a cancel that lost the race against the vehicle's result: the client should re-read. */
    @Test
    void concurrentModification_IsConflictNotServerError() throws Exception {
        mvc.perform(post("/conflict")).andExpect(status().isConflict());
    }

    /** E.g. two registrations of one email racing past the existence check: 409, no SQL in the body. */
    @Test
    void constraintViolation_IsConflictWithoutDetails() throws Exception {
        mvc.perform(post("/constraint"))
                .andExpect(status().isConflict())
                .andExpect(content().string(not(containsString("users_email_key"))));
    }

    @Test
    void malformedPathUuid_Is400WithoutConversionInternals() throws Exception {
        mvc.perform(get("/things/not-a-uuid"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Bad Request"))
                .andExpect(jsonPath("$.message").value("Invalid value for parameter 'id'"))
                .andExpect(content().string(not(containsString("java."))));
    }

    @Test
    void wrongMethod_Is405WithAllowHeader() throws Exception {
        mvc.perform(get("/conflict"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(header().string("Allow", containsString("POST")))
                .andExpect(jsonPath("$.status").value(405))
                .andExpect(jsonPath("$.message").value("Method Not Allowed"));
    }

    @Test
    void unsupportedContentType_Is415() throws Exception {
        mvc.perform(post("/json").contentType(MediaType.TEXT_PLAIN).content("hi"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.status").value(415));
    }

    @Test
    void missingRequiredParam_Is400() throws Exception {
        mvc.perform(get("/search"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));
    }

    /** Exceptions thrown by our own code or libraries are bugs: logged 500, message never returned. */
    @Test
    void unexpectedIllegalArgument_Is500WithoutItsMessage() throws Exception {
        mvc.perform(post("/library-bug"))
                .andExpect(status().isInternalServerError())
                .andExpect(content().string(not(containsString("secret-detail"))));
    }

    @Test
    void unexpectedIllegalState_Is500WithoutItsMessage() throws Exception {
        mvc.perform(post("/state-bug"))
                .andExpect(status().isInternalServerError())
                .andExpect(content().string(not(containsString("secret-detail"))));
    }

    @Test
    void badRequestException_Is400WithItsMessage() throws Exception {
        mvc.perform(post("/bad-request"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("User is already the owner of this vehicle"));
    }

    @Test
    void conflictException_Is409WithItsMessage() throws Exception {
        mvc.perform(post("/invalid-transition"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("Cannot pause campaign in status: COMPLETED"));
    }
}
