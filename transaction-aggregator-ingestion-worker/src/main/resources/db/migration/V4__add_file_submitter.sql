-- Who submitted a file, when known: a user's id for files uploaded through the file API, which lists each user's own
-- files, newest first. Files announced only by a file event have none.
ALTER TABLE files ADD COLUMN submitted_by VARCHAR(255);

CREATE INDEX ix_files_submitted_by ON files (submitted_by, received_at DESC);
