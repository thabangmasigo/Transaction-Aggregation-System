package com.transactionaggregation.ingestion.file;

import java.time.Instant;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * The file processing leader's lease: the single row of {@code file_processing_leader}.
 * It's written by {@link FileProcessingLeaderRepository}'s statements, which use the
 * database's clock.
 */
@Entity
@Table(name = "file_processing_leader")
class FileProcessingLeader {

	@Id
	private short id;

	private String holder;

	private Instant acquiredAt;

	private Instant renewedAt;

	private Instant expiresAt;

	protected FileProcessingLeader() {
	}

	String holder() {
		return this.holder;
	}

	Instant expiresAt() {
		return this.expiresAt;
	}

}
