package com.pulse.connected.auth;

import com.pulse.connected.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Reuse of an old token must revoke the whole family, including a successor that a concurrent
 * rotation inserts while the revocation runs.
 *
 * <p>The race is made deterministic with a row lock: one transaction rotates B (locking B and
 * inserting its successor C) and holds off committing. The reuse of A then runs; its revoking
 * UPDATE blocks on B's lock, and its snapshot predates C. Only once the UPDATE is waiting does the
 * rotation commit.
 */
class RefreshTokenConcurrentReuseTest extends AbstractIntegrationTest {

    @Autowired
    private RefreshTokenService refreshTokens;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private TransactionTemplate tx;

    @Test
    void reuseDuringAConcurrentRotation_RevokesTheNewSuccessorToo() throws Exception {
        String a = register(uniqueEmail("reuse-race")).get("refreshToken").asText();
        String b = refreshTokens.rotate(a).orElseThrow().refreshToken();
        assertThat(jdbc.update("UPDATE refresh_tokens SET replaced_at = replaced_at - interval '11 seconds' WHERE token_hash = ?",
                hash(a))).isEqualTo(1);
        UUID familyId = jdbc.queryForObject("SELECT family_id FROM refresh_tokens WHERE token_hash = ?", UUID.class, hash(a));

        CountDownLatch rotatedB = new CountDownLatch(1);
        CountDownLatch commit = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Optional<RefreshTokenService.Rotation>> rotation = pool.submit(() -> tx.execute(status -> {
                Optional<RefreshTokenService.Rotation> next = refreshTokens.rotate(b);
                rotatedB.countDown();
                waitFor(commit);
                return next;
            }));
            assertThat(rotatedB.await(10, TimeUnit.SECONDS)).isTrue();

            Future<Optional<RefreshTokenService.Rotation>> reuse = pool.submit(() -> refreshTokens.rotate(a));
            // The reuse's revoking UPDATE is waiting for B's row lock.
            await().atMost(Duration.ofSeconds(10)).until(this::refreshTokenStatementWaitingOnLock);

            commit.countDown();
            String c = rotation.get(10, TimeUnit.SECONDS).orElseThrow().refreshToken();
            assertThat(reuse.get(10, TimeUnit.SECONDS)).isEmpty();

            List<Boolean> revoked = jdbc.queryForList(
                    "SELECT revoked_at IS NOT NULL FROM refresh_tokens WHERE family_id = ?", Boolean.class, familyId);
            assertThat(revoked).hasSize(3).containsOnly(true);
            assertThat(refreshTokens.rotate(c)).isEmpty();
        } finally {
            commit.countDown();
            pool.shutdownNow();
        }
    }

    private boolean refreshTokenStatementWaitingOnLock() {
        Integer waiting = jdbc.queryForObject("""
                SELECT count(*) FROM pg_stat_activity
                WHERE wait_event_type = 'Lock' AND query ILIKE '%refresh_tokens%'
                """, Integer.class);
        return waiting != null && waiting > 0;
    }

    private static void waitFor(CountDownLatch latch) {
        try {
            latch.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String hash(String raw) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8)));
    }
}
