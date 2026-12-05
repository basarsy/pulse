-- Failures of the current stage the operator accepted by resuming a rollout. The stage is only
-- auto-paused again after a failure beyond these; without it a resumed stage, still over the
-- threshold, paused again on the next progress event and could never be resumed.
ALTER TABLE rollout_campaigns ADD COLUMN accepted_failures BIGINT NOT NULL DEFAULT 0;
