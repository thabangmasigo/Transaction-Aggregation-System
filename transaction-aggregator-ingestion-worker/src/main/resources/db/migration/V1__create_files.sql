-- Input files the worker has been told about, and how far it has got with each.
CREATE TABLE files (
    file_id                VARCHAR(100)  PRIMARY KEY,
    state                  VARCHAR(20)   NOT NULL CHECK (state IN
                               ('QUEUED', 'PROCESSING', 'COMPLETED', 'REJECTED', 'FAILED', 'CANCELLED')),

    -- From the file event
    location               VARCHAR(1024),
    file_name              VARCHAR(255),
    source_system          VARCHAR(50),
    business_date          DATE,
    format                 VARCHAR(10),
    expected_record_count  BIGINT,
    event                  JSONB         NOT NULL,  -- the file event as received

    received_at            TIMESTAMPTZ   NOT NULL,
    started_at             TIMESTAMPTZ,
    finished_at            TIMESTAMPTZ,              -- reached a final state
    updated_at             TIMESTAMPTZ   NOT NULL,

    -- Progress. Records up to and including checkpoint_record have been sent to the API and their failures saved;
    -- processing resumes after it.
    checkpoint_record      BIGINT        NOT NULL DEFAULT 0,
    checkpointed_at        TIMESTAMPTZ,
    records_created        BIGINT        NOT NULL DEFAULT 0,
    records_duplicate      BIGINT        NOT NULL DEFAULT 0,
    records_read           BIGINT,                  -- set once the whole file has been read
    columns                JSONB,                   -- CSV header, for the bad-transactions file

    -- Outcome
    bad_records            BIGINT,
    bad_file               VARCHAR(1024),
    errors                 JSONB         NOT NULL DEFAULT '[]',  -- why rejected/failed, or warnings

    -- Retrying a file that failed for a passing reason (S3 or the API unavailable)
    attempts               INT           NOT NULL DEFAULT 0,
    next_attempt_at        TIMESTAMPTZ,
    last_error             TEXT,

    cancel_requested       BOOLEAN       NOT NULL DEFAULT FALSE
);

-- The queue: oldest received first.
CREATE INDEX ix_files_queued ON files (received_at) WHERE state = 'QUEUED';

-- Files are processed one at a time.
CREATE UNIQUE INDEX ux_files_processing ON files ((TRUE)) WHERE state = 'PROCESSING';

-- Records of a file that couldn't be stored, saved with each checkpoint; the bad-transactions file is written from
-- them once the file has been read.
CREATE TABLE file_bad_records (
    file_id        VARCHAR(100)  NOT NULL REFERENCES files (file_id) ON DELETE CASCADE,
    record_number  BIGINT        NOT NULL,
    reason         VARCHAR(20)   NOT NULL,  -- UNREADABLE, INVALID, CONFLICT, REJECTED
    errors         JSONB         NOT NULL,
    payload        TEXT          NOT NULL,  -- the record as read
    PRIMARY KEY (file_id, record_number)
);

-- File outcome events, written in the same transaction as the final state they announce and sent to Kafka
-- afterwards, so an event is never lost or sent for a change that didn't happen.
CREATE TABLE outbox (
    id            BIGSERIAL    PRIMARY KEY,
    message_key   VARCHAR(255) NOT NULL,
    payload       JSONB        NOT NULL,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    published_at  TIMESTAMPTZ
);

CREATE INDEX ix_outbox_pending ON outbox (id) WHERE published_at IS NULL;
