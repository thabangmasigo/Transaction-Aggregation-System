package com.transactionaggregation.ingestion.api;

/**
 * The API rejected a whole batch with a 4xx, so nothing in it was stored. Sending the
 * same batch again would be rejected again, so unlike a 5xx or a connection failure this
 * is not retried.
 */
public class BatchRejectedException extends RuntimeException {

	public BatchRejectedException(final String message) {
		super(message);
	}

}
