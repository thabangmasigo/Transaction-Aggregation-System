package com.transactionaggregationapi.aggregation.api;

import java.time.ZoneId;

import com.transactionaggregationapi.aggregation.AggregationProperties;
import com.transactionaggregationapi.aggregation.AggregationQuery;
import com.transactionaggregationapi.aggregation.AggregationService;
import jakarta.validation.Valid;
import lombok.AllArgsConstructor;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Aggregates of one customer's transactions over {@code [from, to)}. This is a read, but
 * it's a POST so that the customer id and account numbers are in the body instead of the
 * URL. All validation is declared on {@link AggregationRequest}; an invalid request gets
 * a 400 problem detail listing every error.
 */
@RestController
@AllArgsConstructor
@RequestMapping("/api/v1/transactions/aggregates")
class TransactionAggregationController {

	private final AggregationService service;

	private final AggregationProperties properties;

	@PostMapping("/query")
	ResponseEntity<AggregationResponse> aggregate(@Valid @RequestBody final AggregationRequest request) {
		AggregationQuery query = new AggregationQuery(request.customerId(), request.from(), request.to(),
				AggregationQuery.withCurrency(request.groupBy()),
				(request.filters() != null) ? request.filters() : AggregationQuery.Filters.none(),
				ZoneId.of((request.timeZone() != null) ? request.timeZone() : this.properties.defaultTimeZone()),
				(request.page() != null) ? request.page() : 0,
				(request.size() != null) ? request.size() : this.properties.defaultPageSize());
		// Customer financial data: no shared or browser cache may keep a copy.
		return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(this.service.aggregate(query));
	}

}
