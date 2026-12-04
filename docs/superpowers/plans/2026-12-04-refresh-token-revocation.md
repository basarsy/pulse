# Refresh-token revocation and WebSocket session expiry Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Refresh tokens become stored, rotating and revocable (with reuse detection and logout), and STOMP sessions close when their access token expires.

**Architecture:** A new `RefreshTokenService` in the `auth` module owns an opaque-token table (hashed, grouped in families) and replaces `JwtService`'s refresh tokens; `AuthService` uses it for login/register/refresh and a new logout endpoint. In the `websocket` module, the CONNECT interceptor schedules a one-shot close of the session at the access token's expiry, executed through a handler decorator that tracks the replica's open sessions. The dashboard calls logout, tolerates another tab's rotation, and refreshes before reconnecting STOMP.

**Tech Stack:** Spring Boot 3.3.5 / Java 21, Spring Data JPA, Flyway, Postgres (Testcontainers in tests), ShedLock, Spring WebSocket/STOMP; React 18 + Vitest.

**Spec:** `docs/superpowers/specs/2026-12-04-refresh-token-revocation-design.md`

## Global Constraints

- Raw refresh tokens are never stored or logged; the DB holds `SHA-256` hex of the token (64 chars).
- Refresh token value: 32 bytes from `SecureRandom`, base64url without padding.
- Refresh token lifetime: existing `pulse.security.jwt.refresh-expiration-ms` (24 h), counted from each issue (so an active session slides).
- Reuse grace window: **10 seconds** (`Duration.ofSeconds(10)`), constant in `RefreshTokenService`.
- Every failed refresh is `401` with message "Invalid or expired refresh token" (a `BadCredentialsException`; Task 2 makes `SecurityExceptionHandler` return the exception's message).
- `POST /api/v1/auth/logout` returns `204` for any well-formed body, known token or not.
- Every `@Scheduled` job needs a uniquely named `@SchedulerLock` (`ScheduledJobLockCoverageTest`).
- Commits as `basarsy <basarsoyturk03@gmail.com>`, no Claude/Anthropic attribution.
- Backend tests: `./mvnw -pl pulse-monolith verify` from the repo root (needs Docker). Dashboard: `npm test` and `npm run lint` in `pulse-dashboard`.

## Review Focus

1. Two dashboard tabs refreshing with the same token at the same moment: the second must get 401 **without** the family being revoked, and the dashboard must keep the session (Task 1 grace test, Task 4 cross-tab test).
2. A reuse-triggered revocation must survive the 401: the revoke has to commit even though the request fails (Task 1 asserts the family is revoked after `rotate` returns empty; Task 2 integration test refreshes with the *new* token after reuse and expects 401).
3. Refresh tokens issued before this change (JWTs) or garbage strings: 401, not 500 (Task 2 integration test).
4. A STOMP session that disconnects before its expiry: the scheduled close is cancelled and never touches a later session (Task 3 test).
5. Logout with an unknown token still returns 204 and doesn't reveal whether the token existed (Task 2 integration test).

---

### Task 1: Refresh-token store and rotation service

**Files:**
- Create: `pulse-monolith/src/main/resources/db/migration/V10__refresh_tokens.sql`
- Create: `pulse-monolith/src/main/java/com/pulse/connected/auth/RefreshToken.java`
- Create: `pulse-monolith/src/main/java/com/pulse/connected/auth/RefreshTokenRepository.java`
- Create: `pulse-monolith/src/main/java/com/pulse/connected/auth/RefreshTokenService.java`
- Create: `pulse-monolith/src/main/java/com/pulse/connected/config/ClockConfig.java`
- Modify: `pulse-monolith/src/test/java/com/pulse/connected/ScheduledJobLockCoverageTest.java` (add `"refresh-token-purge"`)
- Test: `pulse-monolith/src/test/java/com/pulse/connected/auth/RefreshTokenServiceTest.java`

**Interfaces:**
- Produces:
  - `RefreshTokenService.issue(User user): String` — starts a new family, returns the raw token.
  - `RefreshTokenService.rotate(String rawToken): Optional<RefreshTokenService.Rotation>` — `record Rotation(UUID userId, String refreshToken)`; empty for every failure.
  - `RefreshTokenService.revoke(String rawToken): Optional<UUID>` — revokes the token's family and returns its user id if the token is known; empty otherwise.
  - `@Bean Clock clock()` returning `Clock.systemUTC()`.

- [ ] **Step 1: Migration.** `refresh_tokens`: `id UUID PK`, `user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE`, `family_id UUID NOT NULL`, `token_hash VARCHAR(64) NOT NULL UNIQUE`, `expires_at`, `created_at` (`TIMESTAMP WITH TIME ZONE NOT NULL`), `replaced_at`, `revoked_at` (nullable, same type); indexes on `family_id` and `expires_at`. Comment the table like `V8__shedlock.sql` does. Entity uses `Instant` for the timestamps (as `User` does); Hibernate runs with `ddl-auto: validate`.

- [ ] **Step 2: Write the failing unit tests** (Mockito repository, a mutable test `Clock`, real `AuditLogService` mock). Names and assertions:
  - `issue_StoresOnlyTheHash`: saved entity's `tokenHash` is 64 hex chars and ≠ raw token; raw token decodes as 32 bytes base64url.
  - `rotate_ValidToken_ReplacesItWithANewTokenInTheSameFamily`: old row gets `replacedAt = now`; a new row with same `familyId` and `userId` is saved; returned token ≠ old.
  - `rotate_UnknownToken_IsEmpty`
  - `rotate_ExpiredToken_IsEmpty`
  - `rotate_RevokedFamily_IsEmpty`
  - `rotate_ReplacedTokenReusedAfterGrace_RevokesTheFamilyAndAudits`: token replaced 11 s before `now` → empty; `revokeFamily(familyId, now)` called; audit `REFRESH_TOKEN_REUSE` logged for the user.
  - `rotate_ReplacedTokenReusedWithinGrace_IsEmptyWithoutRevoking`: replaced 5 s before → empty; `revokeFamily` never called.
  - `revoke_KnownToken_RevokesItsFamily` / `revoke_UnknownToken_DoesNothing`.

- [ ] **Step 3: Run** `./mvnw -q -pl pulse-monolith test -Dtest=RefreshTokenServiceTest` — expect compilation failure, then (once stubs exist) assertion failures.

- [ ] **Step 4: Implement.**
  - Repository: `Optional<RefreshToken> findByTokenHashForUpdate(String hash)` with `@Lock(PESSIMISTIC_WRITE)` (same style as `RolloutCampaignRepository.findByIdForUpdate`); `@Modifying int revokeFamily(UUID familyId, Instant now)` setting `revokedAt` where null; `@Modifying int deleteExpiredBefore(Instant cutoff)`.
  - Service: `@Transactional` on `issue`, `rotate`, `revoke`. `rotate` returns `Optional.empty()` rather than throwing, so the reuse revocation commits. A token is "revoked" when its own `revokedAt` is set (the family update sets it on every row).
  - Purge: `@Scheduled(cron = "0 30 3 * * *") @SchedulerLock(name = "refresh-token-purge")` deletes rows expired more than 1 day ago; add the name to `ScheduledJobLockCoverageTest`.

- [ ] **Step 5: Run** the test class plus `ScheduledJobLockCoverageTest` — PASS.

- [ ] **Step 6: Commit** `feat(auth): stored refresh tokens that rotate and detect reuse`

### Task 2: Use the store for login, refresh and logout

**Files:**
- Modify: `pulse-monolith/src/main/java/com/pulse/connected/auth/AuthService.java`
- Modify: `pulse-monolith/src/main/java/com/pulse/connected/auth/AuthController.java`
- Modify: `pulse-monolith/src/main/java/com/pulse/connected/auth/JwtService.java` (remove refresh-token methods)
- Modify: `pulse-monolith/src/main/java/com/pulse/connected/auth/SecurityExceptionHandler.java`
- Modify: `pulse-monolith/src/test/java/com/pulse/connected/auth/AuthServiceTest.java`, `JwtServiceTest.java`
- Modify: `README.md` (Security bullets at ~268 and ~291)
- Test: `pulse-monolith/src/test/java/com/pulse/connected/auth/RefreshTokenFlowTest.java` (extends `AbstractIntegrationTest`)

**Interfaces:**
- Consumes: Task 1's `issue`, `rotate`, `revoke`.
- Produces: `POST /api/v1/auth/logout` (body `RefreshTokenRequest`) → 204. `AuthService.logout(RefreshTokenRequest)`.

- [ ] **Step 1: Write the failing integration tests** in `RefreshTokenFlowTest` (MockMvc, real DB):
  - `refresh_ReturnsANewRefreshToken_AndTheOldOneStopsWorking`: refresh → 200 with a different `refreshToken`; refreshing again with the old one at once → 401 (within grace); the new one still refreshes → 200.
  - `reusingAnOldToken_RevokesTheWholeSession`: register → refresh (A→B); make A's `replaced_at` 11 s old by updating the row through `JdbcTemplate`; refresh with A → 401; refresh with B → 401.
  - `logout_RevokesTheSession`: logout with the token → 204; refresh with it → 401.
  - `logout_WithUnknownToken_Is204`.
  - `refresh_WithAnOldJwtStyleOrGarbageToken_Is401`: `"not-a-token"` and a JWT-shaped string → 401 with message "Invalid or expired refresh token".

- [ ] **Step 2: Run** `./mvnw -q -pl pulse-monolith test -Dtest=RefreshTokenFlowTest` — expect failures (no rotation, no logout endpoint → 404/405).

- [ ] **Step 3: Implement.**
  - `AuthService`: `issueTokens(User user, String refreshToken)`; login/register pass `refreshTokens.issue(user)`; `refreshToken(...)` uses `rotate(...).orElseThrow(() -> new BadCredentialsException("Invalid or expired refresh token"))`, then loads the user. Keep `refreshToken` non-transactional so `rotate`'s transaction commits on its own. `logout` calls `revoke` and audits `USER_LOGOUT` for the returned user id, if any.
  - `AuthController`: `@PostMapping("/logout")` → `ResponseEntity.noContent()`.
  - `SecurityExceptionHandler`: return `ex.getMessage()` instead of the hardcoded "Invalid email or password" (login already throws with that exact message), so refresh failures say "Invalid or expired refresh token".
  - `JwtService`: delete `generateRefreshToken`, `parseRefreshToken`, `refreshExpirationMs`; keep the `type=ACCESS` claim check. Move the `refresh-expiration-ms` property to `RefreshTokenService`. Delete the refresh-token cases from `JwtServiceTest`; update `AuthServiceTest` mocks.
  - README: replace "Stateless JWT access and refresh tokens" with short-lived JWT access tokens plus rotating, revocable refresh tokens with reuse detection, and logout.

- [ ] **Step 4: Run** the full backend suite — PASS (`ApplicationSmokeTest.refreshTokenIsNotAcceptedAsBearerToken` and `LiveUpdatesWebSocketTest.connectWithRefreshTokenIsRejected` must still pass unchanged).

- [ ] **Step 5: Commit** `feat(auth): refresh rotates the token, reuse revokes the session, logout revokes it`

### Task 3: Close STOMP sessions when their access token expires

**Files:**
- Modify: `pulse-monolith/src/main/java/com/pulse/connected/auth/JwtService.java`
- Create: `pulse-monolith/src/main/java/com/pulse/connected/websocket/WebSocketSessions.java`
- Create: `pulse-monolith/src/main/java/com/pulse/connected/websocket/SessionExpiry.java`
- Modify: `pulse-monolith/src/main/java/com/pulse/connected/websocket/StompAuthChannelInterceptor.java`
- Modify: `pulse-monolith/src/main/java/com/pulse/connected/websocket/WebSocketConfig.java`
- Test: `pulse-monolith/src/test/java/com/pulse/connected/websocket/SessionExpiryTest.java`, `StompAuthChannelInterceptorTest.java`, `WebSocketSessionsTest.java`

**Interfaces:**
- Produces:
  - `JwtService.verifyAccessToken(String token): Optional<JwtService.AccessToken>` — `record AccessToken(UUID userId, Instant expiresAt)`; `parseAccessToken` delegates to it.
  - `WebSocketSessions implements WebSocketHandlerDecoratorFactory` — tracks open sessions by id; `boolean close(String sessionId, CloseStatus status)`.
  - `SessionExpiry.closeAt(String sessionId, Instant at)`, `SessionExpiry.cancel(String sessionId)`; listens to `SessionDisconnectEvent` and cancels. Close status `new CloseStatus(4001, "Access token expired")`.
  - Scheduler: the `messageBrokerTaskScheduler` bean `@EnableWebSocketMessageBroker` defines (inject by qualifier). Not `@Scheduled`: sessions are local to a replica, and every `@Scheduled` job holds a cluster-wide lock.

- [ ] **Step 1: Write the failing tests.**
  - `SessionExpiryTest` (real `ThreadPoolTaskScheduler`, mocked `WebSocketSessions`): `closesTheSessionAtExpiry` (expiry now+100 ms → `close("s1", 4001…)` within 2 s); `cancelledSessionIsNotClosed` (cancel before expiry → never closed after 500 ms); `disconnectEventCancels`.
  - `StompAuthChannelInterceptorTest`: CONNECT with a valid access token for session `"s1"` → `sessionExpiry.closeAt("s1", tokenExpiry)`; CONNECT with an invalid token → throws and schedules nothing.
  - `WebSocketSessionsTest`: decorated handler's `afterConnectionEstablished` registers the session, `close` closes it with the given status and returns true; after `afterConnectionClosed`, `close` returns false.
- [ ] **Step 2: Run** these three classes — expect compilation/assertion failures.
- [ ] **Step 3: Implement** as in Interfaces; register the decorator via `configureWebSocketTransport(registration.addDecoratorFactory(webSocketSessions))`. Javadoc on `SessionExpiry` saying why it isn't a `@Scheduled` sweep.
- [ ] **Step 4: Run** the full backend suite — PASS (the existing `LiveUpdatesWebSocketTest` proves real sessions still work through the decorator).
- [ ] **Step 5: Commit** `feat(websocket): a live session closes when its access token expires`

### Task 4: Dashboard logout, cross-tab refresh and reconnect

**Files:**
- Modify: `pulse-dashboard/src/api/client.ts`, `pulse-dashboard/src/api/tokens.ts`, `pulse-dashboard/src/context/AuthContext.tsx`, `pulse-dashboard/src/context/LiveContext.tsx`
- Test: `pulse-dashboard/src/api/client.test.ts`, `pulse-dashboard/src/api/tokens.test.ts` (new)

**Interfaces:**
- Produces: `logoutSession(): Promise<void>` in `client.ts`; `tokens.accessExpiresAt(): number | null` (ms since epoch from the JWT `exp`, null if missing/undecodable).

- [ ] **Step 1: Write the failing tests.**
  - `client.test.ts` › `logs out on the server before clearing tokens`: tokens set → `logoutSession()` → fetch called with `POST /api/v1/auth/logout` body `{"refreshToken":"refresh-1"}`; tokens cleared afterwards.
  - `clears tokens even when the logout request fails` (fetch rejects).
  - `keeps the session when another tab rotated the token`: tokens `('expired','refresh-1')`; 401, then the refresh fetch's mock sets `tokens.set('access-2','refresh-2')` before resolving 401; the retried request uses `Bearer access-2` and no session-expired event fires.
  - `tokens.test.ts`: `accessExpiresAt` returns `exp * 1000` for a token with payload `{"exp": 2000000000}` (base64url); null for `'garbage'` and when no token is stored.
- [ ] **Step 2: Run** `npm test` in `pulse-dashboard` — the new tests fail.
- [ ] **Step 3: Implement.** `refreshSession`: on failure, return `true` if `tokens.refresh()` is non-null and differs from the token it sent. `AuthContext.logout` calls `logoutSession()` (without awaiting before `setUser(null)`). `LiveContext.beforeConnect`: if `accessExpiresAt()` is null or within 30 s of `Date.now()`, `await refreshSession()` before setting the header.
- [ ] **Step 4: Run** `npm test` and `npm run lint` — PASS.
- [ ] **Step 5: Commit** `feat(dashboard): sign-out revokes the session; tabs share a rotated token; refresh before reconnecting`

### Finish

- [ ] Full backend suite + dashboard tests green; check commit authorship and messages; push the branch; update the review memory (item #8: refresh tokens and WebSocket expiry done).
