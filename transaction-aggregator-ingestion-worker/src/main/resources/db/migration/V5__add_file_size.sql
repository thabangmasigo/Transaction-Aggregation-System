-- A file's size in bytes, when known (uploads through the file API; optional in file events).
ALTER TABLE files ADD COLUMN size_bytes BIGINT;
