package com.transactionaggregation.ingestion.file;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Sent to the file outcomes topic, keyed by file id, when a file reaches a final state
 * ({@code COMPLETED}, {@code REJECTED}, {@code FAILED} or {@code CANCELLED}). Delivery is
 * at least once. <pre>
 * {"fileId": "...", "state": "COMPLETED", "location": "s3://...", "recordsRead": 33119, "recordsCreated": 32606,
 *  "recordsDuplicate": 342, "badRecords": 171, "badFile": "s3://.../x.bad.csv", "errors": [], ...}
 * </pre>
 *
 * @param recordsCreated stored for the first time
 * @param recordsDuplicate already stored with the same content
 * @param badRecords couldn't be stored; listed with the reason in {@link #badFile()}
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record FileOutcome(String fileId, FileState state, String location, String fileName, String sourceSystem,
		LocalDate businessDate, String format, Long recordsRead, Long recordsCreated, Long recordsDuplicate,
		Long badRecords, String badFile, List<String> errors, Instant receivedAt, Instant finishedAt) {

	static FileOutcome of(final TrackedFile file) {
		boolean started = file.startedAt() != null;
		return new FileOutcome(file.fileId(), file.state(), file.location(), file.fileName(), file.sourceSystem(),
				file.businessDate(), file.format(), file.recordsRead(), started ? file.recordsCreated() : null,
				started ? file.recordsDuplicate() : null, file.badRecords(), file.badFile(), file.errors(),
				file.receivedAt(), file.finishedAt());
	}

}
