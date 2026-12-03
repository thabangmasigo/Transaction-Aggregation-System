package com.transactionaggregation.ingestion.file;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * A row of the {@code files} table: a file, its metadata and how far it has got. See the
 * migration for what each column means.
 *
 * @param checkpointRecord records up to and including this number have been sent to the
 * API and their failures saved; processing resumes after it
 * @param recordsRead set once the whole file has been read
 */
public record TrackedFile(String fileId, FileState state, String location, String fileName, String sourceSystem,
		LocalDate businessDate, String format, Long expectedRecordCount, Instant receivedAt, Instant startedAt,
		Instant finishedAt, long checkpointRecord, Instant checkpointedAt, long recordsCreated, long recordsDuplicate,
		Long recordsRead, List<String> columns, Long badRecords, String badFile, List<String> errors, int attempts,
		Instant nextAttemptAt, String lastError, boolean cancelRequested) {

	public TrackedFile {
		columns = (columns != null) ? List.copyOf(columns) : List.of();
		errors = (errors != null) ? List.copyOf(errors) : List.of();
	}

}
