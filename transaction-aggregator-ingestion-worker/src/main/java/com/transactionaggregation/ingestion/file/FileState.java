package com.transactionaggregation.ingestion.file;

import java.util.Set;

/**
 * Where a file is in its processing. Files are processed one at a time in the order they
 * were received. <pre>
 * QUEUED ──▶ PROCESSING ──▶ COMPLETED
 *   │            │
 *   └────────────┴──▶ CANCELLED / FAILED        (REJECTED: invalid file event, never queued)
 * </pre>
 */
public enum FileState {

	/** Waiting for the file before it to finish. */
	QUEUED,
	/** Being read and sent to the API; resumed after its checkpoint after a restart. */
	PROCESSING,
	/**
	 * Every record sent to the API; any that couldn't be stored are in the
	 * bad-transactions file.
	 */
	COMPLETED,
	/** The file event was invalid, so the file was never read. */
	REJECTED,
	/** The file is missing, forbidden or unreadable, or processing it kept failing. */
	FAILED,
	/**
	 * Cancelled on request. Records already sent to the API stay stored; no
	 * bad-transactions file is written.
	 */
	CANCELLED;

	/**
	 * States in which the file is done with; a file outcome event is sent on reaching
	 * one.
	 */
	public static final Set<FileState> FINAL = Set.of(COMPLETED, REJECTED, FAILED, CANCELLED);

	public boolean isFinal() {
		return FINAL.contains(this);
	}

}
