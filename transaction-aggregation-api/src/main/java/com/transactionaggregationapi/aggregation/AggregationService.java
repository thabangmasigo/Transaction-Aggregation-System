package com.transactionaggregationapi.aggregation;

import com.transactionaggregationapi.aggregation.api.AggregationResponse;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Aggregates one customer's stored transactions, computed from the transactions
 * themselves on every request.
 */
@Slf4j
@Service
@AllArgsConstructor
public class AggregationService {

	private final AggregationRepository repository;

	@Transactional(readOnly = true)
	public AggregationResponse aggregate(final AggregationQuery query) {
		log.info("Aggregate request for: {}", query);
		AggregationRepository.Page page = this.repository.aggregate(query);
		return new AggregationResponse(query.customerId(), query.from(), query.to(), query.groupBy(),
				query.timeZone().getId(), query.page(), query.size(), page.totalGroups(), page.groups());
	}

}
