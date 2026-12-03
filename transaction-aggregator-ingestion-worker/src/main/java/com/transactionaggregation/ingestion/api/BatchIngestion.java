package com.transactionaggregation.ingestion.api;

import java.util.List;

/** Request and response bodies of the API's {@code POST /api/v1/transactions/batch}. */
public final class BatchIngestion {

	private BatchIngestion() {
	}

	public record Request(List<CanonicalTransaction> transactions) {

	}

	public record Response(int total, int succeeded, int failed, List<Result> results) {

	}

	/**
	 * The outcome for one transaction of a batch.
	 *
	 * @param index position of the transaction in the request
	 * @param outcome {@code CREATED}, {@code DUPLICATE}, {@code INVALID} or
	 * {@code CONFLICT}
	 */
	public record Result(int index, String transactionId, Status status, String outcome, List<String> errors) {

		public Result {
			errors = (errors != null) ? List.copyOf(errors) : List.of();
		}

	}

	public enum Status {

		SUCCESS, FAILURE

	}

}
