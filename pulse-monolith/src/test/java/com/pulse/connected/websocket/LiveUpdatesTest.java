package com.pulse.connected.websocket;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.DefaultMessage;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.messaging.simp.SimpMessageSendingOperations;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LiveUpdatesTest {

    private static final String CHANNEL = "pulse:live-updates";

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final SimpMessageSendingOperations local = mock(SimpMessageSendingOperations.class);
    private final ObjectMapper json = new ObjectMapper();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final CountDownLatch redisBlocked = new CountDownLatch(1);

    private RedisLiveUpdateRelay relay = new RedisLiveUpdateRelay(redis, local, json, meters, 1000);
    private LiveUpdates liveUpdates = new LiveUpdates(local, relay);

    @AfterEach
    void tearDown() throws Exception {
        redisBlocked.countDown();
        relay.destroy();
    }

    @Test
    void publish_DeliversLocallyAndForwardsTheEnvelope() throws Exception {
        Map<String, String> payload = Map.of("status", "SENT");

        liveUpdates.publish("/topic/rollouts/r1", payload);

        verify(local).convertAndSend("/topic/rollouts/r1", payload);
        ArgumentCaptor<String> sent = ArgumentCaptor.forClass(String.class);
        verify(redis, timeout(2000)).convertAndSend(eq(CHANNEL), sent.capture());
        JsonNode envelope = json.readTree(sent.getValue());
        assertThat(envelope.get("origin").asText()).isEqualTo(relay.instanceId());
        assertThat(envelope.get("destination").asText()).isEqualTo("/topic/rollouts/r1");
        assertThat(envelope.get("payload").get("status").asText()).isEqualTo("SENT");
    }

    @Test
    void forwardsInPublishOrder() throws Exception {
        liveUpdates.publish("/topic/rollouts/r1", Map.of("n", 1));
        liveUpdates.publish("/topic/rollouts/r1", Map.of("n", 2));

        ArgumentCaptor<String> sent = ArgumentCaptor.forClass(String.class);
        verify(redis, timeout(2000).times(2)).convertAndSend(eq(CHANNEL), sent.capture());
        List<String> messages = sent.getAllValues();
        assertThat(json.readTree(messages.get(0)).get("payload").get("n").asInt()).isEqualTo(1);
        assertThat(json.readTree(messages.get(1)).get("payload").get("n").asInt()).isEqualTo(2);
    }

    @Test
    void redisError_StillDeliversLocally_AndIsCounted() {
        when(redis.convertAndSend(anyString(), anyString())).thenThrow(new RedisConnectionFailureException("down"));

        liveUpdates.publish("/topic/rollouts/r1", Map.of("status", "SENT"));

        verify(local).convertAndSend(eq("/topic/rollouts/r1"), any(Object.class));
        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> assertThat(failures("redis_error")).isEqualTo(1));
    }

    @Test
    void hangingRedis_DoesNotDelayPublish() {
        blockRedis();

        long start = System.nanoTime();
        liveUpdates.publish("/topic/rollouts/r1", Map.of("status", "SENT"));

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(200));
    }

    @Test
    void fullQueue_DropsAndCounts() {
        relay = new RedisLiveUpdateRelay(redis, local, json, meters, 1);
        liveUpdates = new LiveUpdates(local, relay);
        blockRedis();

        liveUpdates.publish("/topic/rollouts/r1", Map.of("n", 1)); // taken by the sender, which blocks
        verify(redis, timeout(2000)).convertAndSend(eq(CHANNEL), anyString());
        liveUpdates.publish("/topic/rollouts/r1", Map.of("n", 2)); // waits in the queue
        liveUpdates.publish("/topic/rollouts/r1", Map.of("n", 3)); // queue full: dropped

        assertThat(failures("queue_full")).isEqualTo(1);
    }

    @Test
    void ownEnvelope_IsSkipped() {
        relay.onMessage(message(relay.instanceId(), "/topic/rollouts/r1"), null);

        verify(local, never()).convertAndSend(anyString(), any(Object.class));
    }

    @Test
    void foreignEnvelope_IsDeliveredToItsDestination() {
        relay.onMessage(message("another-instance", "/topic/rollouts/r1"), null);

        ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
        verify(local).convertAndSend(eq("/topic/rollouts/r1"), payload.capture());
        assertThat(((JsonNode) payload.getValue()).get("status").asText()).isEqualTo("SENT");
    }

    @Test
    void envelopeForADestinationOutsideTheLiveTopics_IsDropped() {
        // Anything that can PUBLISH to Redis could otherwise push to any destination, after the
        // SUBSCRIBE authorisation has already happened.
        relay.onMessage(message("another-instance", "/user/queue/errors"), null);
        relay.onMessage(message("another-instance", "/topic/anything-else"), null);

        verify(local, never()).convertAndSend(anyString(), any(Object.class));
    }

    @Test
    void envelopeForALiveTopic_IsDelivered() {
        relay.onMessage(message("another-instance", "/topic/rollouts/" + java.util.UUID.randomUUID()), null);
        relay.onMessage(message("another-instance", "/topic/vehicles/" + java.util.UUID.randomUUID() + "/commands"), null);

        verify(local, org.mockito.Mockito.times(2)).convertAndSend(anyString(), any(Object.class));
    }

    @Test
    void malformedEnvelope_IsDropped() {
        relay.onMessage(new DefaultMessage(CHANNEL.getBytes(StandardCharsets.UTF_8),
                "not json".getBytes(StandardCharsets.UTF_8)), null);

        verify(local, never()).convertAndSend(anyString(), any(Object.class));
    }

    @Test
    void destroy_ShutsTheSenderDown() throws Exception {
        relay.destroy();

        relay.forward("/topic/rollouts/r1", Map.of("status", "SENT"));

        assertThat(failures("queue_full")).isEqualTo(1);
    }

    private void blockRedis() {
        when(redis.convertAndSend(anyString(), anyString())).thenAnswer(invocation -> {
            redisBlocked.await(10, TimeUnit.SECONDS);
            return 1L;
        });
    }

    private double failures(String reason) {
        var counter = meters.find("pulse.live.updates.forward.failed").tag("reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }

    private DefaultMessage message(String origin, String destination) {
        String body = """
                {"origin":"%s","destination":"%s","payload":{"status":"SENT"}}""".formatted(origin, destination);
        return new DefaultMessage(CHANNEL.getBytes(StandardCharsets.UTF_8), body.getBytes(StandardCharsets.UTF_8));
    }

    // --- after-commit delivery ---

    private final TransactionTemplate tx = new TransactionTemplate(new NoOpTransactionManager());

    @Test
    void insideTransaction_SendsOnlyAfterCommit_InOrder() {
        tx.executeWithoutResult(status -> {
            liveUpdates.publish("/topic/rollouts/r1", Map.of("n", 1));
            liveUpdates.publish("/topic/rollouts/r1", Map.of("n", 2));
            verify(local, never()).convertAndSend(anyString(), any(Object.class));
        });

        var order = inOrder(local);
        order.verify(local).convertAndSend("/topic/rollouts/r1", (Object) Map.of("n", 1));
        order.verify(local).convertAndSend("/topic/rollouts/r1", (Object) Map.of("n", 2));
        verify(redis, timeout(2000).times(2)).convertAndSend(eq(CHANNEL), anyString());
    }

    @Test
    void insideTransaction_RollbackSendsNothing() {
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            liveUpdates.publish("/topic/rollouts/r1", Map.of("status", "COMPLETED"));
            throw new IllegalStateException("commit fails");
        })).isInstanceOf(IllegalStateException.class);

        verify(local, never()).convertAndSend(anyString(), any(Object.class));
        verify(redis, after(300).never()).convertAndSend(anyString(), anyString());
    }

    @Test
    void outsideTransaction_SendsImmediately() {
        liveUpdates.publish("/topic/rollouts/r1", Map.of("status", "SENT"));

        verify(local).convertAndSend("/topic/rollouts/r1", (Object) Map.of("status", "SENT"));
    }

    @Test
    void publishFromAnotherAfterCommitCallback_StillSends() {
        tx.executeWithoutResult(status -> TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        liveUpdates.publish("/topic/rollouts/r1", Map.of("n", 2));
                    }
                }));

        verify(local).convertAndSend("/topic/rollouts/r1", (Object) Map.of("n", 2));
    }

    @Test
    void requiresNewInsideATransaction_SendsOnItsOwnCommit_EvenIfTheOuterRollsBack() {
        TransactionTemplate inner = new TransactionTemplate(tx.getTransactionManager());
        inner.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        assertThatThrownBy(() -> tx.executeWithoutResult(outer -> {
            liveUpdates.publish("/topic/rollouts/r1", Map.of("n", "outer"));
            inner.executeWithoutResult(status -> liveUpdates.publish("/topic/rollouts/r1", Map.of("n", "inner")));
            verify(local).convertAndSend("/topic/rollouts/r1", (Object) Map.of("n", "inner"));
            throw new IllegalStateException("outer rolls back");
        })).isInstanceOf(IllegalStateException.class);

        verify(local, never()).convertAndSend("/topic/rollouts/r1", (Object) Map.of("n", "outer"));
        assertThat(TransactionSynchronizationManager.getResourceMap()).isEmpty();
    }

    @Test
    void publishFromAnotherAfterCompletionCallback_IsSent_AndLeavesNothingBound() {
        tx.executeWithoutResult(status -> TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int completionStatus) {
                        liveUpdates.publish("/topic/rollouts/r1", Map.of("n", "late"));
                    }
                }));

        verify(local).convertAndSend("/topic/rollouts/r1", (Object) Map.of("n", "late"));
        assertThat(TransactionSynchronizationManager.getResourceMap()).isEmpty();
    }

    @Test
    void aFailingSend_DoesNotStopTheRestOfTheTransactionsUpdates() {
        doThrow(new IllegalStateException("broker down")).when(local).convertAndSend("/topic/rollouts/r1", (Object) Map.of("n", 1));

        tx.executeWithoutResult(status -> {
            liveUpdates.publish("/topic/rollouts/r1", Map.of("n", 1));
            liveUpdates.publish("/topic/rollouts/r1", Map.of("n", 2));
        });

        verify(local).convertAndSend("/topic/rollouts/r1", (Object) Map.of("n", 2));
    }

    /**
     * Runs the real transaction-synchronization lifecycle without a database, including suspension
     * for REQUIRES_NEW (one flag per thread says whether a transaction is open).
     */
    private static final class NoOpTransactionManager extends AbstractPlatformTransactionManager {
        private static final ThreadLocal<Boolean> OPEN = ThreadLocal.withInitial(() -> false);

        @Override protected Object doGetTransaction() { return new Object(); }
        @Override protected boolean isExistingTransaction(Object transaction) { return OPEN.get(); }
        @Override protected void doBegin(Object transaction, TransactionDefinition definition) { OPEN.set(true); }
        @Override protected Object doSuspend(Object transaction) { OPEN.set(false); return Boolean.TRUE; }
        @Override protected void doResume(Object transaction, Object suspendedResources) { OPEN.set(true); }
        @Override protected void doCommit(DefaultTransactionStatus status) { }
        @Override protected void doRollback(DefaultTransactionStatus status) { }
        @Override protected void doCleanupAfterCompletion(Object transaction) { OPEN.set(false); }
    }
}
