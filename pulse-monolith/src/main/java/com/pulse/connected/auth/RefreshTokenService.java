package com.pulse.connected.auth;

import com.pulse.connected.common.AuditLogService;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Issues, rotates and revokes refresh tokens. Raw tokens leave this class only as return values;
 * the database keeps their SHA-256 hash.
 */
@Service
public class RefreshTokenService {

    private static final Logger log = LoggerFactory.getLogger(RefreshTokenService.class);

    /** A replaced token presented again within this window is a lost response or a retry, not theft. */
    static final Duration REUSE_GRACE = Duration.ofSeconds(10);

    private static final Duration PURGE_AFTER_EXPIRY = Duration.ofDays(1);
    private static final int TOKEN_BYTES = 32;

    private final RefreshTokenRepository repository;
    private final AuditLogService auditLogService;
    private final Clock clock;
    private final Duration lifetime;
    private final Duration sessionMax;
    private final SecureRandom random = new SecureRandom();

    public RefreshTokenService(RefreshTokenRepository repository, AuditLogService auditLogService, Clock clock,
                               @Value("${pulse.security.jwt.refresh-expiration-ms}") long refreshExpirationMs,
                               @Value("${pulse.security.jwt.session-max-ms}") long sessionMaxMs) {
        this.repository = repository;
        this.auditLogService = auditLogService;
        this.clock = clock;
        this.lifetime = Duration.ofMillis(refreshExpirationMs);
        this.sessionMax = Duration.ofMillis(sessionMaxMs);
    }

    /** What a successful rotation yields: the user and the replacement token. */
    public record Rotation(UUID userId, String refreshToken) {
    }

    /** Starts a new token family for the user and returns the raw token. */
    @Transactional
    public String issue(User user) {
        Instant now = clock.instant();
        return store(user.getId(), UUID.randomUUID(), now, now.plus(sessionMax));
    }

    /**
     * Swaps a valid token for the next one in its family; empty for every failure. It returns
     * rather than throws, so the family revocation on reuse commits.
     */
    @Transactional
    public Optional<Rotation> rotate(String rawToken) {
        Instant now = clock.instant();
        Optional<RefreshToken> found = repository.findByTokenHashForUpdate(hash(rawToken));
        if (found.isEmpty()) {
            return Optional.empty();
        }
        RefreshToken token = found.get();
        if (token.getRevokedAt() != null || !token.getExpiresAt().isAfter(now)
                || !token.getSessionExpiresAt().isAfter(now)) {
            return Optional.empty();
        }
        if (token.getReplacedAt() != null) {
            if (token.getReplacedAt().plus(REUSE_GRACE).isBefore(now)) {
                revokeFamily(token.getFamilyId(), now);
                log.warn("Refresh token reuse: revoked token family {} of user {}", token.getFamilyId(), token.getUserId());
                auditLogService.log(token.getUserId(), "REFRESH_TOKEN_REUSE", "User",
                        token.getUserId().toString(), Map.of("familyId", token.getFamilyId().toString()));
            }
            return Optional.empty();
        }
        token.setReplacedAt(now);
        // The session end carries over: rotating keeps a session alive, never longer than sessionMax.
        String next = store(token.getUserId(), token.getFamilyId(), now, token.getSessionExpiresAt());
        return Optional.of(new Rotation(token.getUserId(), next));
    }

    /** Revokes the token's whole family; returns the owner if the token is known. */
    @Transactional
    public Optional<UUID> revoke(String rawToken) {
        return repository.findByTokenHashForUpdate(hash(rawToken)).map(token -> {
            revokeFamily(token.getFamilyId(), clock.instant());
            return token.getUserId();
        });
    }

    /**
     * Revokes every token of the family, including one a concurrent rotation is adding. Under READ
     * COMMITTED a single UPDATE can miss it: the statement's snapshot is taken before that rotation
     * commits its new token. So repeat until a pass changes nothing; each pass takes a fresh
     * snapshot. Rows already revoked stay locked by this transaction, so a later rotation of one
     * of them waits for the commit and then sees it revoked.
     */
    private void revokeFamily(UUID familyId, Instant now) {
        while (repository.revokeFamily(familyId, now) > 0) {
            // another pass: a token may have been added since this one's snapshot
        }
    }

    @Scheduled(cron = "0 30 3 * * *")
    @SchedulerLock(name = "refresh-token-purge")
    @Transactional
    public void purgeExpired() {
        int deleted = repository.deleteExpiredBefore(clock.instant().minus(PURGE_AFTER_EXPIRY));
        if (deleted > 0) {
            log.info("Purged {} expired refresh tokens", deleted);
        }
    }

    private String store(UUID userId, UUID familyId, Instant now, Instant sessionExpiresAt) {
        byte[] bytes = new byte[TOKEN_BYTES];
        random.nextBytes(bytes);
        String raw = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        Instant expiresAt = min(now.plus(lifetime), sessionExpiresAt);
        repository.save(new RefreshToken(UUID.randomUUID(), userId, familyId, hash(raw), expiresAt,
                sessionExpiresAt, now));
        return raw;
    }

    private static Instant min(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }

    private static String hash(String rawToken) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(rawToken.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
