package com.transactionaggregation.ingestion.file.storage;

/**
 * A file can't be processed in a way that retrying won't fix: missing, forbidden, or not
 * in a readable format.
 */
public class FileUnavailableException extends RuntimeException {

	public FileUnavailableException(final String message, final Throwable cause) {
		super(message, cause);
	}

}
