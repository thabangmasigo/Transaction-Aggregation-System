package com.transactionaggregationapi.aggregation;

/**
 * A property transactions can be grouped by. Each dimension owns the SQL expression it
 * groups on, so aggregation SQL is only ever assembled from these fixed fragments and
 * never from caller input. Time buckets are evaluated in the query's time zone, bound as
 * {@code :timeZone}, and are reported as the first day of the bucket.
 */
public enum Dimension {

	ACCOUNT_NUMBER("accountNumber", "account_number"), ACCOUNT_TYPE("accountType", "account_type"),
	TRANSACTION_TYPE("transactionType", "transaction_type"), DIRECTION("direction", "direction"),
	CHANNEL("channel", "channel"), MERCHANT_NAME("merchantName", "merchant_name"),
	MERCHANT_CATEGORY_CODE("merchantCategoryCode", "merchant_category_code"),
	/** Always grouped, so amounts in different currencies are never added together. */
	CURRENCY("currency", "currency"), DAY("day", "(transaction_timestamp AT TIME ZONE :timeZone)::date"),
	MONTH("month", "date_trunc('month', transaction_timestamp AT TIME ZONE :timeZone)::date"),
	YEAR("year", "date_trunc('year', transaction_timestamp AT TIME ZONE :timeZone)::date");

	private final String key;

	private final String sql;

	Dimension(final String key, final String sql) {
		this.key = key;
		this.sql = sql;
	}

	/** The name of this dimension in a response. */
	public String key() {
		return this.key;
	}

	String sql() {
		return this.sql;
	}

	boolean isTimeBucket() {
		return this == DAY || this == MONTH || this == YEAR;
	}

}
