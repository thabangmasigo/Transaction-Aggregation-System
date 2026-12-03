package com.transactionaggregationapi.ingestion;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.stereotype.Repository;

@Repository
class TransactionRepository {

	// ON CONFLICT without a target skips rows that clash on the transaction id or on the
	// source reference.
	private static final String INSERT_IF_ABSENT = """
			INSERT INTO transactions (transaction_id, source_system, source_reference, customer_id, account_number,
			    account_type, transaction_type, direction, amount, currency, transaction_timestamp, channel,
			    merchant_name, merchant_category_code, merchant_city, description, related_transaction_id, fingerprint)
			VALUES (:transactionId, :sourceSystem, :sourceReference, :customerId, :accountNumber,
			    :accountType, :transactionType, :direction, :amount, :currency, :transactionTimestamp, :channel,
			    :merchantName, :merchantCategoryCode, :merchantCity, :description, :relatedTransactionId, :fingerprint)
			ON CONFLICT DO NOTHING
			""";

	private final NamedParameterJdbcTemplate jdbc;

	TransactionRepository(final NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * Inserts each transaction unless one with the same id or source reference already
	 * exists.
	 * @return for each transaction, in order, whether it was inserted
	 */
	boolean[] insertIfAbsent(final List<Transaction> transactions, final List<String> fingerprints) {
		SqlParameterSource[] params = new SqlParameterSource[transactions.size()];
		for (int i = 0; i < params.length; i++) {
			params[i] = parameters(transactions.get(i), fingerprints.get(i));
		}
		int[] counts = this.jdbc.batchUpdate(INSERT_IF_ABSENT, params);
		boolean[] inserted = new boolean[counts.length];
		for (int i = 0; i < counts.length; i++) {
			// Needs real per-statement counts, so the driver must not use
			// reWriteBatchedInserts.
			if (counts[i] != 0 && counts[i] != 1) {
				throw new IllegalStateException("Unexpected update count " + counts[i] + " for batch insert");
			}
			inserted[i] = counts[i] == 1;
		}
		return inserted;
	}

	Map<UUID, String> findFingerprints(final Collection<UUID> transactionIds) {
		Map<UUID, String> fingerprints = new HashMap<>();
		if (transactionIds.isEmpty()) {
			return fingerprints;
		}
		// A row callback, called once per row (an expression lambda would also match
		// ResultSetExtractor).
		RowCallbackHandler collect = (rs) -> fingerprints.put(rs.getObject("transaction_id", UUID.class),
				rs.getString("fingerprint"));
		this.jdbc.query("SELECT transaction_id, fingerprint FROM transactions WHERE transaction_id IN (:ids)",
				Map.of("ids", transactionIds), collect);
		return fingerprints;
	}

	private static SqlParameterSource parameters(final Transaction t, final String fingerprint) {
		return new MapSqlParameterSource().addValue("transactionId", t.transactionId())
			.addValue("sourceSystem", t.sourceSystem())
			.addValue("sourceReference", t.sourceReference())
			.addValue("customerId", t.customerId())
			.addValue("accountNumber", t.accountNumber())
			.addValue("accountType", t.accountType().name())
			.addValue("transactionType", t.transactionType().name())
			.addValue("direction", t.direction().name())
			.addValue("amount", t.amount())
			.addValue("currency", t.currency())
			.addValue("transactionTimestamp", t.transactionTimestamp())
			.addValue("channel", t.channel().name())
			.addValue("merchantName", t.merchantName())
			.addValue("merchantCategoryCode", t.merchantCategoryCode())
			.addValue("merchantCity", t.merchantCity())
			.addValue("description", t.description())
			.addValue("relatedTransactionId", t.relatedTransactionId())
			.addValue("fingerprint", fingerprint);
	}

}
