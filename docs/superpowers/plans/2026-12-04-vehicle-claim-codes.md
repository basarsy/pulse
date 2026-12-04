# Vehicle claim codes Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Only staff register vehicles (unowned, with a one-time claim code); owners claim a vehicle with VIN + claim code, with failed claims throttled.

**Architecture:** The Redis failure counter behind `LoginThrottle` becomes a shared `common` component used by sign-in and by claiming. The `vehicle` module gains a claim-code helper, a nullable `claim_code_hash` column, a staff-only register endpoint that returns the code once, and an owner claim endpoint guarded by a row lock. The demo seeds two unclaimed vehicles; the dashboard gets a claim form for owners and a register form (showing the code) for staff.

**Tech Stack:** Spring Boot 3.3.5 / Java 21, Spring Modulith, JPA + Flyway (Postgres), Redis + Resilience4j; React 18 + TypeScript + Vitest.

**Spec:** `docs/superpowers/specs/2026-12-04-vehicle-claim-codes-design.md`

## Global Constraints

- Claim code: 8 random characters from Crockford base32 `0123456789ABCDEFGHJKMNPQRSTVWXYZ` (`SecureRandom`), displayed `XXXX-XXXX`; input normalised by uppercasing and removing `-` and whitespace.
- Stored as SHA-256 lowercase hex (64 chars) of the **normalised** code in `vehicles.claim_code_hash VARCHAR(64) NULL` (Flyway **V12**; V11 is the latest). The raw code is never stored or logged.
- Register: `POST /api/v1/vehicles`, roles `DEALER_STAFF`, `FLEET_ADMIN`, `SYSTEM_ADMIN` only; vehicle has **no owner**; response `201 {"vehicle": VehicleResponse, "claimCode": "XXXX-XXXX"}`.
- Claim: `POST /api/v1/vehicles/claim` body `{"vin", "claimCode"}`, role `OWNER`; success `200` VehicleResponse; every failure `400` message exactly `Invalid VIN or claim code`; audit `VEHICLE_CLAIMED`.
- Claim throttling: 5 failures per user per 15-minute fixed window → `429` with `Retry-After` seconds, message exactly `Too many failed claim attempts. Try again later.`; sign-in keeps its message `Too many failed sign-in attempts. Try again later.` and behaviour.
- Throttles fail open while Redis is unreachable (counted, rate-limited warn log), sharing the `redisRateLimit` circuit breaker.
- Every `@Scheduled` job needs a `@SchedulerLock` (no new jobs expected). Spring Modulith boundaries enforced by `ModularityTests`.
- Demo claim codes (fixed, published in README): `7K2Q-M9XD` and `4RHN-8V3T`.
- Commits as the configured git user (`basarsy`), no Co-Authored-By trailer, no Claude/Anthropic mention.
- Backend tests: `./mvnw -pl pulse-monolith verify` from the repo root (Docker running). Dashboard: `npm test`, `npm run lint`, `npm run build` in `pulse-dashboard`.

## Review Focus

1. Two owners claiming the same vehicle with the right code at the same time: exactly one wins; the other gets the generic 400 (Task 2 concurrency test).
2. A claim code used once must not work again, even by the same user (Task 2 test).
3. A claimed vehicle's code hash is cleared; responses never contain the hash; `claimCode` appears only in the register response (Task 2 tests).
4. Owners (and family members) can no longer register vehicles: `403` (Task 2 test); existing integration tests still pass via the helper.
5. Codes typed with lowercase, spaces or without the dash still claim (Task 2 test).

---

### Task 1: Shared failure throttle

**Files:**
- Create: `pulse-monolith/src/main/java/com/pulse/connected/common/FailureThrottle.java` (+ whatever factory/config the builder needs in `common`)
- Create: `pulse-monolith/src/main/java/com/pulse/connected/common/exception/ThrottledException.java`
- Modify: `common/GlobalExceptionHandler.java` (map `ThrottledException` → 429 + `Retry-After`)
- Modify/Delete: `auth/LoginThrottle.java`, `auth/LoginThrottledException.java`, `auth/SecurityExceptionHandler.java`, `auth/AuthService.java`
- Test: move/adapt `auth/LoginThrottleTest.java` to `common/FailureThrottleTest.java`; `auth/LoginThrottlingTest.java` must pass unchanged.

**Interfaces:**
- Produces: `FailureThrottle` with `Optional<Duration> lockedFor(String key)`, `void recordFailure(String key)`, `void reset(String key)`, configured with a Redis key prefix, max failures, window and a skip-counter metric name; a way for other modules to obtain an instance (e.g. `FailureThrottles.create(String name, int maxFailures, Duration window)` bean). `ThrottledException(String message, Duration retryAfter)` with `retryAfter()`.
- Sign-in uses prefix `login:failures:`, 5 failures, 15 min, metric `pulse.auth.login-throttle.skipped` (keep these so existing keys/metrics are unchanged).

- [ ] Step 1: Move the fail-open unit tests to `FailureThrottleTest` against the new type (same two cases), plus `lockedFor_ReturnsTheTimeLeftOnceTheLimitIsReached` (mock: value "5", expire 120 s → `Duration.ofSeconds(120)`). Run → compile failure.
- [ ] Step 2: Implement by extracting `LoginThrottle`'s logic; `AuthService` throws `ThrottledException("Too many failed sign-in attempts. Try again later.", retryAfter)`; remove `LoginThrottledException` and its handler (GlobalExceptionHandler handles it; keep `RateLimitExceededException` as is).
- [ ] Step 3: Run `FailureThrottleTest`, `LoginThrottlingTest`, `AuthServiceTest`, `ModularityTests` → PASS; then the full backend suite.
- [ ] Step 4: Commit `refactor: one Redis failure throttle shared by sign-in and future limits`

### Task 2: Staff register, owners claim

**Files:**
- Create: `db/migration/V12__vehicle_claim_codes.sql`
- Create: `vehicle/ClaimCodes.java` (generate, normalise, hash)
- Create: `vehicle/dto/ClaimVehicleRequest.java` (`@NotBlank vin`, `@NotBlank claimCode`), `vehicle/dto/RegisteredVehicleResponse.java` (`VehicleResponse vehicle, String claimCode`)
- Modify: `vehicle/Vehicle.java` (`claimCodeHash`), `vehicle/VehicleRepository.java` (`findByVinForUpdate` with `PESSIMISTIC_WRITE`), `vehicle/VehicleService.java`, `vehicle/VehicleController.java`
- Modify: `AbstractIntegrationTest.java` (helper `createVehicle(ownerToken[, model])` = staff registers + owner claims; add `staffToken()`), `vehicle/VehicleServiceTest.java`
- Test: `vehicle/ClaimCodesTest.java`, `vehicle/VehicleClaimTest.java` (extends `AbstractIntegrationTest`)

**Interfaces:**
- Consumes: Task 1's `FailureThrottle` (claim prefix `vehicle-claim:failures:`, key = user id, 5 / 15 min, metric `pulse.vehicles.claim-throttle.skipped`), `ThrottledException`.
- Produces: `VehicleService.registerVehicle(CreateVehicleRequest, User actor): RegisteredVehicleResponse`; `VehicleService.claimVehicle(ClaimVehicleRequest, User owner): VehicleResponse`; endpoints per Global Constraints; `ClaimCodes.generate(): String` (formatted), `ClaimCodes.normalise(String): String`, `ClaimCodes.hash(String normalised): String`.

- [ ] Step 1: Write failing tests.
  - `ClaimCodesTest`: generated code matches `^[0-9A-HJKMNP-TV-Z]{4}-[0-9A-HJKMNP-TV-Z]{4}$`; `normalise(" 7k2q m9xd ")` and `normalise("7K2Q-M9XD")` both equal `"7K2QM9XD"`; `hash` is 64 lowercase hex and equals for equal normalised input.
  - `VehicleClaimTest`:
    - `staffRegistersAnUnownedVehicleAndGetsACode`: staff POST → 201, `vehicle.ownerId` null, `claimCode` matches the format.
    - `ownerCannotRegisterVehicles`: owner POST `/vehicles` → 403.
    - `ownerClaimsWithVinAndCode`: → 200, `ownerId` = owner; then GET `/vehicles` lists it; the vehicle detail JSON has no `claimCode`/hash field.
    - `codeWorksOnce`: second claim (same or other owner) → 400 `Invalid VIN or claim code`.
    - `wrongCodeUnknownVinAndClaimedVehicleLookTheSame`: each → 400 with the identical message.
    - `codeIsForgivingAboutCaseSpacesAndDash`: lowercase, spaces, no dash → 200.
    - `fiveFailedClaimsThrottleTheUser`: 5 wrong codes → 6th attempt (even right code) 429, `Retry-After` in (0, 900], message per constraints.
    - `concurrentClaimsOfOneVehicle_ExactlyOneWins`: two owners, same right code, two threads started together (latch) → statuses {200, 400}; final owner is the 200 one.
  - Update `VehicleServiceTest` register cases to the new signature/behaviour (unowned, code returned, duplicate VIN still 409).
- [ ] Step 2: Run them → failures for the expected reasons (404/405 for claim, 201 for owner register, etc.).
- [ ] Step 3: Implement. Register: `@PreAuthorize("hasAnyRole('DEALER_STAFF', 'FLEET_ADMIN', 'SYSTEM_ADMIN')")`; audit `VEHICLE_REGISTERED` with the staff actor. Claim: `@PreAuthorize("hasRole('OWNER')")`, check throttle first (by user id), then `findByVinForUpdate(vin.toUpperCase(Locale.ROOT))`; on any mismatch record a failure and throw `BadRequestException("Invalid VIN or claim code")`; on success set owner, clear hash, reset the throttle, audit. Compare hashes with `MessageDigest.isEqual`. Update the helper in `AbstractIntegrationTest` (staff user created through `UserRepository` + `PasswordEncoder` with role `DEALER_STAFF`, then logged in) so every existing integration test keeps working unchanged.
- [ ] Step 4: Run the new tests, then the full backend suite → PASS.
- [ ] Step 5: Commit `feat(vehicle): staff register vehicles with a one-time claim code; owners claim with VIN and code`

### Task 3: Demo vehicles to claim

**Files:**
- Modify: `demo/DemoDataSeeder.java`, `README.md` ("Try the demo" + the Security bullet), `pulse-platform-spec.md` (§7 API table: register is staff-only, claim row)
- Test: `DemoDataSeederTest.java`

**Interfaces:**
- Consumes: `ClaimCodes.hash(ClaimCodes.normalise(code))` (or a vehicle-module method for seeding a claimable vehicle — keep module boundaries: `demo` may use only `vehicle`'s exposed API).

- [ ] Step 1: Failing test in `DemoDataSeederTest`: after seeding, two vehicles have no owner and claiming them with `7K2Q-M9XD` / `4RHN-8V3T` succeeds (service-level or HTTP, matching the test's existing style).
- [ ] Step 2: Implement: two extra unowned vehicles (model/VIN pattern like the existing demo fleet, distinct VINs) with those codes' hashes; README lists them ("sign in as the owner and claim `<VIN>` with `7K2Q-M9XD`"); Security bullet mentions claim codes; platform spec updated.
- [ ] Step 3: Full backend suite → PASS.
- [ ] Step 4: Commit `feat(demo): two unclaimed demo vehicles with published claim codes`

### Task 4: Dashboard claim and register forms

**Files:**
- Modify: `pulse-dashboard/src/api/endpoints.ts` (`vehicleApi.register` returns `{ vehicle, claimCode }`; add `vehicleApi.claim(vin, claimCode)`), `src/api/types.ts` (`RegisteredVehicle`; `STAFF_ROLES = ['DEALER_STAFF', 'FLEET_ADMIN', 'SYSTEM_ADMIN']`), `src/context/auth.ts`/`AuthContext.tsx` (expose `canRegisterVehicles`), `src/pages/VehicleListPage.tsx` (owners: "Claim a vehicle" form; staff: "Register a vehicle" form that, after success, shows the claim code in a prominent mono block with "Give this code to the owner — it is shown only once" and a copy button), `src/pages/DashboardPage.tsx` (the "Register a vehicle" shortcut becomes "Claim a vehicle" for owners)
- Test: `src/api/endpoints.test.ts` (new; or extend an existing api test) — `vehicleApi.claim` POSTs `/api/v1/vehicles/claim` with `{"vin":"WBA…","claimCode":"7K2Q-M9XD"}` (VIN trimmed + uppercased, code sent as typed).

- [ ] Step 1: Write the endpoints test → fails (no `claim`).
- [ ] Step 2: Implement endpoints, types, role flag, both forms, the shortcut. Keep the existing page styles (`styles.form`, `Panel`, `Button`).
- [ ] Step 3: `npm test`, `npm run lint`, `npm run build` → PASS.
- [ ] Step 4: Commit `feat(dashboard): owners claim vehicles with a code; staff register and see the code once`

### Finish

- [ ] Full backend + dashboard suites green; authorship check; push; update review memory (#8 done).
