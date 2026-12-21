package com.transactionaggregation.ingestion.file;

import java.time.LocalDate;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Announces an input file to process, published to the file events topic keyed by
 * {@link #fileId()}. <pre>
 * {
 *   "fileId": "8f0c3a8e-6c41-4c55-9d1b-2f4f5f7f1c10",
 *   "location": "s3://transaction-files/incoming/2026-10-01/transactions.csv",
 *   "fileName": "transactions.csv",
 *   "sourceSystem": "CORE_BANKING",
 *   "businessDate": "2026-10-01",
 *   "format": "CSV",
 *   "expectedRecordCount": 33119,
 *   "sizeBytes": 2684160
 * }
 * </pre>
 *
 * @param fileId identifies the file for its whole life: in its tracking, its outcome
 * event and its bad-transactions file's location. Sending the same id again is ignored,
 * so a redelivered event never processes a file twice, unless the file ended rejected,
 * failed or cancelled: then it's queued again.
 * @param location {@code s3://bucket/key}
 * @param fileName defaults to the last part of the key
 * @param format {@code CSV} or {@code JSONL}; defaults from the file name's extension
 * @param expectedRecordCount when the sender knows it, checked against the records read
 * @param action {@code SUBMIT} (the default) to process the file, or {@code CANCEL} to
 * stop processing the file with this id; a cancel event needs only the file id
 * @param submittedBy who submitted the file, when known (a user's id for files uploaded
 * through the file API, which shows each user their own files)
 * @param sizeBytes the file's size in bytes, when the sender knows it
 */
public record FileEvent(
		@NotBlank @Size(max = 100) @Pattern(regexp = "[A-Za-z0-9._:-]+",
				message = "may only contain letters, digits and . _ : -") String fileId,
		@Pattern(regexp = "s3://[^/]+/.+", message = "must be an s3://bucket/key location") String location,
		@Size(max = 255) String fileName, @Size(max = 50) String sourceSystem, LocalDate businessDate, String format,
		@Min(0) Long expectedRecordCount, Action action, @Size(max = 255) String submittedBy, @Min(0) Long sizeBytes) {

	public enum Action {

		SUBMIT, CANCEL

	}

	public Action actionOrDefault() {
		return (this.action != null) ? this.action : Action.SUBMIT;
	}

}
