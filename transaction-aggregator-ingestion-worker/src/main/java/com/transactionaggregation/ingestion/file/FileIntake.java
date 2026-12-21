package com.transactionaggregation.ingestion.file;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

import com.transactionaggregation.ingestion.file.storage.FileFormat;
import com.transactionaggregation.ingestion.file.storage.S3Location;
import jakarta.validation.Validator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.stereotype.Component;

/**
 * Records submitted files, the same way whichever way they arrive: a file event on Kafka
 * ({@link FileEventListener}) or an upload through the file API. A valid file is
 * {@code QUEUED} and an invalid one {@code REJECTED}. A file id that's already known is
 * ignored, unless its file ended rejected, failed or cancelled: then it's queued again.
 */
@Component
class FileIntake {

	private static final Logger logger = LoggerFactory.getLogger(FileIntake.class);

	private final FileTracking files;

	private final FileLifecycle lifecycle;

	private final FileMetrics metrics;

	private final Validator validator;

	FileIntake(final FileTracking files, final FileLifecycle lifecycle, final FileMetrics metrics,
			final Validator validator) {
		this.files = files;
		this.lifecycle = lifecycle;
		this.metrics = metrics;
		this.validator = validator;
	}

	/**
	 * What's wrong with a file event: its constraints, and that submitting a file needs
	 * its location.
	 * @param event the file event
	 * @return the problems, empty if none
	 */
	List<String> validate(final FileEvent event) {
		List<String> errors = new ArrayList<>(this.validator.validate(event)
			.stream()
			.map((v) -> v.getPropertyPath() + ": " + v.getMessage())
			.sorted(Comparator.naturalOrder())
			.toList());
		if (event.actionOrDefault() == FileEvent.Action.SUBMIT
				&& (event.location() == null || event.location().isBlank())) {
			errors.add("location: must not be blank");
		}
		return errors;
	}

	/**
	 * The file a submit event describes, ready to record: its name and format worked out
	 * from the event, and every reason it's rejected.
	 * @param fileId the file's id
	 * @param event the file event, or {@code null} if it couldn't be read
	 * @param eventJson the event as received, as JSON
	 * @param receivedAt when it arrived
	 * @param errors problems found so far (see {@link #validate(FileEvent)})
	 * @return the file
	 */
	ReceivedFile describe(final String fileId, final FileEvent event, final String eventJson, final Instant receivedAt,
			final List<String> errors) {
		List<String> problems = new ArrayList<>(errors);
		String fileName = null;
		String format = null;
		if (problems.isEmpty()) {
			try {
				S3Location location = S3Location.parse(event.location());
				fileName = (event.fileName() != null) ? event.fileName() : location.name();
				format = FileFormat.of(event.format(), fileName).name();
			}
			catch (IllegalArgumentException ex) {
				problems.add(ex.getMessage());
			}
		}
		return new ReceivedFile(fileId, (event != null) ? event.location() : null, fileName,
				(event != null) ? event.sourceSystem() : null, (event != null) ? event.businessDate() : null, format,
				(event != null) ? event.expectedRecordCount() : null, eventJson, receivedAt, problems,
				(event != null) ? event.submittedBy() : null, (event != null) ? event.sizeBytes() : null);
	}

	/**
	 * Records a file: queued, or rejected if it has errors; a known file is queued again
	 * only if it ended rejected, failed or cancelled.
	 * @param file the file
	 * @return what happened
	 */
	Outcome record(final ReceivedFile file) {
		Optional<TrackedFile> existing = this.files.find(file.fileId());
		if (existing.isPresent()) {
			FileState state = existing.get().state();
			boolean again = file.errors().isEmpty()
					&& (state == FileState.REJECTED || state == FileState.FAILED || state == FileState.CANCELLED);
			if (again && this.lifecycle.requeue(file)) {
				return Outcome.QUEUED_AGAIN;
			}
			logger.info("File {} is already known ({}); ignoring it", file.fileId(), state);
			this.metrics.skipped();
			return Outcome.ALREADY_KNOWN;
		}
		if (file.errors().isEmpty()) {
			this.lifecycle.queue(file);
			return Outcome.QUEUED;
		}
		this.lifecycle.reject(file);
		return Outcome.REJECTED;
	}

	/** What recording a file did. */
	enum Outcome {

		/** A new file, queued. */
		QUEUED,
		/** A new file, rejected for its errors. */
		REJECTED,
		/** A known file that had ended rejected, failed or cancelled, queued again. */
		QUEUED_AGAIN,
		/** A known file, left as it was. */
		ALREADY_KNOWN

	}

}
