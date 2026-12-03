package com.transactionaggregationapi.aggregation;

import jakarta.validation.constraints.Min;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Validated at startup so the configured page sizes can never fall below the smallest
 * size a request may ask for.
 *
 * @param maxRangeDays longest {@code [from, to)} range one query may cover
 * @param maxDimensions most dimensions a caller may group by, not counting the implicit
 * currency
 * @param defaultTimeZone IANA zone used for day, month and year buckets when the caller
 * doesn't give one
 */
@Validated
@ConfigurationProperties("transaction-aggregation.aggregation")
public record AggregationProperties(@DefaultValue("366") @Min(1) int maxRangeDays,
		@DefaultValue("3") @Min(1) int maxDimensions, @DefaultValue("100") @Min(MIN_PAGE_SIZE) int defaultPageSize,
		@DefaultValue("1000") @Min(MIN_PAGE_SIZE) int maxPageSize,
		@DefaultValue("Africa/Johannesburg") String defaultTimeZone) {

	/** Smallest page size a request may ask for. */
	public static final int MIN_PAGE_SIZE = 10;

}
