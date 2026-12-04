-- Leader election for file processing: one row, the lease of the worker instance that processes files. The leader
-- renews the lease before it expires; once it has expired, any instance may take it over. File progress and final
-- states are only written while the writer's lease is current, so an instance that lost leadership (e.g. it stalled
-- past its lease) can't overwrite the new leader's work. Times are the database's, so instances' clocks don't matter.
CREATE TABLE file_processing_leader (
    id           SMALLINT      PRIMARY KEY CHECK (id = 1),
    holder       VARCHAR(255)  NOT NULL,
    acquired_at  TIMESTAMPTZ   NOT NULL,
    renewed_at   TIMESTAMPTZ   NOT NULL,
    expires_at   TIMESTAMPTZ   NOT NULL
);
