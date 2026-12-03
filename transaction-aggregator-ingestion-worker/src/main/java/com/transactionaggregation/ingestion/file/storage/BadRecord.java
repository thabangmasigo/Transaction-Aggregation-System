package com.transactionaggregation.ingestion.file.storage;

import java.util.List;

/**
 * A record of an input file that couldn't be stored.
 *
 * @param recordNumber position in the file, from 1
 * @param reason {@code UNREADABLE}, {@code INVALID}, {@code CONFLICT} or {@code REJECTED}
 * @param payload the record as read: a JSON object of its fields, or for a row that
 * couldn't be split into fields, a JSON array of its values or the line itself
 */
public record BadRecord(long recordNumber, String reason, List<String> errors, String payload) {

	public BadRecord {
		errors = (errors != null) ? List.copyOf(errors) : List.of();
	}

}
