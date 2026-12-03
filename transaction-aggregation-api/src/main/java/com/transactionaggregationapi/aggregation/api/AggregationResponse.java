package com.transactionaggregationapi.aggregation.api;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.transactionaggregationapi.aggregation.Dimension;

/**
 * Aggregates for one customer, one {@link Group} per distinct combination of the grouped
 * dimensions.
 *
 * @param totalGroups number of groups across all pages
 */
public record AggregationResponse(String customerId, OffsetDateTime from, OffsetDateTime to, List<Dimension> groupBy,
		String timeZone, int page, int size, long totalGroups, List<Group> groups) {

	/**
	 * Amounts are always positive in storage, so
	 * {@code netAmount = creditTotal - debitTotal}. Amounts are written as strings so no
	 * client parses them as floating point.
	 *
	 * @param dimensions the value of each grouped dimension, keyed by
	 * {@link Dimension#key()}; time buckets are the first day of the bucket and a missing
	 * optional value (e.g. no merchant) is {@code null}
	 */
	public record Group(Map<String, Object> dimensions, long count, long debitCount, long creditCount,
			@JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal debitTotal,
			@JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal creditTotal,
			@JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal netAmount,
			@JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal minAmount,
			@JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal maxAmount,
			@JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal averageAmount) {

	}

}
