package com.pulse.connected.auth;

import com.pulse.connected.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Password guessing is throttled per account: 5 failures in 15 minutes lock further attempts. */
class LoginThrottlingTest extends AbstractIntegrationTest {

    @Test
    void fiveFailures_LockTheAccount_EvenForTheRightPassword() throws Exception {
        String email = uniqueEmail("throttle");
        register(email);
        for (int i = 0; i < 5; i++) {
            attempt(email, "wrong-password").andExpect(status().isUnauthorized());
        }

        attempt(email, "secret123")
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", hasSecondsWithinWindow()))
                .andExpect(jsonPath("$.message").value("Too many failed sign-in attempts. Try again later."));
    }

    @Test
    void emailCase_DoesNotEscapeTheLimit() throws Exception {
        String email = uniqueEmail("throttle-case");
        register(email);
        for (int i = 0; i < 5; i++) {
            attempt(i % 2 == 0 ? email.toUpperCase() : email, "wrong-password").andExpect(status().isUnauthorized());
        }

        attempt(email, "secret123").andExpect(status().isTooManyRequests());
    }

    @Test
    void successfulSignIn_ClearsEarlierFailures() throws Exception {
        String email = uniqueEmail("throttle-reset");
        register(email);
        for (int i = 0; i < 4; i++) {
            attempt(email, "wrong-password").andExpect(status().isUnauthorized());
        }
        attempt(email, "secret123").andExpect(status().isOk());

        for (int i = 0; i < 4; i++) {
            attempt(email, "wrong-password").andExpect(status().isUnauthorized());
        }
        attempt(email, "secret123").andExpect(status().isOk());
    }

    /** Unknown emails are throttled the same way, so the response never reveals whether an account exists. */
    @Test
    void unknownEmail_IsThrottledLikeAKnownOne() throws Exception {
        String email = uniqueEmail("nobody");
        for (int i = 0; i < 5; i++) {
            attempt(email, "wrong-password").andExpect(status().isUnauthorized());
        }

        attempt(email, "wrong-password").andExpect(status().isTooManyRequests());
    }

    /** The attempt is counted before the slow password check, so a burst can't all slip under the limit. */
    @Test
    void parallelGuesses_GetNoMoreThanFiveTries() throws Exception {
        String email = uniqueEmail("throttle-burst");
        register(email);
        int guesses = 20;
        ExecutorService pool = Executors.newFixedThreadPool(guesses);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Integer>> statuses = new ArrayList<>();
            for (int i = 0; i < guesses; i++) {
                statuses.add(pool.submit(() -> {
                    start.await();
                    return attempt(email, "wrong-password").andReturn().getResponse().getStatus();
                }));
            }
            start.countDown();
            int tried = 0;
            for (Future<Integer> status : statuses) {
                if (status.get(60, TimeUnit.SECONDS) == 401) {
                    tried++;
                }
            }
            assertThat(tried).isLessThanOrEqualTo(5);
        } finally {
            pool.shutdownNow();
        }
    }

    /** bcrypt ignores everything past 72 bytes, so the limit is in UTF-8 bytes, not characters. */
    @Test
    void registration_RejectsPasswordsOver72Bytes() throws Exception {
        String password = "é".repeat(40); // 40 characters, 80 bytes
        mvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","password":"%s","fullName":"Long Password"}
                                """.formatted(uniqueEmail("long"), password)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void registration_RejectsPasswordsShorterThan8() throws Exception {
        mvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","password":"1234567","fullName":"Short Password"}
                                """.formatted(uniqueEmail("short"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.details[0]").value("password: Password must be 8 to 72 characters"));
    }

    private ResultActions attempt(String email, String password) throws Exception {
        return mvc.perform(post("/api/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"%s\",\"password\":\"%s\"}".formatted(email, password)));
    }

    private static org.hamcrest.Matcher<String> hasSecondsWithinWindow() {
        return new org.hamcrest.TypeSafeMatcher<>() {
            @Override
            protected boolean matchesSafely(String value) {
                return allOf(greaterThan(0L), lessThanOrEqualTo(900L)).matches(Long.parseLong(value));
            }

            @Override
            public void describeTo(org.hamcrest.Description description) {
                description.appendText("seconds in (0, 900]");
            }
        };
    }
}
