package com.transactionaggregation.ingestion.file;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * A file as announced by its file event, about to be recorded.
 *
 * @param event the file event as received, as JSON
 * @param errors why it's rejected, if it is
 * @param submittedBy who submitted it, when known
 * @param sizeBytes its size in bytes, when known
 */
record ReceivedFile(String fileId, String location, String fileName, String sourceSystem, LocalDate businessDate,
		String format, Long expectedRecordCount, String event, Instant receivedAt, List<String> errors,
		String submittedBy, Long sizeBytes) {

	ReceivedFile {
		errors = (errors != null) ? List.copyOf(errors) : List.of();
	}

}
