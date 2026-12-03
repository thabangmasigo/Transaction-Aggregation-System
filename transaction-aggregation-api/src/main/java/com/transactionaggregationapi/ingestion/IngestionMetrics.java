package com.transactionaggregationapi.ingestion;

import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;

import com.transactionaggregationapi.ingestion.IngestionResult.Outcome;
import com.transactionaggregationapi.ingestion.api.BatchIngestion;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.stereotype.Component;

/**
 * Ingestion metrics, recorded once a batch is committed so a batch that rolls back is
 * never counted as stored:
 * <ul>
 * <li>{@code ingestion_transactions_total{outcome}}: transactions by outcome
 * ({@code created}, {@code duplicate}, {@code invalid}, {@code conflict}). Conflicts mean
 * a source sent different content under an id it already used, which needs
 * reconciliation.</li>
 * <li>{@code ingestion_batch_size}: transactions per request.</li>
 * </ul>
 */
@Component
public class IngestionMetrics {

	private final Map<Outcome, Counter> outcomes = new EnumMap<>(Outcome.class);

	private final DistributionSummary batchSize;

	IngestionMetrics(final MeterRegistry registry) {
		for (Outcome outcome : Outcome.values()) {
			this.outcomes.put(outcome,
					Counter.builder("ingestion.transactions")
						.description("Transactions received for storage, by outcome")
						.tag("outcome", outcome.name().toLowerCase(Locale.ROOT))
						.register(registry));
		}
		this.batchSize = DistributionSummary.builder("ingestion.batch.size")
			.description("Transactions per ingestion request")
			.register(registry);
	}

	public void record(final BatchIngestion.Response response) {
		this.batchSize.record(response.total());
		for (IngestionResult result : response.results()) {
			this.outcomes.get(result.outcome()).increment();
		}
	}

}
