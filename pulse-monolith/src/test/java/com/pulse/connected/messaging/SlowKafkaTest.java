package com.pulse.connected.messaging;

import com.pulse.connected.AbstractIntegrationTest;
import com.pulse.connected.messaging.dto.OtaInstructionEvent;
import com.pulse.connected.ota.OtaKafkaProducer;
import com.zaxxer.hikari.HikariDataSource;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.retry.RetryRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.modulith.events.core.EventPublicationRegistry;
import org.springframework.modulith.events.core.Staleness;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * A rollout publishes one Kafka message per vehicle at once. While Kafka is slow, those sends must
 * not take the database connections the API needs, and none may be lost or sent twice.
 */
class SlowKafkaTest extends AbstractIntegrationTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @MockitoBean
    private OtaKafkaProducer producer;

    @Autowired
    private ApplicationEventPublisher events;

    @Autowired
    private TransactionTemplate tx;

    @Autowired
    private HikariDataSource dataSource;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private OutboxMaintenance maintenance;

    @Autowired
    private EventPublicationRegistry registry;

    @Autowired
    private Staleness staleness;

    @Autowired
    private RetryRegistry retries;

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    /** Other cached test contexts run the same job on this database; keep them off these rows. */
    @BeforeEach
    void holdTheResubmitLock() {
        jdbc.update("""
                INSERT INTO shedlock (name, lock_until, locked_at, locked_by)
                VALUES ('outbox-resubmit', now() AT TIME ZONE 'UTC' + interval '2 minutes', now() AT TIME ZONE 'UTC', 'test')
                ON CONFLICT (name) DO UPDATE SET lock_until = excluded.lock_until, locked_by = excluded.locked_by""");
    }

    @Test
    void waitingSendsHoldNoDatabaseConnections_AndEachMessageIsSentOnce() throws Exception {
        CountDownLatch kafkaResponds = new CountDownLatch(1);
        AtomicInteger sending = new AtomicInteger();
        doAnswer(call -> {
            sending.incrementAndGet();
            kafkaResponds.await();
            return null;
        }).when(producer).dispatchOtaInstruction(any());
        List<OtaInstructionEvent> rollout = Stream.generate(SlowKafkaTest::instruction).limit(30).toList();

        try {
            tx.executeWithoutResult(status -> rollout.forEach(events::publishEvent));
            await().atMost(TIMEOUT).untilAtomic(sending, org.hamcrest.Matchers.greaterThanOrEqualTo(4));

            // Other work borrows connections briefly, so this looks for a moment when none is in use.
            await().atMost(Duration.ofSeconds(5)).until(() -> dataSource.getHikariPoolMXBean().getActiveConnections() == 0);
            assertThat(sending).hasValue(4);

            // Most of the messages are still waiting their turn: not failed, so not due for a retry.
            age(rollout, "2 minutes");
            resubmit();
        } finally {
            kafkaResponds.countDown();
        }

        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(incomplete(rollout)).isZero());
        for (OtaInstructionEvent instruction : rollout) {
            verify(producer, times(1)).dispatchOtaInstruction(instruction);
        }
    }

    @Test
    void failedSendIsRetried() {
        OtaInstructionEvent instruction = instruction();
        doThrow(new KafkaPublishException("Kafka is down", null)).doNothing().when(producer).dispatchOtaInstruction(instruction);
        tx.executeWithoutResult(status -> events.publishEvent(instruction));
        await().atMost(TIMEOUT).until(() -> "FAILED".equals(status(instruction)));

        age(List.of(instruction), "2 minutes");
        resubmit();

        await().atMost(TIMEOUT).until(() -> "COMPLETED".equals(status(instruction)));
    }

    // A pod that stops leaves its messages in whatever state they were in; nobody is working on them.
    @Test
    void messagesOfAStoppedPodAreSentByAnother() {
        for (String abandoned : List.of("PUBLISHED", "PROCESSING", "RESUBMITTED")) {
            OtaInstructionEvent instruction = instruction();
            tx.executeWithoutResult(status -> events.publishEvent(instruction));
            await().atMost(TIMEOUT).until(() -> "COMPLETED".equals(status(instruction)));
            jdbc.update("UPDATE event_publication SET status = ?, completion_date = NULL WHERE serialized_event LIKE ?",
                    abandoned, like(instruction));
            age(List.of(instruction), "10 minutes");

            registry.markStalePublicationsFailed(staleness); // Modulith runs this every minute
            resubmit();

            verify(producer, timeout(TIMEOUT.toMillis()).times(2)).dispatchOtaInstruction(instruction);
            await().atMost(TIMEOUT).until(() -> "COMPLETED".equals(status(instruction)));
        }
    }

    // Retrying a call the open circuit breaker refused only makes the messages behind it wait longer.
    @Test
    void sendRefusedByTheCircuitBreakerIsNotRetriedOnTheSpot() {
        var retryable = retries.retry("kafkaRetry").getRetryConfig().getExceptionPredicate();

        assertThat(retryable.test(CallNotPermittedException.createCallNotPermittedException(CircuitBreaker.ofDefaults("kafka")))).isFalse();
        assertThat(retryable.test(new KafkaPublishException("Kafka is down", null))).isTrue();
    }

    // The producers wait 10 s and then count a send as failed; a client still trying after that could
    // deliver a command long after the user was told it timed out.
    @Test
    void kafkaClientGivesUpBeforeTheProducersDo() {
        var client = kafkaTemplate.getProducerFactory().getConfigurationProperties();

        assertThat(Long.parseLong(client.get("delivery.timeout.ms").toString())).isLessThan(10_000);
        assertThat(Long.parseLong(client.get("max.block.ms").toString())).isLessThan(10_000);
    }

    private void resubmit() {
        // Past the proxy: the lock is held by this test.
        AopTestUtils.<OutboxMaintenance>getUltimateTargetObject(maintenance).resubmitFailedPublications();
    }

    private void age(List<OtaInstructionEvent> instructions, String by) {
        instructions.forEach(instruction -> jdbc.update("""
                UPDATE event_publication SET publication_date = publication_date - ?::interval,
                       last_resubmission_date = last_resubmission_date - ?::interval
                WHERE serialized_event LIKE ?""", by, by, like(instruction)));
    }

    private long incomplete(List<OtaInstructionEvent> instructions) {
        return instructions.stream().filter(instruction -> !"COMPLETED".equals(status(instruction))).count();
    }

    private String status(OtaInstructionEvent instruction) {
        return jdbc.queryForObject("SELECT status FROM event_publication WHERE serialized_event LIKE ?", String.class, like(instruction));
    }

    private static String like(OtaInstructionEvent instruction) {
        return "%" + instruction.updateStatusId() + "%";
    }

    private static OtaInstructionEvent instruction() {
        return new OtaInstructionEvent(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "v1.2.0", "https://ota.pulse.test/v1.2.0.bin", "sha256:abc");
    }
}
