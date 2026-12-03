package com.transactionaggregationapi.ingestion;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.transactionaggregationapi.ingestion.IngestionResult.Outcome;
import com.transactionaggregationapi.ingestion.api.BatchIngestion;
import lombok.AllArgsConstructor;
import tools.jackson.databind.JsonNode;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Stores a batch of transactions and reports an outcome per transaction. Storing is
 * idempotent: resending a transaction that is already stored with the same content
 * succeeds as {@link Outcome#DUPLICATE}, so a caller can safely retry a whole batch after
 * a timeout or a server error.
 */
@AllArgsConstructor
@Service
public class TransactionIngestionService {

	private final TransactionReader reader;

	private final TransactionRepository repository;

	@Transactional
	public BatchIngestion.Response ingest(final List<JsonNode> items) {
		IngestionResult[] results = new IngestionResult[items.size()];
		List<Integer> indexes = new ArrayList<>();
		List<Transaction> transactions = new ArrayList<>();
		List<String> fingerprints = new ArrayList<>();
		for (int i = 0; i < items.size(); i++) {
			switch (this.reader.read(items.get(i))) {
				case TransactionReader.Invalid invalid ->
					results[i] = IngestionResult.of(i, invalid.transactionId(), Outcome.INVALID, invalid.errors());
				case TransactionReader.Valid valid -> {
					indexes.add(i);
					transactions.add(valid.transaction());
					fingerprints.add(TransactionFingerprint.of(valid.transaction()));
				}
			}
		}
		if (!transactions.isEmpty()) {
			store(transactions, fingerprints, indexes, results);
		}
		return BatchIngestion.Response.of(Arrays.asList(results));
	}

	private void store(final List<Transaction> transactions, final List<String> fingerprints,
			final List<Integer> indexes, final IngestionResult[] results) {
		boolean[] inserted = this.repository.insertIfAbsent(transactions, fingerprints);
		List<UUID> notInserted = new ArrayList<>();
		for (int i = 0; i < inserted.length; i++) {
			if (!inserted[i]) {
				notInserted.add(transactions.get(i).transactionId());
			}
		}
		// Rows inserted earlier in this batch are visible here too, so repeats within one
		// batch resolve the same way.
		Map<UUID, String> stored = this.repository.findFingerprints(notInserted);
		for (int i = 0; i < inserted.length; i++) {
			Transaction transaction = transactions.get(i);
			int index = indexes.get(i);
			String id = transaction.transactionId().toString();
			if (inserted[i]) {
				results[index] = IngestionResult.of(index, id, Outcome.CREATED, List.of());
				continue;
			}
			String storedFingerprint = stored.get(transaction.transactionId());
			if (storedFingerprint == null) {
				results[index] = IngestionResult.of(index, id, Outcome.CONFLICT, List
					.of("sourceReference: already stored for another transaction from " + transaction.sourceSystem()));
			}
			else if (storedFingerprint.equals(fingerprints.get(i))) {
				results[index] = IngestionResult.of(index, id, Outcome.DUPLICATE, List.of());
			}
			else {
				results[index] = IngestionResult.of(index, id, Outcome.CONFLICT,
						List.of("transactionId: already stored with different content"));
			}
		}
	}

}
