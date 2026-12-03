package com.transactionaggregation.ingestion.file;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.transactionaggregation.ingestion.file.storage.BadRecord;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * The {@code files} and {@code file_bad_records} tables. State changes are single
 * statements guarded by the state they start from, so a file never moves from a state it
 * isn't in (e.g. a cancelled file can't later complete).
 */
@Repository
public class FileRepository {

	private static final TypeReference<List<String>> STRINGS = new TypeReference<>() {
	};

	private final JdbcClient jdbc;

	private final JsonMapper jsonMapper;

	FileRepository(final JdbcClient jdbc, final JsonMapper jsonMapper) {
		this.jdbc = jdbc;
		this.jsonMapper = jsonMapper;
	}

	public Optional<TrackedFile> find(final String fileId) {
		return this.jdbc.sql("SELECT * FROM files WHERE file_id = :id").param("id", fileId).query(this::map).optional();
	}

	/** Records a newly received file, as {@code QUEUED}. */
	void insert(final ReceivedFile file) {
		this.jdbc.sql("""
				INSERT INTO files (file_id, state, location, file_name, source_system, business_date, format,
				    expected_record_count, event, received_at, updated_at, errors)
				VALUES (:id, 'QUEUED', :location, :fileName, :sourceSystem, :businessDate, :format, :expected,
				    CAST(:event AS jsonb), :receivedAt, :receivedAt, CAST(:errors AS jsonb))
				""").params(received(file)).update();
	}

	/**
	 * Queues again a file that ended {@code REJECTED}, {@code FAILED} or
	 * {@code CANCELLED}, with the new file event's details and its progress reset.
	 * @return whether it was queued
	 */
	@Transactional
	boolean requeue(final ReceivedFile file) {
		boolean queued = this.jdbc.sql("""
				UPDATE files SET state = 'QUEUED', location = :location, file_name = :fileName,
				    source_system = :sourceSystem, business_date = :businessDate, format = :format,
				    expected_record_count = :expected, event = CAST(:event AS jsonb), received_at = :receivedAt,
				    updated_at = :receivedAt, started_at = NULL, finished_at = NULL, checkpoint_record = 0,
				    checkpointed_at = NULL, records_created = 0, records_duplicate = 0, records_read = NULL,
				    columns = NULL, bad_records = NULL, bad_file = NULL, errors = CAST(:errors AS jsonb), attempts = 0,
				    next_attempt_at = NULL, last_error = NULL, cancel_requested = FALSE
				WHERE file_id = :id AND state IN ('REJECTED', 'FAILED', 'CANCELLED')
				""").params(received(file)).update() == 1;
		if (queued) {
			this.jdbc.sql("DELETE FROM file_bad_records WHERE file_id = :id").param("id", file.fileId()).update();
		}
		return queued;
	}

	/** The file being processed, if any. */
	Optional<TrackedFile> processing() {
		return this.jdbc.sql("SELECT * FROM files WHERE state = 'PROCESSING'").query(this::map).optional();
	}

	/**
	 * Starts the oldest queued file, if no file is being processed.
	 * @return its id
	 */
	Optional<String> startNext(final Instant now) {
		return this.jdbc.sql("""
				UPDATE files SET state = 'PROCESSING', started_at = :now, updated_at = :now
				WHERE file_id = (SELECT file_id FROM files WHERE state = 'QUEUED'
				                 ORDER BY received_at, file_id LIMIT 1 FOR UPDATE SKIP LOCKED)
				  AND NOT EXISTS (SELECT 1 FROM files WHERE state = 'PROCESSING')
				RETURNING file_id
				""").param("now", timestamp(now)).query(String.class).optional();
	}

	/**
	 * Saves the outcome of a batch: its records that couldn't be stored, and the
	 * checkpoint after it. One transaction, so a restart never loses failures or counts
	 * records twice.
	 * @return whether cancelling the file was requested meanwhile (or it's no longer
	 * being processed)
	 */
	@Transactional
	boolean checkpoint(final String fileId, final Checkpoint checkpoint, final List<BadRecord> bad, final Instant now) {
		for (BadRecord record : bad) {
			// A record seen again after a restart keeps its first outcome.
			this.jdbc.sql("""
					INSERT INTO file_bad_records (file_id, record_number, reason, errors, payload)
					VALUES (:id, :number, :reason, CAST(:errors AS jsonb), :payload)
					ON CONFLICT DO NOTHING
					""")
				.param("id", fileId)
				.param("number", record.recordNumber())
				.param("reason", record.reason())
				.param("errors", json(record.errors()))
				.param("payload", record.payload())
				.update();
		}
		return this.jdbc.sql("""
				UPDATE files SET checkpoint_record = :checkpoint, checkpointed_at = :now, updated_at = :now,
				    records_created = :created, records_duplicate = :duplicate,
				    attempts = 0, next_attempt_at = NULL, last_error = NULL
				WHERE file_id = :id AND state = 'PROCESSING'
				RETURNING cancel_requested
				""")
			.param("id", fileId)
			.param("checkpoint", checkpoint.record())
			.param("created", checkpoint.created())
			.param("duplicate", checkpoint.duplicate())
			.param("now", timestamp(now))
			.query(Boolean.class)
			.optional()
			.orElse(true);
	}

	/**
	 * The whole file has been read and sent; what's left is writing its bad-transactions
	 * file.
	 */
	void read(final String fileId, final long recordsRead, final List<String> columns, final List<String> warnings,
			final Instant now) {
		this.jdbc
			.sql("""
					UPDATE files SET records_read = :read, columns = CAST(:columns AS jsonb), errors = CAST(:warnings AS jsonb),
					    updated_at = :now
					WHERE file_id = :id AND state = 'PROCESSING'
					""")
			.param("id", fileId)
			.param("read", recordsRead)
			.param("columns", json(columns))
			.param("warnings", json(warnings))
			.param("now", timestamp(now))
			.update();
	}

	/** The file's records that couldn't be stored, in record number order. */
	List<BadRecord> badRecords(final String fileId) {
		return this.jdbc.sql("""
				SELECT record_number, reason, errors::text AS errors, payload FROM file_bad_records
				WHERE file_id = :id ORDER BY record_number
				""")
			.param("id", fileId)
			.query((rs, row) -> new BadRecord(rs.getLong("record_number"), rs.getString("reason"),
					this.jsonMapper.readValue(rs.getString("errors"), STRINGS), rs.getString("payload")))
			.list();
	}

	/**
	 * Reading failed for a passing reason; try again from the checkpoint at
	 * {@code nextAttemptAt}.
	 */
	void retryLater(final String fileId, final int attempts, final Instant nextAttemptAt, final String error,
			final Instant now) {
		this.jdbc.sql("""
				UPDATE files SET attempts = :attempts, next_attempt_at = :next, last_error = :error, updated_at = :now
				WHERE file_id = :id AND state = 'PROCESSING'
				""")
			.param("id", fileId)
			.param("attempts", attempts)
			.param("next", timestamp(nextAttemptAt))
			.param("error", error)
			.param("now", timestamp(now))
			.update();
	}

	/** Asks processing of a file to stop at its next checkpoint. */
	boolean requestCancel(final String fileId, final Instant now) {
		return this.jdbc.sql("""
				UPDATE files SET cancel_requested = TRUE, updated_at = :now WHERE file_id = :id AND state = 'PROCESSING'
				""").param("id", fileId).param("now", timestamp(now)).update() == 1;
	}

	/**
	 * Moves a file that isn't final yet to a final state.
	 * @param errors replaces the file's errors; {@code null} keeps them
	 * @return whether it moved (not if it was already final)
	 */
	boolean finish(final String fileId, final FileState state, final Long badRecords, final String badFile,
			final List<String> errors, final Instant now) {
		return this.jdbc.sql("""
				UPDATE files SET state = :state, finished_at = :now, updated_at = :now, bad_records = :badRecords,
				    bad_file = :badFile, errors = CASE WHEN :replaceErrors THEN CAST(:errors AS jsonb) ELSE errors END
				WHERE file_id = :id AND state IN ('QUEUED', 'PROCESSING')
				""")
			.param("id", fileId)
			.param("state", state.name())
			.param("now", timestamp(now))
			.param("badRecords", badRecords)
			.param("badFile", badFile)
			.param("replaceErrors", errors != null)
			.param("errors", json((errors != null) ? errors : List.of()))
			.update() == 1;
	}

	/** Counts and ages of files not yet final, for metrics. */
	Backlog backlog() {
		return this.jdbc.sql("""
				SELECT count(*) FILTER (WHERE state = 'QUEUED') AS queued,
				       count(*) FILTER (WHERE state = 'PROCESSING') AS processing,
				       min(received_at) FILTER (WHERE state = 'QUEUED') AS oldest_queued,
				       min(COALESCE(checkpointed_at, started_at)) FILTER (WHERE state = 'PROCESSING') AS last_progress
				FROM files WHERE state IN ('QUEUED', 'PROCESSING')
				""")
			.query((rs, row) -> new Backlog(rs.getLong("queued"), rs.getLong("processing"),
					instant(rs, "oldest_queued"), instant(rs, "last_progress")))
			.single();
	}

	private Map<String, Object> received(final ReceivedFile file) {
		Map<String, Object> params = new HashMap<>();
		params.put("id", file.fileId());
		params.put("location", file.location());
		params.put("fileName", file.fileName());
		params.put("sourceSystem", file.sourceSystem());
		params.put("businessDate", file.businessDate());
		params.put("format", file.format());
		params.put("expected", file.expectedRecordCount());
		params.put("event", file.event());
		params.put("receivedAt", timestamp(file.receivedAt()));
		params.put("errors", json(file.errors()));
		return params;
	}

	private TrackedFile map(final ResultSet rs, final int row) throws SQLException {
		return new TrackedFile(rs.getString("file_id"), FileState.valueOf(rs.getString("state")),
				rs.getString("location"), rs.getString("file_name"), rs.getString("source_system"),
				rs.getObject("business_date", LocalDate.class), rs.getString("format"),
				rs.getObject("expected_record_count", Long.class), instant(rs, "received_at"),
				instant(rs, "started_at"), instant(rs, "finished_at"), rs.getLong("checkpoint_record"),
				instant(rs, "checkpointed_at"), rs.getLong("records_created"), rs.getLong("records_duplicate"),
				rs.getObject("records_read", Long.class), read(rs.getString("columns")),
				rs.getObject("bad_records", Long.class), rs.getString("bad_file"), read(rs.getString("errors")),
				rs.getInt("attempts"), instant(rs, "next_attempt_at"), rs.getString("last_error"),
				rs.getBoolean("cancel_requested"));
	}

	private List<String> read(final String json) {
		return (json != null) ? this.jsonMapper.readValue(json, STRINGS) : null;
	}

	private String json(final Object value) {
		return this.jsonMapper.writeValueAsString(value);
	}

	private static OffsetDateTime timestamp(final Instant instant) {
		return (instant != null) ? instant.atOffset(ZoneOffset.UTC) : null;
	}

	private static Instant instant(final ResultSet rs, final String column) throws SQLException {
		OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
		return (value != null) ? value.toInstant() : null;
	}

	/** Counts and ages of files not yet final. */
	record Backlog(long queued, long processing, Instant oldestQueued, Instant lastProgress) {

	}

	/** Progress after a batch: the last record sent, and the file's totals so far. */
	record Checkpoint(long record, long created, long duplicate) {

	}

}
