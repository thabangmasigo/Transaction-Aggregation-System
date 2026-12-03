package com.transactionaggregation.ingestion.file;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

import com.transactionaggregation.ingestion.file.storage.FileFormat;
import com.transactionaggregation.ingestion.file.storage.S3Location;
import jakarta.validation.Validator;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Records file events in the database and acknowledges them straight away; files are
 * processed separately, one at a time (see {@link FileProcessing}). A valid file is
 * {@code QUEUED} and an invalid one {@code REJECTED}. A file id that's already known is
 * ignored, unless its file ended rejected, failed or cancelled: then it's queued again. A
 * {@code CANCEL} event cancels the file. If the database is unavailable the event is
 * retried until it's recorded.
 * <p>
 * Where an event sat on Kafka is logged, not stored: the database knows files, not Kafka.
 */
@Component
class FileEventListener {

	private static final Logger logger = LoggerFactory.getLogger(FileEventListener.class);

	private final FileRepository files;

	private final FileLifecycle lifecycle;

	private final FileMetrics metrics;

	private final JsonMapper jsonMapper;

	private final Validator validator;

	FileEventListener(final FileRepository files, final FileLifecycle lifecycle, final FileMetrics metrics,
			final JsonMapper jsonMapper, final Validator validator) {
		this.files = files;
		this.lifecycle = lifecycle;
		this.metrics = metrics;
		this.jsonMapper = jsonMapper;
		this.validator = validator;
	}

	@KafkaListener(topics = "${transaction-aggregator.topics.file-events.name}",
			groupId = "${transaction-aggregator.files.consumer-group}")
	void onFileEvent(final ConsumerRecord<String, String> record) {
		Instant receivedAt = Instant.now();
		FileEvent event = parse(record.value());
		List<String> errors = (event != null) ? validate(event)
				: new ArrayList<>(List.of("file event is not valid JSON in the expected format"));
		String fileId = fileId(record, event);
		logger.info("File event for {} at {}-{}@{}", fileId, record.topic(), record.partition(), record.offset());

		if (event != null && event.actionOrDefault() == FileEvent.Action.CANCEL && errors.isEmpty()) {
			if (!this.lifecycle.requestCancel(fileId)) {
				logger.info("Nothing to cancel for file {}: unknown or already final", fileId);
			}
			return;
		}

		String fileName = null;
		String format = null;
		if (errors.isEmpty()) {
			try {
				S3Location location = S3Location.parse(event.location());
				fileName = (event.fileName() != null) ? event.fileName() : location.name();
				format = FileFormat.of(event.format(), fileName).name();
			}
			catch (IllegalArgumentException ex) {
				errors.add(ex.getMessage());
			}
		}
		ReceivedFile file = new ReceivedFile(fileId, (event != null) ? event.location() : null, fileName,
				(event != null) ? event.sourceSystem() : null, (event != null) ? event.businessDate() : null, format,
				(event != null) ? event.expectedRecordCount() : null, asJson(record.value()), receivedAt, errors);

		Optional<TrackedFile> existing = this.files.find(fileId);
		if (existing.isPresent()) {
			FileState state = existing.get().state();
			boolean again = errors.isEmpty()
					&& (state == FileState.REJECTED || state == FileState.FAILED || state == FileState.CANCELLED);
			if (!(again && this.lifecycle.requeue(file))) {
				logger.info("File {} is already known ({}); ignoring its file event", fileId, state);
				this.metrics.skipped();
			}
			return;
		}
		if (errors.isEmpty()) {
			this.lifecycle.queue(file);
		}
		else {
			this.lifecycle.reject(file);
		}
	}

	private FileEvent parse(final String value) {
		try {
			return (value != null) ? this.jsonMapper.readValue(value, FileEvent.class) : null;
		}
		catch (JacksonException ex) {
			return null;
		}
	}

	private List<String> validate(final FileEvent event) {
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
	 * The event as JSON for the record: unchanged when it's JSON, as a JSON string
	 * otherwise.
	 */
	private String asJson(final String value) {
		if (value == null) {
			return "null";
		}
		try {
			this.jsonMapper.readTree(value);
			return value;
		}
		catch (JacksonException ex) {
			return this.jsonMapper.writeValueAsString(value);
		}
	}

	/**
	 * The event's file id, or else its key, or failing both a generated one (logged with
	 * the event's position).
	 */
	private static String fileId(final ConsumerRecord<?, ?> record, final FileEvent event) {
		if (event != null && event.fileId() != null && !event.fileId().isBlank() && event.fileId().length() <= 100) {
			return event.fileId();
		}
		if (record.key() instanceof String key && !key.isBlank() && key.length() <= 100) {
			return key;
		}
		return "unidentified-" + java.util.UUID.randomUUID();
	}

}
