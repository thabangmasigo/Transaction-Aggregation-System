package com.transactionaggregationapi.ingestion;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * SHA-256 of a transaction's normalized content. Two transactions with the same
 * fingerprint carry the same information even if they were written differently (e.g.
 * {@code 10.5} vs {@code 10.50}, or the same instant in another time zone).
 */
final class TransactionFingerprint {

	private static final String SEPARATOR = "\u001f";

	private TransactionFingerprint() {
	}

	static String of(final Transaction t) {
		String content = Stream
			.of(t.transactionId(), t.sourceSystem(), t.sourceReference(), t.customerId(), t.accountNumber(),
					t.accountType(), t.transactionType(), t.direction(),
					t.amount().stripTrailingZeros().toPlainString(), t.currency(), t.transactionTimestamp().toInstant(),
					t.channel(), t.merchantName(), t.merchantCategoryCode(), t.merchantCity(), t.description(),
					t.relatedTransactionId())
			.map((value) -> Objects.toString(value, ""))
			.collect(Collectors.joining(SEPARATOR));
		try {
			byte[] hash = MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8));
			return HexFormat.of().formatHex(hash);
		}
		catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException("SHA-256 is not available", ex);
		}
	}

}
