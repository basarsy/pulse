-- One-time claim code for a vehicle registered by dealer staff and not yet claimed by an owner.
-- Only the SHA-256 hex of the normalised code is kept, never the code itself. NULL once claimed
-- (and for vehicles that already have an owner).
ALTER TABLE vehicles ADD COLUMN claim_code_hash VARCHAR(64) NULL;
