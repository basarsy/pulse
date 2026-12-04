-- Stored refresh tokens. Only the SHA-256 hex of a token is kept, never the token itself. Tokens
-- rotate within a family (one login): rotating stamps replaced_at and issues the next token, and
-- reusing a replaced token after the grace window revokes the family (revoked_at on every row).
CREATE TABLE refresh_tokens (
    id          UUID                     NOT NULL PRIMARY KEY,
    user_id     UUID                     NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    family_id   UUID                     NOT NULL,
    token_hash  VARCHAR(64)              NOT NULL UNIQUE,
    expires_at  TIMESTAMP WITH TIME ZONE NOT NULL,
    created_at  TIMESTAMP WITH TIME ZONE NOT NULL,
    replaced_at TIMESTAMP WITH TIME ZONE,
    revoked_at  TIMESTAMP WITH TIME ZONE
);

CREATE INDEX idx_refresh_tokens_family_id ON refresh_tokens (family_id);
CREATE INDEX idx_refresh_tokens_expires_at ON refresh_tokens (expires_at);
