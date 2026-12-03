package com.transactionaggregation.ingestion.file;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeUnit;

import com.transactionaggregation.ingestion.WorkerProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * File outcome events waiting to go to Kafka. They're added in the same database
 * transaction as the state change they announce, then relayed in order; an event whose
 * send fails stays pending and is sent on a later run.
 */
@Component
class Outbox {

	private static final Logger logger = LoggerFactory.getLogger(Outbox.class);

	private static final Duration SEND_TIMEOUT = Duration.ofSeconds(30);

	private final OutboxMessageRepository messages;

	private final JsonMapper jsonMapper;

	private final KafkaTemplate<String, String> kafkaTemplate;

	private final String topic;

	Outbox(final OutboxMessageRepository messages, final JsonMapper jsonMapper,
			final KafkaTemplate<String, String> kafkaTemplate, final WorkerProperties properties) {
		this.messages = messages;
		this.jsonMapper = jsonMapper;
		this.kafkaTemplate = kafkaTemplate;
		this.topic = properties.topics().fileOutcomes().name();
	}

	/** Must be called inside the transaction that makes the change. */
	void add(final FileOutcome outcome) {
		this.messages
			.save(new OutboxMessage(outcome.fileId(), this.jsonMapper.writeValueAsString(outcome), Instant.now()));
	}

	@Scheduled(fixedDelayString = "${transaction-aggregator.files.outbox-relay-interval}")
	void relay() {
		for (OutboxMessage message : this.messages.findTop100ByPublishedAtIsNullOrderById()) {
			try {
				this.kafkaTemplate.send(this.topic, message.messageKey(), message.payload())
					.get(SEND_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				return;
			}
			catch (Exception ex) {
				// Stop here so events stay in order; tried again on the next run.
				logger.warn("Couldn't send outcome event {} for file {}: {}", message.id(), message.messageKey(),
						ex.getMessage());
				return;
			}
			message.published(Instant.now());
			this.messages.save(message);
		}
	}

}
