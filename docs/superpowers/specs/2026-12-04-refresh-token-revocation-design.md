# Refresh-token revocation and WebSocket session expiry

Review item #8 (security gaps), first part. Pulse is a portfolio project: the goal is the security
pattern a reviewer recognises, done properly and tested, without production extras (admin
consoles, "log out everywhere" UI, emails).

## Problem

- Refresh tokens are stateless JWTs valid for 24 h. Logout only clears the browser's storage, so a
  leaked refresh token keeps minting access tokens until it expires, and nothing can revoke it.
- A STOMP session is authenticated once, on CONNECT. It keeps receiving live updates after its
  access token (1 h) has expired.

## Approaches

1. **Stored, rotating refresh tokens with reuse detection (chosen).** Each refresh token is a DB
   row (hashed). Using it issues a new pair and retires it; reusing a retired token revokes the
   whole login session ("token family"). Logout revokes the family. The pattern OAuth 2.0 Security
   BCP recommends; one table.
2. Redis denylist of logged-out token IDs. Simpler, but no rotation or theft detection, and puts
   Redis on the login path (today it only backs live updates and rate limits).
3. Per-user token version bumped on logout. Smallest, but logs out every device and can't detect
   theft.

For the WebSocket, checking expiry on inbound frames doesn't work: the dashboard only receives.
A periodic sweep doesn't fit either: every `@Scheduled` job here holds a cluster-wide ShedLock
(enforced by `ScheduledJobLockCoverageTest`), but sessions are local to the replica that holds
them. So each session schedules its own close.

## Design

**Refresh tokens**
- New table `refresh_tokens` (Flyway V11): `id`, `user_id`, `family_id`, `token_hash` (SHA-256 of
  the token, unique), `expires_at`, `created_at`, `revoked_at`, `replaced_at`. Raw tokens are
  never stored.
- The refresh token becomes an opaque random value (256 bits, base64url) instead of a JWT: its
  state lives in the DB, so a signature adds nothing. Access tokens stay JWTs.
- Login/register start a new family. `POST /auth/refresh`, under a row lock on the presented token:
  - unknown, expired or revoked family → 401;
  - already replaced → **reuse**: revoke the family, audit `REFRESH_TOKEN_REUSE`, 401. Exception:
    if it was replaced less than 10 s ago, 401 without revoking (two dashboard tabs share
    localStorage and may refresh at the same moment);
  - otherwise mark it replaced, issue a new token in the same family, return the new pair.
- `POST /auth/logout` (body: refresh token, no access token required) revokes the family; 204
  whether or not the token was known, so it can't be used to probe tokens.
- Expired rows are deleted by a daily ShedLock'd job.

**WebSocket expiry**
- On CONNECT, `StompAuthChannelInterceptor` reads the access token's expiry and schedules, on a
  `TaskScheduler`, a close of that WebSocket session at that instant; DISCONNECT cancels it.
- The close is done through a `WebSocketHandlerDecorator` that keeps the replica's open sessions
  by id. The dashboard's existing reconnect then connects with a fresh token.

**Dashboard**
- Logout reads the refresh token, clears storage, then calls `/auth/logout` (`keepalive`).
- If a refresh fails but localStorage already holds a different refresh token, another tab has
  just rotated it: use that instead of ending the session.
- Before a STOMP (re)connect, refresh first if the access token is expired or about to expire, so
  the reconnect after a server-side close succeeds at once.

## Non-goals

"Log out everywhere", session list UI, revoking access tokens (they stay valid ≤ 1 h; the
WebSocket close bounds live sessions the same way). Login throttling, password rules and vehicle
claiming are separate follow-ups.

## Left to the builder

Names, the exact grace constant, cleanup schedule, how the decorator is wired.
