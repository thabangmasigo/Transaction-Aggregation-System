package com.transactionaggregation.ingestion.file;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.TimeUnit;

import com.transactionaggregation.ingestion.WorkerProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.jdbc.core.simple.JdbcClient;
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

	private static final int BATCH = 100;

	private static final Duration SEND_TIMEOUT = Duration.ofSeconds(30);

	private final JdbcClient jdbc;

	private final JsonMapper jsonMapper;

	private final KafkaTemplate<String, String> kafkaTemplate;

	private final String topic;

	Outbox(final JdbcClient jdbc, final JsonMapper jsonMapper, final KafkaTemplate<String, String> kafkaTemplate,
			final WorkerProperties properties) {
		this.jdbc = jdbc;
		this.jsonMapper = jsonMapper;
		this.kafkaTemplate = kafkaTemplate;
		this.topic = properties.topics().fileOutcomes().name();
	}

	/** Must be called inside the transaction that makes the change. */
	void add(final FileOutcome outcome) {
		this.jdbc.sql("INSERT INTO outbox (message_key, payload) VALUES (:key, CAST(:payload AS jsonb))")
			.param("key", outcome.fileId())
			.param("payload", this.jsonMapper.writeValueAsString(outcome))
			.update();
	}

	@Scheduled(fixedDelayString = "${transaction-aggregator.files.outbox-relay-interval}")
	void relay() {
		List<Pending> pending = this.jdbc.sql(
				"SELECT id, message_key, payload::text AS payload FROM outbox WHERE published_at IS NULL ORDER BY id LIMIT :n")
			.param("n", BATCH)
			.query((rs, row) -> new Pending(rs.getLong("id"), rs.getString("message_key"), rs.getString("payload")))
			.list();
		for (Pending message : pending) {
			try {
				this.kafkaTemplate.send(this.topic, message.key(), message.payload())
					.get(SEND_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				return;
			}
			catch (Exception ex) {
				// Stop here so events stay in order; tried again on the next run.
				logger.warn("Couldn't send outcome event {} for file {}: {}", message.id(), message.key(),
						ex.getMessage());
				return;
			}
			this.jdbc.sql("UPDATE outbox SET published_at = :now WHERE id = :id")
				.param("id", message.id())
				.param("now", Instant.now().atOffset(ZoneOffset.UTC))
				.update();
		}
	}

	private record Pending(long id, String key, String payload) {

	}

}
