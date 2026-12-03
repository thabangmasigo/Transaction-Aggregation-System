package com.transactionaggregationapi.ingestion.api;

import com.transactionaggregationapi.ingestion.IngestionMetrics;
import com.transactionaggregationapi.ingestion.IngestionProperties;
import com.transactionaggregationapi.ingestion.TransactionIngestionService;
import lombok.AllArgsConstructor;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Batch ingestion. Responds 200 with a result per transaction whenever the batch itself
 * is acceptable, even if some or all transactions failed. A 4xx means the request as a
 * whole was rejected and nothing was stored; a 5xx means nothing was stored and the whole
 * batch can be retried.
 */
@RestController
@AllArgsConstructor
@RequestMapping("/api/v1/transactions")
class TransactionIngestionController {

	private final TransactionIngestionService service;

	private final IngestionProperties properties;

	private final IngestionMetrics metrics;

	@PostMapping("/batch")
	BatchIngestion.Response ingest(@RequestBody final BatchIngestion.Request request) {
		if (request.transactions() == null || request.transactions().isEmpty()) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
					"transactions must contain at least one transaction");
		}
		if (request.transactions().size() > this.properties.maxBatchSize()) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
					"transactions must not contain more than " + this.properties.maxBatchSize() + " transactions");
		}
		BatchIngestion.Response response = this.service.ingest(request.transactions());
		// After the service returns, so the batch is committed.
		this.metrics.record(response);
		return response;
	}

}
