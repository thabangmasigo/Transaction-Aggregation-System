package com.transactionaggregation.ingestion.events;

import java.util.List;

/**
 * A transaction event that could not be stored, published to the bad-transactions topic.
 * It carries the original event unchanged so it can be fixed and replayed, and where it
 * came from so repeats can be recognised: delivery is at least once, so the same source
 * offset can appear more than once after a retry.
 *
 * @param payload the original event value, exactly as received
 */
public record BadTransaction(Reason reason, List<String> errors, String transactionId, String sourceTopic,
		int sourcePartition, long sourceOffset, String payload) {

	public enum Reason {

		/** Not a JSON object, so never sent to the API. */
		UNREADABLE,
		/** The API found it invalid. Resending it unchanged fails again. */
		INVALID,
		/**
		 * Its id or source reference is already stored with different content. Needs
		 * reconciliation.
		 */
		CONFLICT,
		/** The API rejected the whole batch it was in. */
		REJECTED

	}

}
