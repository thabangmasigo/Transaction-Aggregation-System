package com.transactionaggregation.ingestion.file;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * A file the worker has been told about, its metadata and how far it has got (the
 * {@code files} table; see the migrations for what each column means). State changes go
 * through its methods, each of which only applies from the states it starts from, and
 * {@link Version optimistic locking} keeps a change based on a stale read from
 * overwriting a concurrent one.
 */
@Entity
@Table(name = "files")
public class TrackedFile {

	@Id
	private String fileId;

	@Enumerated(EnumType.STRING)
	private FileState state;

	private String location;

	private String fileName;

	private String sourceSystem;

	private LocalDate businessDate;

	private String format;

	private Long expectedRecordCount;

	/** The file event as received. */
	@JdbcTypeCode(SqlTypes.JSON)
	private String event;

	private Instant receivedAt;

	private Instant startedAt;

	private Instant finishedAt;

	private Instant updatedAt;

	/** Records up to and including this number are sent and their failures saved. */
	private long checkpointRecord;

	private Instant checkpointedAt;

	private long recordsCreated;

	private long recordsDuplicate;

	/** Set once the whole file has been read. */
	private Long recordsRead;

	/** The CSV header, for the bad-transactions file. */
	@JdbcTypeCode(SqlTypes.JSON)
	private List<String> columns;

	private Long badRecords;

	private String badFile;

	/** Why the file was rejected or failed, or warnings. */
	@JdbcTypeCode(SqlTypes.JSON)
	private List<String> errors = new ArrayList<>();

	private int attempts;

	private Instant nextAttemptAt;

	private String lastError;

	private boolean cancelRequested;

	/** Who submitted it, when known; the file API shows users their own files. */
	private String submittedBy;

	/** Its size in bytes, when known. */
	private Long sizeBytes;

	@Version
	private long version;

	protected TrackedFile() {
	}

	/** A newly received file, queued. */
	static TrackedFile queued(final ReceivedFile received) {
		TrackedFile file = new TrackedFile();
		file.fileId = received.fileId();
		file.state = FileState.QUEUED;
		file.receive(received);
		return file;
	}

	/**
	 * Queues again a file that ended rejected, failed or cancelled, with the new file
	 * event's details and its progress reset.
	 * @param received the new file event's details
	 * @return whether it was queued
	 */
	boolean requeue(final ReceivedFile received) {
		if (this.state != FileState.REJECTED && this.state != FileState.FAILED && this.state != FileState.CANCELLED) {
			return false;
		}
		this.state = FileState.QUEUED;
		receive(received);
		this.startedAt = null;
		this.finishedAt = null;
		this.checkpointRecord = 0;
		this.checkpointedAt = null;
		this.recordsCreated = 0;
		this.recordsDuplicate = 0;
		this.recordsRead = null;
		this.columns = null;
		this.badRecords = null;
		this.badFile = null;
		this.attempts = 0;
		this.nextAttemptAt = null;
		this.lastError = null;
		this.cancelRequested = false;
		return true;
	}

	private void receive(final ReceivedFile received) {
		this.location = received.location();
		this.fileName = received.fileName();
		this.sourceSystem = received.sourceSystem();
		this.businessDate = received.businessDate();
		this.format = received.format();
		this.expectedRecordCount = received.expectedRecordCount();
		this.event = received.event();
		this.receivedAt = received.receivedAt();
		this.updatedAt = received.receivedAt();
		this.errors = new ArrayList<>(received.errors());
		this.submittedBy = received.submittedBy();
		this.sizeBytes = received.sizeBytes();
	}

	void start(final Instant now) {
		if (this.state != FileState.QUEUED) {
			throw new IllegalStateException("File " + this.fileId + " can't start from " + this.state);
		}
		this.state = FileState.PROCESSING;
		this.startedAt = now;
		this.updatedAt = now;
	}

	/**
	 * Records progress after a batch, and clears any retry state.
	 * @param checkpoint the last record sent, and the file's totals so far
	 * @param now the current time
	 * @return whether cancelling the file was requested (or it's no longer being
	 * processed), so processing should stop
	 */
	boolean checkpoint(final FileTracking.Checkpoint checkpoint, final Instant now) {
		if (this.state != FileState.PROCESSING) {
			return true;
		}
		this.checkpointRecord = checkpoint.record();
		this.checkpointedAt = now;
		this.recordsCreated = checkpoint.created();
		this.recordsDuplicate = checkpoint.duplicate();
		this.attempts = 0;
		this.nextAttemptAt = null;
		this.lastError = null;
		this.updatedAt = now;
		return this.cancelRequested;
	}

	/** The whole file has been read and sent; its bad-transactions file is left. */
	void read(final long recordsRead, final List<String> columns, final List<String> warnings, final Instant now) {
		if (this.state == FileState.PROCESSING) {
			this.recordsRead = recordsRead;
			this.columns = new ArrayList<>(columns);
			this.errors = new ArrayList<>(warnings);
			this.updatedAt = now;
		}
	}

	/** Processing failed for a passing reason; try again from the checkpoint later. */
	void retryLater(final int attempts, final Instant nextAttemptAt, final String error, final Instant now) {
		if (this.state == FileState.PROCESSING) {
			this.attempts = attempts;
			this.nextAttemptAt = nextAttemptAt;
			this.lastError = error;
			this.updatedAt = now;
		}
	}

	/**
	 * Asks processing to stop at the next checkpoint.
	 * @param now the current time
	 * @return whether the file is being processed, so the request applies
	 */
	boolean requestCancel(final Instant now) {
		if (this.state != FileState.PROCESSING) {
			return false;
		}
		this.cancelRequested = true;
		this.updatedAt = now;
		return true;
	}

	/**
	 * Moves the file to a final state, unless it's in one already.
	 * @param finalState the state to move to
	 * @param badRecords records that couldn't be stored, for a completed file
	 * @param badFile where they were written
	 * @param errors replaces the file's errors; {@code null} keeps them
	 * @param now the current time
	 * @return whether it moved
	 */
	boolean finish(final FileState finalState, final Long badRecords, final String badFile, final List<String> errors,
			final Instant now) {
		if (this.state.isFinal()) {
			return false;
		}
		this.state = finalState;
		this.badRecords = badRecords;
		this.badFile = badFile;
		if (errors != null) {
			this.errors = new ArrayList<>(errors);
		}
		this.finishedAt = now;
		this.updatedAt = now;
		return true;
	}

	public String fileId() {
		return this.fileId;
	}

	public FileState state() {
		return this.state;
	}

	public String location() {
		return this.location;
	}

	public String fileName() {
		return this.fileName;
	}

	public String sourceSystem() {
		return this.sourceSystem;
	}

	public LocalDate businessDate() {
		return this.businessDate;
	}

	public String format() {
		return this.format;
	}

	public Long expectedRecordCount() {
		return this.expectedRecordCount;
	}

	public Instant receivedAt() {
		return this.receivedAt;
	}

	public Instant startedAt() {
		return this.startedAt;
	}

	public Instant finishedAt() {
		return this.finishedAt;
	}

	public long checkpointRecord() {
		return this.checkpointRecord;
	}

	public Instant checkpointedAt() {
		return this.checkpointedAt;
	}

	public long recordsCreated() {
		return this.recordsCreated;
	}

	public long recordsDuplicate() {
		return this.recordsDuplicate;
	}

	public Long recordsRead() {
		return this.recordsRead;
	}

	public List<String> columns() {
		return (this.columns != null) ? List.copyOf(this.columns) : List.of();
	}

	public Long badRecords() {
		return this.badRecords;
	}

	public String badFile() {
		return this.badFile;
	}

	public List<String> errors() {
		return (this.errors != null) ? List.copyOf(this.errors) : List.of();
	}

	public int attempts() {
		return this.attempts;
	}

	public Instant nextAttemptAt() {
		return this.nextAttemptAt;
	}

	public String lastError() {
		return this.lastError;
	}

	public boolean cancelRequested() {
		return this.cancelRequested;
	}

	public String submittedBy() {
		return this.submittedBy;
	}

	public Long sizeBytes() {
		return this.sizeBytes;
	}

}
