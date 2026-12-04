# Vehicle claim codes

Review item #8 (security gaps), last part. Portfolio project: the recognisable pattern, tested, no
production extras.

## Problem

`POST /api/v1/vehicles` lets any signed-in owner register any VIN not yet in the system and become
its owner. A VIN is printed on the windshield, so anyone can claim someone else's car first; the
real owner then gets a 409 with no way out.

## Approaches

1. **Claim code at handover (chosen).** Staff register the vehicle unowned and get a one-time claim
   code (like a pairing code on the handover papers); the owner claims it with VIN + code. The
   device-pairing pattern, and owners keep a self-service flow.
2. Dealer assigns the owner by email: smallest, but owners lose "add a vehicle".
3. The car confirms the pairing over Kafka: most realistic, needs the simulator to play the car;
   too much for this gap.

## Design

**Registering (staff)**
- `POST /api/v1/vehicles` is limited to `DEALER_STAFF`, `FLEET_ADMIN`, `SYSTEM_ADMIN`. It creates
  the vehicle **without an owner** and returns `201 {"vehicle": {...}, "claimCode": "7KQ2-M9XD"}`.
  The code appears only in this response.
- Code: 8 random characters from Crockford base32 (no I, L, O, U), shown as `XXXX-XXXX` (40 bits).
  Stored as SHA-256 hex in a new nullable `vehicles.claim_code_hash` column (Flyway V12); existing
  vehicles have none.

**Claiming (owner)**
- `POST /api/v1/vehicles/claim` `{"vin", "claimCode"}` (role `OWNER`). The code is normalised
  (uppercase, dashes and spaces removed) and the VIN uppercased.
- Under a row lock on the vehicle: if the VIN exists, has no owner and the code's hash matches,
  the caller becomes the owner and the hash is cleared (single use) → `200` with the vehicle;
  audit `VEHICLE_CLAIMED`.
- Every failure (unknown VIN, wrong code, already claimed) is the same `400 "Invalid VIN or claim
  code"`, so the endpoint doesn't reveal which VINs exist or are claimed.
- Failed claims are throttled per user like sign-ins: 5 failures in 15 minutes → `429` with
  `Retry-After`. The Redis failure counter behind `LoginThrottle` becomes one shared component
  (key prefix, limit, window; fails open) used by both.

**Dashboard**
- Owners: the vehicle list's "register vehicle" form becomes "Claim a vehicle" (VIN + claim code).
- Staff and admins: a "Register a vehicle" form (VIN, model, year) that shows the claim code once,
  with a note to hand it to the owner.

**Demo and tests**
- The demo seeder adds two unclaimed vehicles with fixed claim codes, listed in the README's
  "Try the demo" (the seeder already publishes demo passwords).
- The integration-test helper `createVehicle(ownerToken)` keeps its signature: it registers the
  vehicle as a staff user and claims it with the owner's token, so existing tests don't change.

## Non-goals

Releasing or transferring ownership, reissuing a lost code, code expiry, per-VIN throttling.

## Left to the builder

Names, the shared throttle's shape, where the staff test user comes from, UI layout details.
