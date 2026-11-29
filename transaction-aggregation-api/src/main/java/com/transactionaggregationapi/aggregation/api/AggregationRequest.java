package com.transactionaggregationapi.aggregation.api;

import java.time.OffsetDateTime;
import java.util.List;

import com.transactionaggregationapi.aggregation.AggregationProperties;
import com.transactionaggregationapi.aggregation.AggregationQuery;
import com.transactionaggregationapi.aggregation.Dimension;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * Body of an aggregation query. Identifiers such as the customer id and account numbers travel in the body rather
 * than the URL so they don't end up in access logs, traces or browser history. Single-field rules are declared on the
 * fields; rules that span fields or depend on configuration are in {@link ValidAggregationRequest}.
 * @param from start of the range, inclusive
 * @param to end of the range, exclusive
 * @param groupBy dimensions to group by; {@link Dimension#CURRENCY} is always added
 * @param timeZone IANA zone for day, month and year buckets; defaults to the configured zone
 * @param size groups per page; defaults to the configured page size
 */
@ValidAggregationRequest
public record AggregationRequest(
		@NotBlank @Size(max = 50) String customerId,
		@NotNull OffsetDateTime from,
		@NotNull OffsetDateTime to,
		List<Dimension> groupBy,
		AggregationQuery.Filters filters,
		String timeZone,
		@Min(0) Integer page,
		@Min(AggregationProperties.MIN_PAGE_SIZE) Integer size) {

}
