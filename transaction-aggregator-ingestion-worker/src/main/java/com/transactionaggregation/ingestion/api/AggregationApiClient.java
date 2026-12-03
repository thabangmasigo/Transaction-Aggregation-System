package com.transactionaggregation.ingestion.api;

import java.util.List;

import com.transactionaggregation.ingestion.WorkerProperties;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * Sends transactions to the aggregation API, which owns storage. A 5xx or a connection
 * failure surfaces as Spring's usual {@code RestClientException} and is safe to retry,
 * because ingestion is idempotent. A 4xx surfaces as a {@link BatchRejectedException}.
 */
@Component
public class AggregationApiClient {

	private final RestClient restClient;

	private final JsonMapper jsonMapper;

	public AggregationApiClient(final RestClient.Builder builder, final JsonMapper jsonMapper,
			final WorkerProperties properties) {
		this.restClient = builder.baseUrl(properties.aggregationApi().baseUrl().toString()).build();
		this.jsonMapper = jsonMapper;
	}

	/**
	 * Sends a batch of transactions to be stored.
	 * @return a result per transaction, in request order
	 */
	public List<BatchIngestion.Result> ingest(final List<CanonicalTransaction> transactions) {
		BatchIngestion.Response response = this.restClient.post()
			.uri("/api/v1/transactions/batch")
			.contentType(MediaType.APPLICATION_JSON)
			.body(new BatchIngestion.Request(transactions))
			.retrieve()
			.onStatus(HttpStatusCode::is4xxClientError, (request, rejected) -> {
				throw new BatchRejectedException("API rejected the batch with " + rejected.getStatusCode().value()
						+ ": " + detail(rejected.getBody().readAllBytes()));
			})
			.body(BatchIngestion.Response.class);
		if (response == null || response.results() == null || response.results().size() != transactions.size()) {
			throw new IllegalStateException("API returned "
					+ ((response != null && response.results() != null) ? response.results().size() : "no")
					+ " results for " + transactions.size() + " transactions");
		}
		return response.results();
	}

	private String detail(final byte[] body) {
		try {
			JsonNode problem = this.jsonMapper.readTree(body);
			JsonNode detail = problem.get("detail");
			return (detail != null && detail.isString()) ? detail.stringValue() : "no detail";
		}
		catch (RuntimeException ex) {
			return "no detail";
		}
	}

}
