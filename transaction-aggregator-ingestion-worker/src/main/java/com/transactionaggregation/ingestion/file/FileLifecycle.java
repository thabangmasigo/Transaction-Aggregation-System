package com.transactionaggregation.ingestion.file;

import java.time.Instant;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Receives files and moves them to their final states. Each final state and its outcome
 * event are written in one transaction (see {@link Outbox}), so an outcome event is sent
 * exactly for the files that reached a final state.
 */
@Service
class FileLifecycle {

	private static final Logger logger = LoggerFactory.getLogger(FileLifecycle.class);

	private final FileTracking files;

	private final Outbox outbox;

	private final FileMetrics metrics;

	private final FileLeadership leadership;

	FileLifecycle(final FileTracking files, final Outbox outbox, final FileMetrics metrics,
			final FileLeadership leadership) {
		this.files = files;
		this.outbox = outbox;
		this.metrics = metrics;
		this.leadership = leadership;
	}

	void queue(final ReceivedFile file) {
		this.files.insert(file);
		this.metrics.file(FileState.QUEUED);
		logger.info("Queued file {} ({})", file.fileId(), file.location());
	}

	/** Queues again a file that ended rejected, failed or cancelled. */
	boolean requeue(final ReceivedFile file) {
		boolean queued = this.files.requeue(file);
		if (queued) {
			this.metrics.file(FileState.QUEUED);
			logger.info("Queued file {} again ({})", file.fileId(), file.location());
		}
		return queued;
	}

	/** Records a file whose file event is invalid. */
	@Transactional
	void reject(final ReceivedFile file) {
		// Queued and finished in one transaction, so it's never seen queued.
		this.files.insert(file);
		finish(file.fileId(), FileState.REJECTED, null, null, null, false);
	}

	@Transactional
	void complete(final String fileId, final long badRecords, final String badFile) {
		finish(fileId, FileState.COMPLETED, badRecords, badFile, null, true);
	}

	@Transactional
	void fail(final String fileId, final List<String> errors) {
		finish(fileId, FileState.FAILED, null, null, errors, true);
	}

	@Transactional
	void cancel(final String fileId) {
		finish(fileId, FileState.CANCELLED, null, null, null, true);
	}

	/**
	 * A queued file is cancelled at once; one being processed stops at its next
	 * checkpoint. A file already final is left as it is.
	 * @return whether the file exists and wasn't final
	 */
	@Transactional
	boolean requestCancel(final String fileId) {
		TrackedFile file = this.files.find(fileId).orElse(null);
		if (file == null || file.state().isFinal()) {
			return false;
		}
		if (file.state() == FileState.PROCESSING && this.files.requestCancel(fileId, Instant.now())) {
			logger.info("Cancelling file {} at its next checkpoint", fileId);
			return true;
		}
		// Intake, on any instance: a queued file isn't being processed, so leadership
		// isn't needed.
		return finish(fileId, FileState.CANCELLED, null, null, null, false);
	}

	/**
	 * Moves a file to a final state, with its outcome event.
	 * @param byProcessing whether processing decided it (complete, fail, cancel at a
	 * checkpoint), which only the leader may do; intake (reject, cancel a queued file)
	 * may run on any instance
	 */
	private boolean finish(final String fileId, final FileState state, final Long badRecords, final String badFile,
			final List<String> errors, final boolean byProcessing) {
		if (byProcessing && !this.leadership.holdsLeadership()) {
			logger.info("Not finishing file {} as {}: this instance isn't the file processing leader", fileId, state);
			return false;
		}
		if (!this.files.finish(fileId, state, badRecords, badFile, errors, Instant.now())) {
			return false;
		}
		TrackedFile file = this.files.find(fileId).orElseThrow();
		this.outbox.add(FileOutcome.of(file));
		this.metrics.file(state);
		logger.info("File {} is {}{}", fileId, state, file.errors().isEmpty() ? "" : ": " + file.errors());
		return true;
	}

}
