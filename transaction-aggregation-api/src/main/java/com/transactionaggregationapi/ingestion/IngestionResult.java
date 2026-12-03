package com.transactionaggregationapi.ingestion;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * The outcome for one transaction in a batch.
 *
 * @param index position of the transaction in the request, so results can be matched even
 * without a valid id
 * @param transactionId the id as sent, or {@code null} if it was missing or not a string
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public record IngestionResult(int index, String transactionId, Status status, Outcome outcome, List<String> errors) {

	public enum Status {

		SUCCESS, FAILURE

	}

	public enum Outcome {

		/** Stored for the first time. */
		CREATED(Status.SUCCESS),
		/** Already stored with identical content; resending is safe. */
		DUPLICATE(Status.SUCCESS),
		/** Failed validation; see errors. Resending it unchanged will fail again. */
		INVALID(Status.FAILURE),
		/** Its id or source reference is already stored with different content. */
		CONFLICT(Status.FAILURE);

		private final Status status;

		Outcome(final Status status) {
			this.status = status;
		}

	}

	static IngestionResult of(final int index, final String transactionId, final Outcome outcome,
			final List<String> errors) {
		return new IngestionResult(index, transactionId, outcome.status, outcome, errors);
	}

}
