-- Spring Modulith 2 tracks each publication's lifecycle (spring-modulith-events-jdbc 2.1
-- schemas/v2/schema-postgresql.sql). Rows written by 1.x get the status they would have had.
ALTER TABLE event_publication ADD COLUMN IF NOT EXISTS status TEXT;
ALTER TABLE event_publication ADD COLUMN IF NOT EXISTS completion_attempts INT;
ALTER TABLE event_publication ADD COLUMN IF NOT EXISTS last_resubmission_date TIMESTAMP WITH TIME ZONE;

UPDATE event_publication
SET status = CASE WHEN completion_date IS NULL THEN 'PUBLISHED' ELSE 'COMPLETED' END
WHERE status IS NULL;
