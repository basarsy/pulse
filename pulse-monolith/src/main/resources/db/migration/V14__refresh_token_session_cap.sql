-- A sign-in session (token family) ends at a fixed time, however often it is refreshed: each
-- rotation used to grant a fresh lifetime, so a stolen token kept refreshing lived forever.
ALTER TABLE refresh_tokens ADD COLUMN session_expires_at TIMESTAMP WITH TIME ZONE;

-- Existing families: 7 days (the default pulse.security.jwt.session-max-ms) from their oldest
-- remaining token, i.e. from sign-in unless older rows were purged.
UPDATE refresh_tokens t
SET session_expires_at = f.started_at + INTERVAL '7 days'
FROM (SELECT family_id, MIN(created_at) AS started_at FROM refresh_tokens GROUP BY family_id) f
WHERE t.family_id = f.family_id;

ALTER TABLE refresh_tokens ALTER COLUMN session_expires_at SET NOT NULL;
