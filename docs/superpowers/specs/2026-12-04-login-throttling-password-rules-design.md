# Login throttling and password rules

Review item #8 (security gaps), second part. Portfolio project: the recognisable pattern, tested,
no production extras.

## Problem

- Login has no throttling: a password can be guessed at full speed.
- Registration accepts 6-character passwords.

## Approaches

1. **Redis failure counter per account (chosen).** Same building blocks as `CommandRateLimiter`
   (fixed window, fails open, circuit breaker).
2. Failure count and lock-until columns on `users`: durable, but a DB write on every failed attempt.
3. Per-IP throttling: needs the real client address through nginx and the ingress (not configured),
   and alone it doesn't stop a distributed guesser on one account.

## Design

- **Passwords:** registration requires 8–72 characters and at most 72 UTF-8 bytes (8: NIST SP 800-63B minimum; 72: bcrypt
  ignores bytes beyond it). Login doesn't check length, so existing shorter passwords still work.
  The dashboard's sign-up form uses the same bounds.
- **Throttling:** 5 failed sign-ins for one (normalised) email within a 15-minute fixed window →
  every further attempt, even with the right password, gets `429` with `Retry-After` (seconds left
  in the window) and no password check. A successful sign-in clears the count. Unknown emails are
  counted too and checked against a dummy hash, so neither the response nor its timing reveals
  whether an account exists. Each attempt is counted (one atomic Redis INCR) before the password
  check, so parallel guesses can't all slip in while bcrypt runs.
- Redis down: the throttle is skipped (logged, counted), as for commands, behind a circuit breaker.
- Known trade-off, documented in the README: knowing someone's email lets you lock them out for 15
  minutes.
