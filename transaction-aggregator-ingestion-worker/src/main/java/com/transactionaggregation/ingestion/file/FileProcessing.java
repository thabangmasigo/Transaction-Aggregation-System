package com.transactionaggregation.ingestion.file;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.transactionaggregation.ingestion.file.storage.BadFileWriter;
import com.transactionaggregation.ingestion.file.storage.BadRecord;
import com.transactionaggregation.ingestion.file.storage.FileFormat;
import com.transactionaggregation.ingestion.file.storage.FileStore;
import com.transactionaggregation.ingestion.file.storage.FileUnavailableException;
import com.transactionaggregation.ingestion.file.storage.S3Location;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.context.ApplicationListener;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Processes queued files one at a time, oldest first (the database allows only one file
 * in {@code PROCESSING}). The file being processed is picked up again after a restart and
 * resumed after its checkpoint. Once a file has been read completely, its
 * bad-transactions file is written and it's {@code COMPLETED}.
 * <p>
 * A file that fails for a passing reason (S3 or the API unavailable) is tried again from
 * its checkpoint with backoff, and {@code FAILED} after {@code max-attempts} attempts
 * without progress. A file that can't be read at all (missing, forbidden, not in its
 * format) fails at once. On shutdown, processing stops before the next record.
 * <p>
 * Only the file processing leader processes files (see {@link FileLeadership}). An
 * instance that loses leadership stops before its next record, or at its next checkpoint,
 * which the database refuses; the new leader resumes the file from its last checkpoint.
 */
@Component
class FileProcessing implements ApplicationListener<ContextClosedEvent> {

	private static final Logger logger = LoggerFactory.getLogger(FileProcessing.class);

	private final FileTracking files;

	private final FileIngestion ingestion;

	private final FileLifecycle lifecycle;

	private final FileStore fileStore;

	private final FileProperties properties;

	private final FileLeadership leadership;

	private volatile boolean stopping;

	FileProcessing(final FileTracking files, final FileIngestion ingestion, final FileLifecycle lifecycle,
			final FileStore fileStore, final FileProperties properties, final FileLeadership leadership) {
		this.files = files;
		this.ingestion = ingestion;
		this.lifecycle = lifecycle;
		this.fileStore = fileStore;
		this.properties = properties;
		this.leadership = leadership;
	}

	@Scheduled(fixedDelayString = "${transaction-aggregator.files.poll-interval}")
	void processNext() {
		// Only the file processing leader processes files.
		if (this.stopping || !this.leadership.isLeader()) {
			return;
		}
		Instant now = Instant.now();
		Optional<TrackedFile> current = this.files.processing();
		TrackedFile file;
		if (current.isPresent()) {
			file = current.get();
			if (file.nextAttemptAt() != null && now.isBefore(file.nextAttemptAt())) {
				return;
			}
			logger.info("Resuming file {} after record {}", file.fileId(), file.checkpointRecord());
		}
		else {
			Optional<String> started = this.files.startNext(now);
			if (started.isEmpty()) {
				return;
			}
			file = this.files.find(started.get()).orElseThrow();
			logger.info("Started file {} ({})", file.fileId(), file.location());
		}
		if (file.cancelRequested()) {
			this.lifecycle.cancel(file.fileId());
			return;
		}
		process(file);
	}

	private void process(final TrackedFile file) {
		try {
			// Stops before the next record on shutdown, or once this instance learns it
			// isn't the leader.
			switch (this.ingestion.ingest(file, () -> this.stopping || !this.leadership.isLeader())) {
				case READ -> complete(this.files.find(file.fileId()).orElseThrow());
				case CANCELLED -> this.lifecycle.cancel(file.fileId());
				case STOPPED -> logger.info("Stopped file {}: {}; it resumes from its last checkpoint", file.fileId(),
						this.stopping ? "shutting down" : "this instance isn't the file processing leader");
			}
		}
		catch (FileUnavailableException ex) {
			this.lifecycle.fail(file.fileId(), List.of(ex.getMessage()));
		}
		catch (RuntimeException ex) {
			// Attempts since the last checkpoint: a checkpoint resets them, so a file
			// that keeps progressing never fails.
			int attempts = this.files.find(file.fileId()).map(TrackedFile::attempts).orElse(0) + 1;
			String error = rootMessage(ex);
			if (attempts >= this.properties.maxAttempts()) {
				this.lifecycle.fail(file.fileId(), List.of("processing failed " + attempts + " times: " + error));
				return;
			}
			Duration delay = backoff(attempts);
			this.files.retryLater(file.fileId(), attempts, Instant.now().plus(delay), error, Instant.now());
			logger.warn("Processing file {} failed (attempt {}), retrying in {}: {}", file.fileId(), attempts, delay,
					error, ex);
		}
	}

	/**
	 * Writes the bad-transactions file, if any record couldn't be stored, and completes
	 * the file.
	 */
	private void complete(final TrackedFile file) {
		List<BadRecord> bad = this.files.badRecords(file.fileId());
		String badFile = null;
		if (!bad.isEmpty()) {
			FileFormat format = FileFormat.valueOf(file.format());
			S3Location location = badFileLocation(file, format);
			this.fileStore.write(location, BadFileWriter.write(format, file.columns(), bad), format.contentType(),
					Map.of("source-file-id", file.fileId(), "source-location", file.location(), "bad-records",
							Integer.toString(bad.size())));
			badFile = location.toString();
		}
		this.lifecycle.complete(file.fileId(), bad.size(), badFile);
	}

	/**
	 * {@code s3://<bucket>/<prefix><file id>/<input name without extension>.bad.<extension>}
	 */
	private S3Location badFileLocation(final TrackedFile file, final FileFormat format) {
		S3Location input = S3Location.parse(file.location());
		String configured = this.properties.badFiles().bucket();
		String bucket = (configured != null && !configured.isBlank()) ? configured : input.bucket();
		String name = (file.fileName() != null) ? file.fileName() : input.name();
		int dot = name.lastIndexOf('.');
		String base = (dot > 0) ? name.substring(0, dot) : name;
		return new S3Location(bucket,
				this.properties.badFiles().prefix() + file.fileId() + "/" + base + ".bad." + format.extension());
	}

	private Duration backoff(final int attempts) {
		Duration delay = this.properties.retryInitialDelay().multipliedBy(1L << Math.min(attempts - 1, 20));
		return (delay.compareTo(this.properties.retryMaxDelay()) > 0) ? this.properties.retryMaxDelay() : delay;
	}

	/** Shutdown begins: stop before the next record. */
	@Override
	public void onApplicationEvent(final ContextClosedEvent event) {
		this.stopping = true;
	}

	private static String rootMessage(final Throwable ex) {
		Throwable root = ex;
		while (root.getCause() != null && root.getCause() != root) {
			root = root.getCause();
		}
		return root.getClass().getSimpleName() + ": " + root.getMessage();
	}

}
