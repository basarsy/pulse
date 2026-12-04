package com.pulse.connected.websocket;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.messaging.SessionDisconnectEvent;

import org.assertj.core.api.InstanceOfAssertFactories;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class SessionExpiryTest {

    private static final CloseStatus EXPIRED = new CloseStatus(4001, "Access token expired");

    private ThreadPoolTaskScheduler scheduler;
    private WebSocketSessions sessions;
    private SessionExpiry expiry;

    @BeforeEach
    void setUp() {
        scheduler = new ThreadPoolTaskScheduler();
        scheduler.initialize();
        sessions = mock(WebSocketSessions.class);
        expiry = new SessionExpiry(sessions, scheduler);
    }

    @AfterEach
    void tearDown() {
        scheduler.shutdown();
    }

    @Test
    void closesTheSessionAtExpiry() {
        expiry.closeAt("s1", Instant.now().plusMillis(100));

        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> verify(sessions).close("s1", EXPIRED));
    }

    @Test
    void cancelledSessionIsNotClosed() throws InterruptedException {
        expiry.closeAt("s1", Instant.now().plusMillis(200));
        expiry.cancel("s1");

        Thread.sleep(600);

        verify(sessions, never()).close(anyString(), any());
    }

    @Test
    void reschedulingReplacesTheEarlierClose() throws InterruptedException {
        expiry.closeAt("s1", Instant.now().plusMillis(200));
        expiry.closeAt("s1", Instant.now().plusSeconds(60));

        Thread.sleep(600);
        verify(sessions, never()).close(anyString(), any());

        expiry.cancel("s1"); // the newer close is still tracked, so it can be cancelled
        assertThat(expiry).extracting("pending").asInstanceOf(InstanceOfAssertFactories.MAP).isEmpty();
    }

    @Test
    void disconnectEventCancels() throws InterruptedException {
        expiry.closeAt("s1", Instant.now().plusMillis(200));

        expiry.onDisconnect(new SessionDisconnectEvent(this, MessageBuilder.createMessage(new byte[0],
                new org.springframework.messaging.MessageHeaders(null)), "s1", CloseStatus.NORMAL));

        Thread.sleep(600);

        verify(sessions, never()).close(anyString(), any());
    }
}
