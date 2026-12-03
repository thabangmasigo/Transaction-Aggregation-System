package com.transactionaggregation.ingestion.file;

import java.time.Instant;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * A file outcome event waiting to be sent to Kafka (the {@code outbox} table), added in
 * the same transaction as the final state it announces.
 */
@Entity
@Table(name = "outbox")
class OutboxMessage {

	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	private Long id;

	private String messageKey;

	@JdbcTypeCode(SqlTypes.JSON)
	private String payload;

	private Instant createdAt;

	private Instant publishedAt;

	protected OutboxMessage() {
	}

	OutboxMessage(final String messageKey, final String payload, final Instant createdAt) {
		this.messageKey = messageKey;
		this.payload = payload;
		this.createdAt = createdAt;
	}

	Long id() {
		return this.id;
	}

	String messageKey() {
		return this.messageKey;
	}

	String payload() {
		return this.payload;
	}

	void published(final Instant at) {
		this.publishedAt = at;
	}

}
