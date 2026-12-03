package com.transactionaggregation.ingestion;

import java.net.URI;
import java.time.Duration;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("transaction-aggregator")
public record WorkerProperties(@Valid @NotNull AggregationApi aggregationApi, @Valid @NotNull Topics topics) {

	/**
	 * Where and how transactions are sent for storage.
	 *
	 * @param batchSize most transactions sent in one request; must not exceed the API's
	 * own limit (1000 by default)
	 */
	public record AggregationApi(@NotNull URI baseUrl, @DefaultValue("500") @Min(1) @Max(1000) int batchSize) {

	}

	/**
	 * The topics this system owns. The worker creates them on startup and keeps their
	 * partitions and settings in line with this definition, see
	 * {@link TopicConfiguration}.
	 *
	 * @param transactionEvents source transactions to ingest
	 * @param badTransactions transactions that could not be stored, with the reason, for
	 * investigation and replay
	 * @param fileEvents input files to ingest, and requests to cancel them
	 * @param fileOutcomes the outcome of each file once it reaches a final state, keyed
	 * by file id; compacted, so it also holds the latest outcome of every file
	 * ({@code retention} is then how long a deleted file's tombstone stays)
	 */
	public record Topics(@Valid @NotNull Topic transactionEvents, @Valid @NotNull Topic badTransactions,
			@Valid @NotNull Topic fileEvents, @Valid @NotNull Topic fileOutcomes) {

	}

	/**
	 * A topic's definition.
	 *
	 * @param partitions can only ever be increased; doing so moves keys to different
	 * partitions, so a customer's events in flight at the time may be consumed out of
	 * order
	 * @param replicas copies of each partition; at least 3 in production
	 * @param minInSyncReplicas copies that must have a write before it's acknowledged
	 * ({@code acks=all}); 2 in production, so one broker can fail without losing an
	 * acknowledged event
	 * @param retention how long events are kept, which is also how far back they can be
	 * replayed
	 */
	public record Topic(@NotBlank String name, @Min(1) int partitions, @Min(1) short replicas,
			@Min(1) int minInSyncReplicas, @NotNull Duration retention) {

	}

}
