package com.transactionaggregation.ingestion.api;

/**
 * A transaction in the API's canonical format. Values stay as text: the worker maps
 * fields and tidies values, but the API is the single place that decides whether a value
 * is valid, so both never disagree.
 */
public record CanonicalTransaction(String transactionId, String sourceSystem, String sourceReference, String customerId,
		String accountNumber, String accountType, String transactionType, String direction, String amount,
		String currency, String transactionTimestamp, String channel, String merchantName, String merchantCategoryCode,
		String merchantCity, String description, String relatedTransactionId) {

}
