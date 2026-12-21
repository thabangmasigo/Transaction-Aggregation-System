package com.transactionaggregation.ingestion.file;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import org.springframework.data.domain.Page;

/** What the file API returns about files. */
final class FileViews {

	private FileViews() {
	}

	/**
	 * How far a file has got, in percent of its expected records: only when the sender
	 * said how many to expect, and 100 once it completed.
	 */
	static Integer progress(final TrackedFile file) {
		if (file.state() == FileState.COMPLETED) {
			return 100;
		}
		Long expected = file.expectedRecordCount();
		if (expected == null || expected <= 0) {
			return null;
		}
		return (int) Math.min(100, file.checkpointRecord() * 100 / expected);
	}

	/**
	 * A file in a list.
	 *
	 * @param recordsSent records sent to the API so far (the checkpoint)
	 * @param progress percent of the expected records sent, when the expected count is
	 * known
	 */
	record FileSummary(String fileId, String fileName, FileState state, Instant receivedAt, Instant finishedAt,
			long recordsSent, Long expectedRecordCount, Long badRecords, Integer progress, String submittedBy,
			Long sizeBytes) {

		static FileSummary of(final TrackedFile file) {
			return new FileSummary(file.fileId(), file.fileName(), file.state(), file.receivedAt(), file.finishedAt(),
					file.checkpointRecord(), file.expectedRecordCount(), file.badRecords(), FileViews.progress(file),
					file.submittedBy(), file.sizeBytes());
		}

	}

	/**
	 * A file in full.
	 *
	 * @param recordsSent records sent to the API so far (the checkpoint)
	 * @param recordsRead set once the whole file has been read
	 * @param badFileAvailable whether its bad-transactions file can be downloaded
	 * @param attempts attempts so far while retrying (S3 or the API unavailable)
	 * @param nextAttemptAt when it's retried next, while retrying
	 * @param lastError why the last attempt failed, while retrying
	 */
	record FileDetails(String fileId, String fileName, FileState state, String sourceSystem, LocalDate businessDate,
			String format, Long sizeBytes, String submittedBy, Instant receivedAt, Instant startedAt,
			Instant checkpointedAt, Instant finishedAt, long recordsSent, long recordsCreated, long recordsDuplicate,
			Long recordsRead, Long expectedRecordCount, Long badRecords, boolean badFileAvailable, Integer progress,
			List<String> errors, int attempts, Instant nextAttemptAt, String lastError, boolean cancelRequested) {

		static FileDetails of(final TrackedFile file) {
			return new FileDetails(file.fileId(), file.fileName(), file.state(), file.sourceSystem(),
					file.businessDate(), file.format(), file.sizeBytes(), file.submittedBy(), file.receivedAt(),
					file.startedAt(), file.checkpointedAt(), file.finishedAt(), file.checkpointRecord(),
					file.recordsCreated(), file.recordsDuplicate(), file.recordsRead(), file.expectedRecordCount(),
					file.badRecords(), file.badFile() != null, FileViews.progress(file), file.errors(), file.attempts(),
					file.nextAttemptAt(), file.lastError(), file.cancelRequested());
		}

	}

	/** A page of files, newest first. */
	record FilePage(List<FileSummary> files, int page, int size, long totalElements, int totalPages) {

		static FilePage of(final Page<TrackedFile> page) {
			return new FilePage(page.getContent().stream().map(FileSummary::of).toList(), page.getNumber(),
					page.getSize(), page.getTotalElements(), page.getTotalPages());
		}

	}

}
