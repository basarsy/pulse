package com.pulse.connected.auth;

import com.pulse.connected.common.AuditLogService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RefreshTokenServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-04T10:00:00Z");
    private static final long LIFETIME_MS = 86_400_000L;
    private static final long SESSION_MAX_MS = 7 * 86_400_000L;

    @Mock
    private RefreshTokenRepository repository;
    @Mock
    private AuditLogService auditLogService;

    private MutableClock clock;
    private RefreshTokenService service;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(NOW);
        service = new RefreshTokenService(repository, auditLogService, clock, LIFETIME_MS, SESSION_MAX_MS);
    }

    @Test
    void issue_StoresOnlyTheHash() {
        User user = User.builder().id(UUID.randomUUID()).build();

        String raw = service.issue(user);

        ArgumentCaptor<RefreshToken> saved = ArgumentCaptor.forClass(RefreshToken.class);
        verify(repository).save(saved.capture());
        RefreshToken token = saved.getValue();
        assertThat(token.getTokenHash()).matches("[0-9a-f]{64}").isNotEqualTo(raw);
        assertThat(Base64.getUrlDecoder().decode(raw)).hasSize(32);
        assertThat(raw).doesNotContain("=");
        assertThat(token.getUserId()).isEqualTo(user.getId());
        assertThat(token.getCreatedAt()).isEqualTo(NOW);
        assertThat(token.getExpiresAt()).isEqualTo(NOW.plusMillis(LIFETIME_MS));
        assertThat(token.getSessionExpiresAt()).isEqualTo(NOW.plusMillis(SESSION_MAX_MS));
    }

    // Each rotation used to grant a fresh lifetime, so a stolen token refreshed once a day lived forever.
    @Test
    void rotate_NewTokenNeverOutlivesTheSession() {
        Instant sessionEnd = NOW.plus(Duration.ofHours(2));
        RefreshToken old = new RefreshToken(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "hash",
                NOW.plus(Duration.ofHours(1)), sessionEnd, NOW.minus(Duration.ofDays(6)));
        when(repository.findByTokenHashForUpdate(anyString())).thenReturn(Optional.of(old));

        assertThat(service.rotate("old-raw-token")).isPresent();

        ArgumentCaptor<RefreshToken> saved = ArgumentCaptor.forClass(RefreshToken.class);
        verify(repository).save(saved.capture());
        assertThat(saved.getValue().getSessionExpiresAt()).isEqualTo(sessionEnd);
        assertThat(saved.getValue().getExpiresAt()).isEqualTo(sessionEnd);
    }

    @Test
    void rotate_TokenOfAnEndedSession_IsEmpty() {
        RefreshToken old = new RefreshToken(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "hash",
                NOW.plus(Duration.ofHours(1)), NOW, NOW.minus(Duration.ofDays(7)));
        when(repository.findByTokenHashForUpdate(anyString())).thenReturn(Optional.of(old));

        assertThat(service.rotate("old-raw-token")).isEmpty();
        verify(repository, never()).save(any());
    }

    @Test
    void rotate_ValidToken_ReplacesItWithANewTokenInTheSameFamily() {
        RefreshToken old = tokenExpiringAt(NOW.plus(Duration.ofHours(1)));
        when(repository.findByTokenHashForUpdate(anyString())).thenReturn(Optional.of(old));

        Optional<RefreshTokenService.Rotation> result = service.rotate("old-raw-token");

        assertThat(old.getReplacedAt()).isEqualTo(NOW);
        ArgumentCaptor<RefreshToken> saved = ArgumentCaptor.forClass(RefreshToken.class);
        verify(repository).save(saved.capture());
        assertThat(saved.getValue().getFamilyId()).isEqualTo(old.getFamilyId());
        assertThat(saved.getValue().getUserId()).isEqualTo(old.getUserId());
        assertThat(result).isPresent();
        assertThat(result.get().userId()).isEqualTo(old.getUserId());
        assertThat(result.get().refreshToken()).isNotEqualTo("old-raw-token");
    }

    @Test
    void rotate_UnknownToken_IsEmpty() {
        when(repository.findByTokenHashForUpdate(anyString())).thenReturn(Optional.empty());

        assertThat(service.rotate("nope")).isEmpty();
        verify(repository, never()).save(any());
    }

    @Test
    void rotate_ExpiredToken_IsEmpty() {
        RefreshToken old = tokenExpiringAt(NOW.minusSeconds(1));
        when(repository.findByTokenHashForUpdate(anyString())).thenReturn(Optional.of(old));

        assertThat(service.rotate("expired")).isEmpty();
        verify(repository, never()).save(any());
    }

    @Test
    void rotate_RevokedFamily_IsEmpty() {
        RefreshToken old = tokenExpiringAt(NOW.plus(Duration.ofHours(1)));
        old.setRevokedAt(NOW.minusSeconds(60));
        when(repository.findByTokenHashForUpdate(anyString())).thenReturn(Optional.of(old));

        assertThat(service.rotate("revoked")).isEmpty();
        verify(repository, never()).save(any());
    }

    @Test
    void rotate_ReplacedTokenReusedAfterGrace_RevokesTheFamilyAndAudits() {
        RefreshToken old = tokenExpiringAt(NOW.plus(Duration.ofHours(1)));
        old.setReplacedAt(NOW.minusSeconds(11));
        when(repository.findByTokenHashForUpdate(anyString())).thenReturn(Optional.of(old));

        assertThat(service.rotate("stolen")).isEmpty();

        verify(repository).revokeFamily(old.getFamilyId(), NOW);
        verify(auditLogService).log(eq(old.getUserId()), eq("REFRESH_TOKEN_REUSE"), anyString(), anyString(), any());
        verify(repository, never()).save(any());
    }

    @Test
    void rotate_ReplacedTokenReusedWithinGrace_IsEmptyWithoutRevoking() {
        RefreshToken old = tokenExpiringAt(NOW.plus(Duration.ofHours(1)));
        old.setReplacedAt(NOW.minusSeconds(5));
        when(repository.findByTokenHashForUpdate(anyString())).thenReturn(Optional.of(old));

        assertThat(service.rotate("retry")).isEmpty();

        verify(repository, never()).revokeFamily(any(), any());
        verify(auditLogService, never()).log(any(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void revoke_KnownToken_RevokesItsFamily() {
        RefreshToken token = tokenExpiringAt(NOW.plus(Duration.ofHours(1)));
        when(repository.findByTokenHashForUpdate(anyString())).thenReturn(Optional.of(token));

        assertThat(service.revoke("known")).contains(token.getUserId());

        verify(repository).revokeFamily(token.getFamilyId(), NOW);
    }

    @Test
    void revoke_UnknownToken_DoesNothing() {
        when(repository.findByTokenHashForUpdate(anyString())).thenReturn(Optional.empty());

        assertThat(service.revoke("unknown")).isEmpty();

        verify(repository, never()).revokeFamily(any(), any());
    }

    private static RefreshToken tokenExpiringAt(Instant expiresAt) {
        return new RefreshToken(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "hash",
                expiresAt, NOW.plusMillis(SESSION_MAX_MS), NOW.minus(Duration.ofHours(1)));
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
