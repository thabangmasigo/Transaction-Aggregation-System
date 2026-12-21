package com.transactionaggregation.ingestion.file;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import com.transactionaggregation.ingestion.file.storage.BadRecord;
import jakarta.persistence.EntityManager;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Tracking of files and their failed records in the database (schema
 * {@code file_ingestion}), through JPA. Each operation is one transaction; the state
 * rules are on {@link TrackedFile}. Concurrent changes to a file (e.g. a cancel request
 * while a checkpoint is saved) are caught by optimistic locking: the later one fails and
 * is retried by its caller (processing resumes from the checkpoint, a file event is
 * redelivered), so neither is lost.
 */
@Service
public class FileTracking {

	private final TrackedFileRepository files;

	private final FailedRecordRepository failedRecords;

	private final EntityManager entityManager;

	private final FileLeadership leadership;

	FileTracking(final TrackedFileRepository files, final FailedRecordRepository failedRecords,
			final EntityManager entityManager, final FileLeadership leadership) {
		this.files = files;
		this.failedRecords = failedRecords;
		this.entityManager = entityManager;
		this.leadership = leadership;
	}

	@Transactional(readOnly = true)
	public Optional<TrackedFile> find(final String fileId) {
		return this.files.findById(fileId);
	}

	/**
	 * A page of files, newest first.
	 * @param submittedBy only the files this user submitted; {@code null} for all files
	 * @param page the page number, from 0
	 * @param size files per page
	 * @return the page
	 */
	@Transactional(readOnly = true)
	public Page<TrackedFile> list(final String submittedBy, final int page, final int size) {
		PageRequest request = PageRequest.of(page, size,
				Sort.by(Sort.Order.desc("receivedAt"), Sort.Order.desc("fileId")));
		return (submittedBy != null) ? this.files.findBySubmittedBy(submittedBy, request) : this.files.findAll(request);
	}

	/** Records a newly received file as queued; fails if the file id is known. */
	@Transactional
	void insert(final ReceivedFile file) {
		this.entityManager.persist(TrackedFile.queued(file));
	}

	/**
	 * Queues again a file that ended rejected, failed or cancelled, forgetting its
	 * progress and failed records.
	 * @param file the new file event's details
	 * @return whether it was queued
	 */
	@Transactional
	boolean requeue(final ReceivedFile file) {
		TrackedFile tracked = this.files.findById(file.fileId()).orElse(null);
		if (tracked == null || !tracked.requeue(file)) {
			return false;
		}
		this.failedRecords.deleteByFileId(file.fileId());
		return true;
	}

	/** The file being processed, if any. */
	@Transactional(readOnly = true)
	Optional<TrackedFile> processing() {
		return this.files.findByState(FileState.PROCESSING);
	}

	/**
	 * Starts the oldest queued file, if no file is being processed (a unique index allows
	 * only one).
	 * @param now the current time
	 * @return the started file's id
	 */
	@Transactional
	Optional<String> startNext(final Instant now) {
		if (!this.leadership.holdsLeadership() || this.files.existsByState(FileState.PROCESSING)) {
			return Optional.empty();
		}
		return this.files.findFirstByStateOrderByReceivedAtAscFileIdAsc(FileState.QUEUED).map((file) -> {
			file.start(now);
			return file.fileId();
		});
	}

	/**
	 * Saves the outcome of a batch: its records that couldn't be stored, and the
	 * checkpoint after it. One transaction, so a restart never loses failures or counts
	 * records twice. A record already saved (seen again after a restart) keeps its first
	 * outcome.
	 * @param fileId the file
	 * @param checkpoint the last record sent and the file's totals so far
	 * @param bad the batch's records that couldn't be stored
	 * @param now the current time
	 * @return whether to go on, or stop because the file was cancelled or this instance
	 * isn't the leader any more (then nothing is saved)
	 */
	@Transactional
	CheckpointResult checkpoint(final String fileId, final Checkpoint checkpoint, final List<BadRecord> bad,
			final Instant now) {
		if (!this.leadership.holdsLeadership()) {
			// Another instance leads now: nothing from this one is saved.
			return CheckpointResult.NOT_LEADER;
		}
		TrackedFile file = this.files.findById(fileId).orElse(null);
		if (file == null || file.state() != FileState.PROCESSING) {
			return CheckpointResult.CANCEL_REQUESTED;
		}
		if (!bad.isEmpty()) {
			Set<Long> saved = new HashSet<>(
					this.failedRecords.findRecordNumbers(fileId, bad.stream().map(BadRecord::recordNumber).toList()));
			for (BadRecord record : bad) {
				if (saved.add(record.recordNumber())) {
					this.entityManager.persist(new FailedRecord(fileId, record));
				}
			}
		}
		return file.checkpoint(checkpoint, now) ? CheckpointResult.CANCEL_REQUESTED : CheckpointResult.CONTINUE;
	}

	/** The whole file has been read and sent; its bad-transactions file is left. */
	@Transactional
	void read(final String fileId, final long recordsRead, final List<String> columns, final List<String> warnings,
			final Instant now) {
		if (this.leadership.holdsLeadership()) {
			this.files.findById(fileId).ifPresent((file) -> file.read(recordsRead, columns, warnings, now));
		}
	}

	/** The file's records that couldn't be stored, in record number order. */
	@Transactional(readOnly = true)
	List<BadRecord> badRecords(final String fileId) {
		return this.failedRecords.findByFileIdOrderByRecordNumber(fileId)
			.stream()
			.map(FailedRecord::toBadRecord)
			.toList();
	}

	/** Finished files whose failed records are older than the cutoff. */
	@Transactional(readOnly = true)
	List<String> filesWithBadRecordsFinishedBefore(final Instant cutoff) {
		return this.failedRecords.findFilesFinishedBefore(cutoff);
	}

	/**
	 * Deletes a finished file's failed records (its bad-transactions file keeps them).
	 * @param fileId the file
	 * @return the records deleted
	 */
	@Transactional
	int purgeBadRecords(final String fileId) {
		return this.files.findById(fileId)
			.filter((file) -> file.state().isFinal())
			.map((file) -> this.failedRecords.deleteByFileId(fileId))
			.orElse(0);
	}

	/** Processing failed for a passing reason; try again from the checkpoint later. */
	@Transactional
	void retryLater(final String fileId, final int attempts, final Instant nextAttemptAt, final String error,
			final Instant now) {
		if (this.leadership.holdsLeadership()) {
			this.files.findById(fileId).ifPresent((file) -> file.retryLater(attempts, nextAttemptAt, error, now));
		}
	}

	/** Asks processing of a file to stop at its next checkpoint. */
	@Transactional
	boolean requestCancel(final String fileId, final Instant now) {
		return this.files.findById(fileId).map((file) -> file.requestCancel(now)).orElse(false);
	}

	/**
	 * Moves a file that isn't final yet to a final state.
	 * @param fileId the file
	 * @param state the final state
	 * @param badRecords records that couldn't be stored, for a completed file
	 * @param badFile where they were written
	 * @param errors replaces the file's errors; {@code null} keeps them
	 * @param now the current time
	 * @return whether it moved (not if it was already final)
	 */
	@Transactional
	boolean finish(final String fileId, final FileState state, final Long badRecords, final String badFile,
			final List<String> errors, final Instant now) {
		return this.files.findById(fileId)
			.map((file) -> file.finish(state, badRecords, badFile, errors, now))
			.orElse(false);
	}

	/** Counts and ages of files not yet final, for metrics. */
	@Transactional(readOnly = true)
	Backlog backlog() {
		Optional<TrackedFile> processing = this.files.findByState(FileState.PROCESSING);
		Instant lastProgress = processing
			.map((file) -> (file.checkpointedAt() != null) ? file.checkpointedAt() : file.startedAt())
			.orElse(null);
		return new Backlog(this.files.countByState(FileState.QUEUED), processing.isPresent() ? 1 : 0,
				this.files.oldestReceivedAt(FileState.QUEUED).orElse(null), lastProgress);
	}

	/**
	 * Counts and ages of files not yet final.
	 *
	 * @param queued files waiting to start
	 * @param processing files being processed (0 or 1)
	 * @param oldestQueued when the oldest queued file was received
	 * @param lastProgress when the file being processed last made progress
	 */
	record Backlog(long queued, long processing, Instant oldestQueued, Instant lastProgress) {

	}

	/**
	 * Progress after a batch.
	 *
	 * @param record the last record sent
	 * @param created the file's records stored for the first time so far
	 * @param duplicate the file's records already stored so far
	 */
	record Checkpoint(long record, long created, long duplicate) {

	}

	/** What a checkpoint means for processing. */
	enum CheckpointResult {

		/** Saved; go on. */
		CONTINUE,
		/** Saved, but the file was cancelled (or finished) meanwhile: stop. */
		CANCEL_REQUESTED,
		/**
		 * Not saved: this instance isn't the leader any more. Stop; the leader resumes
		 * the file.
		 */
		NOT_LEADER

	}

}
