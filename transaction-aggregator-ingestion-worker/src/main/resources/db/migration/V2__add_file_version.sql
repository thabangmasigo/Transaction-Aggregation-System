-- Optimistic locking for the files table (JPA @Version): a change based on a stale read of a file fails instead of
-- silently overwriting a concurrent one, such as a cancel request arriving while a checkpoint is being saved.
ALTER TABLE files ADD COLUMN version BIGINT NOT NULL DEFAULT 0;
