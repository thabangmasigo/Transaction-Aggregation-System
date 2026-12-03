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

	private final FileRepository files;

	private final Outbox outbox;

	private final FileMetrics metrics;

	FileLifecycle(final FileRepository files, final Outbox outbox, final FileMetrics metrics) {
		this.files = files;
		this.outbox = outbox;
		this.metrics = metrics;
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
		finish(file.fileId(), FileState.REJECTED, null, null, null);
	}

	@Transactional
	void complete(final String fileId, final long badRecords, final String badFile) {
		finish(fileId, FileState.COMPLETED, badRecords, badFile, null);
	}

	@Transactional
	void fail(final String fileId, final List<String> errors) {
		finish(fileId, FileState.FAILED, null, null, errors);
	}

	@Transactional
	void cancel(final String fileId) {
		finish(fileId, FileState.CANCELLED, null, null, null);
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
		return finish(fileId, FileState.CANCELLED, null, null, null);
	}

	private boolean finish(final String fileId, final FileState state, final Long badRecords, final String badFile,
			final List<String> errors) {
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
