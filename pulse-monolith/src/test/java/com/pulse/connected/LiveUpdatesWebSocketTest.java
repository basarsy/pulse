package com.pulse.connected;

import com.pulse.connected.auth.JwtService;
import com.pulse.connected.auth.User;
import com.pulse.connected.auth.UserRepository;
import com.pulse.connected.websocket.LiveUpdates;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.MediaType;
import org.springframework.messaging.converter.JacksonJsonMessageConverter;
import org.springframework.messaging.simp.stomp.StompFrameHandler;
import org.springframework.messaging.simp.stomp.StompHeaders;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandlerAdapter;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import org.springframework.web.socket.messaging.WebSocketStompClient;

import java.lang.reflect.Type;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Real STOMP clients over a real WebSocket: live command updates reach the vehicle's owner, and
 * unauthenticated or unauthorised clients are rejected.
 */
class LiveUpdatesWebSocketTest extends AbstractIntegrationTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    @LocalServerPort
    private int port;

    private final List<StompSession> sessions = new ArrayList<>();

    @AfterEach
    void disconnect() {
        sessions.stream().filter(StompSession::isConnected).forEach(StompSession::disconnect);
    }

    @Test
    void connectWithoutTokenIsRejected() {
        assertThatThrownBy(() -> connect(null)).isInstanceOf(ExecutionException.class);
    }

    @Test
    void connectWithRefreshTokenIsRejected() throws Exception {
        String refreshToken = register(uniqueEmail("ws-refresh")).get("refreshToken").asText();

        assertThatThrownBy(() -> connect(refreshToken)).isInstanceOf(ExecutionException.class);
    }

    @Test
    void ownerReceivesLiveCommandUpdatesForTheirVehicle() throws Exception {
        String token = registerAndGetToken("ws-owner");
        String vehicleId = createVehicle(token);

        BlockingQueue<Map<String, Object>> updates = new LinkedBlockingQueue<>();
        connect(token).subscribe("/topic/vehicles/" + vehicleId + "/commands", collectInto(updates));
        awaitOnline(token, vehicleId);

        mvc.perform(post("/api/v1/vehicles/{id}/commands", vehicleId)
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"type\":\"LOCK\"}"))
                .andExpect(status().isAccepted());

        List<Object> statuses = new ArrayList<>();
        await().atMost(TIMEOUT).untilAsserted(() -> {
            Map<String, Object> update = updates.poll(100, TimeUnit.MILLISECONDS);
            if (update != null) {
                statuses.add(update.get("status"));
            }
            assertThat(statuses).contains("COMPLETED");
        });
    }

    @Autowired
    private LiveUpdates liveUpdates;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void updatePublishedInARolledBackTransaction_NeverReachesTheBrowser() throws Exception {
        String token = registerAndGetToken("ws-rollback");
        String vehicleId = createVehicle(token);
        String topic = "/topic/vehicles/" + vehicleId + "/commands";
        BlockingQueue<Map<String, Object>> updates = new LinkedBlockingQueue<>();
        connect(token).subscribe(topic, collectInto(updates));
        TransactionTemplate tx = new TransactionTemplate(transactionManager);

        // The subscription is live once a committed update gets through.
        await().atMost(TIMEOUT).until(() -> {
            tx.executeWithoutResult(status -> liveUpdates.publish(topic, Map.of("step", "ready")));
            return updates.poll(200, TimeUnit.MILLISECONDS) != null;
        });

        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            liveUpdates.publish(topic, Map.of("step", "rolled-back"));
            throw new IllegalStateException("commit fails");
        })).isInstanceOf(IllegalStateException.class);
        tx.executeWithoutResult(status -> liveUpdates.publish(topic, Map.of("step", "committed")));

        // Late "ready" messages may still arrive; everything up to "committed" must skip "rolled-back".
        List<Object> steps = new ArrayList<>();
        await().atMost(TIMEOUT).untilAsserted(() -> {
            Map<String, Object> update = updates.poll(100, TimeUnit.MILLISECONDS);
            if (update != null) {
                steps.add(update.get("step"));
            }
            assertThat(steps).contains("committed");
        });
        assertThat(steps).doesNotContain("rolled-back");
    }

    @Test
    void userCannotSubscribeToAnotherOwnersVehicle() throws Exception {
        String ownerToken = registerAndGetToken("ws-owner");
        String vehicleId = createVehicle(ownerToken);
        String strangerToken = registerAndGetToken("ws-stranger");

        StompSession stranger = connect(strangerToken);
        BlockingQueue<Map<String, Object>> leaked = new LinkedBlockingQueue<>();
        stranger.subscribe("/topic/vehicles/" + vehicleId + "/commands", collectInto(leaked));

        // The server answers a forbidden SUBSCRIBE with an ERROR frame and closes the session.
        await().atMost(TIMEOUT).until(() -> !stranger.isConnected());
        assertThat(leaked).isEmpty();
    }

    @Test
    void ownerCannotSubscribeToRolloutTopics() throws Exception {
        StompSession owner = connect(registerAndGetToken("ws-owner"));

        owner.subscribe("/topic/rollouts/*", collectInto(new LinkedBlockingQueue<>()));

        await().atMost(TIMEOUT).until(() -> !owner.isConnected());
    }

    @Autowired
    private UserRepository userRepository;

    @Test
    void sessionIsClosedWith4001WhenItsAccessTokenExpires() throws Exception {
        String email = uniqueEmail("ws-expiry");
        register(email);
        User user = userRepository.findByEmail(email).orElseThrow();
        // JWT expiry has one-second resolution, so this token has 3-4 s left.
        String shortLived = new JwtService("integration-test-secret-key-at-least-32-bytes", 4000)
                .generateAccessToken(user);

        // A raw WebSocket client: the STOMP client does not expose the close code.
        BlockingQueue<String> frames = new LinkedBlockingQueue<>();
        CompletableFuture<CloseStatus> closed = new CompletableFuture<>();
        WebSocketSession socket = new StandardWebSocketClient().execute(new TextWebSocketHandler() {
            @Override
            protected void handleTextMessage(WebSocketSession session, TextMessage message) {
                frames.add(message.getPayload());
            }

            @Override
            public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
                closed.complete(status);
            }
        }, "ws://localhost:{port}/ws-pulse/websocket", port).get(10, TimeUnit.SECONDS);
        socket.sendMessage(new TextMessage(
                "CONNECT\naccept-version:1.2\nheart-beat:0,0\nAuthorization:Bearer " + shortLived + "\n\n\0"));

        assertThat(frames.poll(10, TimeUnit.SECONDS)).startsWith("CONNECTED");
        CloseStatus status = closed.get(15, TimeUnit.SECONDS);
        assertThat(status.getCode()).isEqualTo(4001);
    }

    // Without heartbeats a quiet connection carries nothing, and nginx closes it after 60 s.
    @Test
    void quietConnectionGetsHeartbeats_AndTheBrowserNeedNotSendAny() throws Exception {
        BlockingQueue<String> frames = new LinkedBlockingQueue<>();
        WebSocketSession socket = new StandardWebSocketClient().execute(new TextWebSocketHandler() {
            @Override
            protected void handleTextMessage(WebSocketSession session, TextMessage message) {
                frames.add(message.getPayload());
            }
        }, "ws://localhost:{port}/ws-pulse/websocket", port).get(10, TimeUnit.SECONDS);
        try {
            // The dashboard's client offers the same: it can send and wants to receive every 10 s.
            socket.sendMessage(new TextMessage("CONNECT\naccept-version:1.2\nheart-beat:10000,10000\nAuthorization:Bearer "
                    + registerAndGetToken("ws-heartbeat") + "\n\n\0"));

            assertThat(frames.poll(10, TimeUnit.SECONDS)).startsWith("CONNECTED").contains("heart-beat:10000,0");
            assertThat(frames.poll(25, TimeUnit.SECONDS)).isEqualTo("\n");
        } finally {
            socket.close();
        }
    }

    private StompSession connect(String accessToken) throws Exception {
        WebSocketStompClient client = new WebSocketStompClient(new StandardWebSocketClient());
        client.setMessageConverter(new JacksonJsonMessageConverter());

        StompHeaders connectHeaders = new StompHeaders();
        if (accessToken != null) {
            connectHeaders.add("Authorization", "Bearer " + accessToken);
        }
        StompSession session = client.connectAsync("ws://localhost:{port}/ws-pulse/websocket",
                        new WebSocketHttpHeaders(), connectHeaders, new StompSessionHandlerAdapter() {}, port)
                .get(10, TimeUnit.SECONDS);
        sessions.add(session);
        return session;
    }

    private void awaitOnline(String token, String vehicleId) {
        await().atMost(TIMEOUT).until(() -> {
            String body = mvc.perform(get("/api/v1/vehicles/{id}", vehicleId).header("Authorization", "Bearer " + token))
                    .andReturn().getResponse().getContentAsString();
            return "ONLINE".equals(json.readTree(body).get("connectivityState").asText());
        });
    }

    private static StompFrameHandler collectInto(BlockingQueue<Map<String, Object>> queue) {
        return new StompFrameHandler() {
            @Override
            public Type getPayloadType(StompHeaders headers) {
                return Map.class;
            }

            @Override
            @SuppressWarnings("unchecked")
            public void handleFrame(StompHeaders headers, Object payload) {
                queue.add((Map<String, Object>) payload);
            }
        };
    }
}
