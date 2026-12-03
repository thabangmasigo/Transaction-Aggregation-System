package com.transactionaggregationapi.ingestion.api;

import java.util.List;

import com.transactionaggregationapi.ingestion.IngestionResult;
import com.transactionaggregationapi.ingestion.TransactionReader;
import tools.jackson.databind.JsonNode;

/** Request and response bodies of the batch ingestion endpoint. */
public final class BatchIngestion {

	private BatchIngestion() {
	}

	/**
	 * Items are kept as raw JSON so that each is parsed and validated on its own, see
	 * {@link TransactionReader}.
	 */
	public record Request(List<JsonNode> transactions) {

	}

	public record Response(int total, int succeeded, int failed, List<IngestionResult> results) {

		public static Response of(final List<IngestionResult> results) {
			int succeeded = (int) results.stream()
				.filter((result) -> result.status() == IngestionResult.Status.SUCCESS)
				.count();
			return new Response(results.size(), succeeded, results.size() - succeeded, results);
		}

	}

}
