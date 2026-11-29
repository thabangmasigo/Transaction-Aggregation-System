package com.transactionaggregationapi.aggregation;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;

import com.transactionaggregationapi.ingestion.Transaction.AccountType;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AggregationRepositoryTests {

	private static final OffsetDateTime FROM = OffsetDateTime.parse("2026-10-01T00:00:00+02:00");

	@Test
	void callerValuesAreBoundNeverConcatenated() {
		String hostile = "x' OR '1'='1";
		AggregationQuery query = new AggregationQuery(hostile, FROM, FROM.plusDays(1),
				List.of(Dimension.MONTH, Dimension.CURRENCY),
				new AggregationQuery.Filters(List.of(hostile), List.of(AccountType.CHEQUE), null, null, null,
						List.of(hostile)),
				ZoneId.of("Africa/Johannesburg"), 0, 10);

		AggregationRepository.Statement statement = AggregationRepository.statement(query);

		assertThat(statement.sql()).doesNotContain(hostile).doesNotContain("Africa/Johannesburg");
		assertThat(statement.sql()).contains("customer_id = :customerId", "account_number IN (:accountNumbers)",
				"account_type IN (:accountTypes)", "currency IN (:currencies)", "AT TIME ZONE :timeZone");
		assertThat(statement.params().getValue("customerId")).isEqualTo(hostile);
		assertThat(statement.params().getValue("accountTypes")).isEqualTo(List.of("CHEQUE"));
		assertThat(statement.params().getValue("timeZone")).isEqualTo("Africa/Johannesburg");
	}

	@Test
	void onlyRequestedFiltersAreApplied() {
		AggregationQuery query = new AggregationQuery("CUST1", FROM, FROM.plusDays(1), List.of(Dimension.CURRENCY),
				AggregationQuery.Filters.none(), ZoneId.of("UTC"), 2, 50);

		AggregationRepository.Statement statement = AggregationRepository.statement(query);

		assertThat(statement.sql()).doesNotContain(" IN (").doesNotContain(":timeZone");
		assertThat(statement.params().hasValue("timeZone")).isFalse();
		assertThat(statement.params().getValue("offset")).isEqualTo(100L);
	}

}
