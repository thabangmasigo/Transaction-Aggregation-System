package com.transactionaggregation.ingestion.file;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Records file events in the database and acknowledges them straight away; files are
 * processed separately, one at a time (see {@link FileProcessing}). How a submitted file
 * is recorded is {@link FileIntake}'s; a {@code CANCEL} event cancels the file. If the
 * database is unavailable the event is retried until it's recorded.
 * <p>
 * Where an event sat on Kafka is logged, not stored: the database knows files, not Kafka.
 */
@Component
class FileEventListener {

	private static final Logger logger = LoggerFactory.getLogger(FileEventListener.class);

	private final FileIntake intake;

	private final FileLifecycle lifecycle;

	private final JsonMapper jsonMapper;

	FileEventListener(final FileIntake intake, final FileLifecycle lifecycle, final JsonMapper jsonMapper) {
		this.intake = intake;
		this.lifecycle = lifecycle;
		this.jsonMapper = jsonMapper;
	}

	@KafkaListener(topics = "${transaction-aggregator.topics.file-events.name}",
			groupId = "${transaction-aggregator.files.consumer-group}")
	void onFileEvent(final ConsumerRecord<String, String> record) {
		Instant receivedAt = Instant.now();
		FileEvent event = parse(record.value());
		List<String> errors = (event != null) ? this.intake.validate(event)
				: new ArrayList<>(List.of("file event is not valid JSON in the expected format"));
		String fileId = fileId(record, event);
		logger.info("File event for {} at {}-{}@{}", fileId, record.topic(), record.partition(), record.offset());

		if (event != null && event.actionOrDefault() == FileEvent.Action.CANCEL && errors.isEmpty()) {
			if (!this.lifecycle.requestCancel(fileId)) {
				logger.info("Nothing to cancel for file {}: unknown or already final", fileId);
			}
			return;
		}
		this.intake.record(this.intake.describe(fileId, event, asJson(record.value()), receivedAt, errors));
	}

	private FileEvent parse(final String value) {
		try {
			return (value != null) ? this.jsonMapper.readValue(value, FileEvent.class) : null;
		}
		catch (JacksonException ex) {
			return null;
		}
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
