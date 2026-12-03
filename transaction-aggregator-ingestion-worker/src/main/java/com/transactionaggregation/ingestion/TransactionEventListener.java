package com.transactionaggregation.ingestion;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import com.transactionaggregation.ingestion.api.AggregationApiClient;
import com.transactionaggregation.ingestion.api.BatchIngestion;
import com.transactionaggregation.ingestion.api.BatchRejectedException;
import com.transactionaggregation.ingestion.api.CanonicalTransaction;
import com.transactionaggregation.ingestion.events.BadTransaction.Reason;
import com.transactionaggregation.ingestion.events.BadTransactionPublisher;
import com.transactionaggregation.ingestion.source.SourceTransactionMapper;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Consumes transaction events a poll at a time, transforms them and sends them to the API
 * in batches. Each event ends up stored by the API or on the bad-transactions topic;
 * offsets are committed only after that, so nothing is silently lost. Any other failure
 * (API down, a 5xx, Kafka unavailable) throws, and the whole poll is retried with backoff
 * (see {@link KafkaConfiguration}). Retrying is safe because the API stores idempotently:
 * events stored by the first attempt come back as {@code DUPLICATE}.
 * <p>
 * Logs carry counts and Kafka coordinates only, never transaction content.
 */
@Component
class TransactionEventListener {

	private static final Logger logger = LoggerFactory.getLogger(TransactionEventListener.class);

	private final SourceTransactionMapper mapper;

	private final AggregationApiClient api;

	private final BadTransactionPublisher badTransactions;

	private final WorkerMetrics metrics;

	private final int batchSize;

	TransactionEventListener(final SourceTransactionMapper mapper, final AggregationApiClient api,
			final BadTransactionPublisher badTransactions, final WorkerMetrics metrics,
			final WorkerProperties properties) {
		this.mapper = mapper;
		this.api = api;
		this.badTransactions = badTransactions;
		this.metrics = metrics;
		this.batchSize = properties.aggregationApi().batchSize();
	}

	@KafkaListener(topics = "${transaction-aggregator.topics.transaction-events.name}", batch = "true")
	void onTransactionEvents(final List<ConsumerRecord<String, String>> events) {
		List<CompletableFuture<?>> published = new ArrayList<>();
		List<ConsumerRecord<String, String>> readable = new ArrayList<>();
		List<CanonicalTransaction> transactions = new ArrayList<>();
		for (ConsumerRecord<String, String> event : events) {
			switch (this.mapper.map(event.value())) {
				case SourceTransactionMapper.Mapped mapped -> {
					readable.add(event);
					transactions.add(mapped.transaction());
				}
				case SourceTransactionMapper.Unreadable unreadable ->
					published.add(this.badTransactions.publish(event, Reason.UNREADABLE, null, unreadable.errors()));
			}
		}
		Tally tally = new Tally(events.size(), events.size() - readable.size());
		for (int start = 0; start < transactions.size(); start += this.batchSize) {
			int end = Math.min(start + this.batchSize, transactions.size());
			send(readable.subList(start, end), transactions.subList(start, end), published, tally);
		}
		// Offsets are committed when this method returns, so every bad transaction must
		// be on its topic first.
		CompletableFuture.allOf(published.toArray(CompletableFuture[]::new)).join();
		logger.info(
				"Processed {} transaction events: {} stored, {} duplicate, {} unreadable, {} invalid, "
						+ "{} conflict, {} rejected",
				tally.events, tally.created, tally.duplicate, tally.unreadable, tally.invalid, tally.conflict,
				tally.rejected);
		this.metrics.processed(tally.counts());
	}

	private void send(final List<ConsumerRecord<String, String>> events, final List<CanonicalTransaction> transactions,
			final List<CompletableFuture<?>> published, final Tally tally) {
		List<BatchIngestion.Result> results;
		try {
			results = this.api.ingest(transactions);
		}
		catch (BatchRejectedException ex) {
			logger.error("{} transactions from {}-{} offsets {}..{} sent to bad transactions: {}", events.size(),
					events.getFirst().topic(), events.getFirst().partition(), events.getFirst().offset(),
					events.getLast().offset(), ex.getMessage());
			for (int i = 0; i < events.size(); i++) {
				published.add(this.badTransactions.publish(events.get(i), Reason.REJECTED,
						transactions.get(i).transactionId(), List.of(ex.getMessage())));
			}
			tally.rejected += events.size();
			return;
		}
		for (BatchIngestion.Result result : results) {
			if (result.status() == BatchIngestion.Status.SUCCESS) {
				if ("DUPLICATE".equals(result.outcome())) {
					tally.duplicate++;
				}
				else {
					tally.created++;
				}
				continue;
			}
			Reason reason = "CONFLICT".equals(result.outcome()) ? Reason.CONFLICT : Reason.INVALID;
			published.add(this.badTransactions.publish(events.get(result.index()), reason, result.transactionId(),
					result.errors()));
			if (reason == Reason.CONFLICT) {
				tally.conflict++;
			}
			else {
				tally.invalid++;
			}
		}
	}

	private static final class Tally {

		final int events;

		final int unreadable;

		int created;

		int duplicate;

		int invalid;

		int conflict;

		int rejected;

		Tally(final int events, final int unreadable) {
			this.events = events;
			this.unreadable = unreadable;
		}

		Map<WorkerMetrics.Outcome, Integer> counts() {
			return Map.of(WorkerMetrics.Outcome.CREATED, this.created, WorkerMetrics.Outcome.DUPLICATE, this.duplicate,
					WorkerMetrics.Outcome.UNREADABLE, this.unreadable, WorkerMetrics.Outcome.INVALID, this.invalid,
					WorkerMetrics.Outcome.CONFLICT, this.conflict, WorkerMetrics.Outcome.REJECTED, this.rejected);
		}

	}

}
