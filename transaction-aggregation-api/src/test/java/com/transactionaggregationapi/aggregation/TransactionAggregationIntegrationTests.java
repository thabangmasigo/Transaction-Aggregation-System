package com.transactionaggregationapi.aggregation;

import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.transactionaggregationapi.TestcontainersConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("local")
@SpringBootTest(properties = { "transaction-aggregation.aggregation.max-range-days=40",
		"transaction-aggregation.aggregation.max-page-size=20" })
@AutoConfigureMockMvc
class TransactionAggregationIntegrationTests {

	private static final String CUSTOMER = "CUST00000231";

	private static final String ACCOUNT = "1000002300";

	private static final String FROM = "2026-10-01T00:00:00+02:00";

	private static final String TO = "2026-11-01T00:00:00+02:00";

	@Autowired
	private MockMvc mvc;

	@Autowired
	private JsonMapper jsonMapper;

	@Autowired
	private JdbcClient jdbc;

	private int sourceReference;

	@BeforeEach
	void clearTransactions() {
		this.jdbc.sql("DELETE FROM transactions").update();
	}

	@Test
	void totalsDebitsAndCreditsForTheWholeRange() throws Exception {
		store(transaction("DEBIT", "100.00"), transaction("DEBIT", "50.25"),
				with(transaction("CREDIT", "1000.00"), "transactionType", "SALARY"));

		aggregate(query()).andExpect(status().isOk())
			.andExpect(header().string("Cache-Control", "no-store"))
			.andExpect(jsonPath("$.customerId").value(CUSTOMER))
			.andExpect(jsonPath("$.from").value(sameInstant(FROM)))
			.andExpect(jsonPath("$.to").value(sameInstant(TO)))
			.andExpect(jsonPath("$.groupBy").value(contains("CURRENCY")))
			.andExpect(jsonPath("$.totalGroups").value(1))
			.andExpect(jsonPath("$.groups[0].dimensions.currency").value("ZAR"))
			.andExpect(jsonPath("$.groups[0].count").value(3))
			.andExpect(jsonPath("$.groups[0].debitCount").value(2))
			.andExpect(jsonPath("$.groups[0].creditCount").value(1))
			.andExpect(jsonPath("$.groups[0].debitTotal").value("150.2500"))
			.andExpect(jsonPath("$.groups[0].creditTotal").value("1000.0000"))
			.andExpect(jsonPath("$.groups[0].netAmount").value("849.7500"))
			.andExpect(jsonPath("$.groups[0].minAmount").value("50.2500"))
			.andExpect(jsonPath("$.groups[0].maxAmount").value("1000.0000"))
			.andExpect(jsonPath("$.groups[0].averageAmount").value("383.4167"));
	}

	@Test
	void groupsByTheRequestedDimensionsInOrder() throws Exception {
		store(transaction("DEBIT", "10.00"), transaction("DEBIT", "20.00"),
				with(transaction("DEBIT", "5.00"), "transactionType", "FEE"));

		aggregate(with(query(), "groupBy", List.of("TRANSACTION_TYPE", "MONTH"))).andExpect(status().isOk())
			.andExpect(jsonPath("$.groupBy").value(contains("TRANSACTION_TYPE", "MONTH", "CURRENCY")))
			.andExpect(jsonPath("$.totalGroups").value(2))
			.andExpect(jsonPath("$.groups[*].dimensions.transactionType").value(contains("CARD_PURCHASE", "FEE")))
			.andExpect(jsonPath("$.groups[*].dimensions.month").value(contains("2026-10-01", "2026-10-01")))
			.andExpect(jsonPath("$.groups[0].debitTotal").value("30.0000"))
			.andExpect(jsonPath("$.groups[1].debitTotal").value("5.0000"));
	}

	@Test
	void timeBucketsFollowTheRequestedTimeZone() throws Exception {
		// 23:30 UTC on 10 October is 01:30 on 11 October in Johannesburg.
		store(with(transaction("DEBIT", "10.00"), "transactionTimestamp", "2026-10-10T23:30:00Z"));

		aggregate(with(query(), "groupBy", List.of("DAY")))
			.andExpect(jsonPath("$.timeZone").value("Africa/Johannesburg"))
			.andExpect(jsonPath("$.groups[0].dimensions.day").value("2026-10-11"));
		aggregate(with(with(query(), "groupBy", List.of("DAY")), "timeZone", "UTC"))
			.andExpect(jsonPath("$.groups[0].dimensions.day").value("2026-10-10"));
	}

	@Test
	void neverAddsAmountsInDifferentCurrencies() throws Exception {
		store(transaction("DEBIT", "10.00"), with(transaction("DEBIT", "3.00"), "currency", "USD"));

		aggregate(query()).andExpect(jsonPath("$.totalGroups").value(2))
			.andExpect(jsonPath("$.groups[*].dimensions.currency").value(contains("USD", "ZAR")))
			.andExpect(jsonPath("$.groups[*].debitTotal").value(contains("3.0000", "10.0000")));
	}

	@Test
	void appliesFilters() throws Exception {
		store(transaction("DEBIT", "10.00"), with(transaction("DEBIT", "20.00"), "channel", "ONLINE"),
				with(transaction("CREDIT", "30.00"), "transactionType", "EFT_RECEIVED"),
				with(transaction("DEBIT", "40.00"), "accountNumber", "1000009999"));

		aggregate(with(query(), "filters",
				Map.of("accountNumbers", List.of(ACCOUNT), "directions", List.of("DEBIT"), "channels",
						List.of("ONLINE", "ATM"))))
			.andExpect(jsonPath("$.groups[0].count").value(1))
			.andExpect(jsonPath("$.groups[0].debitTotal").value("20.0000"));
	}

	@Test
	void onlyIncludesTheCustomerAndTheHalfOpenRange() throws Exception {
		store(transaction("DEBIT", "1.00"), with(transaction("DEBIT", "2.00"), "customerId", "CUST00000999"),
				with(transaction("DEBIT", "4.00"), "transactionTimestamp", FROM),
				with(transaction("DEBIT", "8.00"), "transactionTimestamp", TO));

		aggregate(query()).andExpect(jsonPath("$.groups[0].count").value(2))
			.andExpect(jsonPath("$.groups[0].debitTotal").value("5.0000"));
	}

	@Test
	void returnsAnEmptyResultWhenNothingMatches() throws Exception {
		aggregate(query()).andExpect(status().isOk())
			.andExpect(jsonPath("$.totalGroups").value(0))
			.andExpect(jsonPath("$.groups").isEmpty());
	}

	@Test
	void pagesThroughGroups() throws Exception {
		List<Map<String, Object>> days = new java.util.ArrayList<>();
		for (int day = 1; day <= 12; day++) {
			days.add(with(transaction("DEBIT", "1.00"), "transactionTimestamp",
					"2026-10-%02dT10:00:00+02:00".formatted(day)));
		}
		store(days.toArray(Map[]::new));
		Map<String, Object> byDay = with(with(query(), "groupBy", List.of("DAY")), "size", 10);

		aggregate(with(byDay, "page", 1)).andExpect(jsonPath("$.totalGroups").value(12))
			.andExpect(jsonPath("$.groups[*].dimensions.day").value(contains("2026-10-11", "2026-10-12")));
		aggregate(with(byDay, "page", 5)).andExpect(jsonPath("$.totalGroups").value(12))
			.andExpect(jsonPath("$.groups").isEmpty());
	}

	@Test
	void rejectsInvalidRequests() throws Exception {
		expectBadRequest(without(query(), "customerId"), "customerId: must not be blank");
		expectBadRequest(with(query(), "customerId", " "), "customerId: must not be blank");
		expectBadRequest(without(query(), "to"), "to: must not be null");
		expectBadRequest(with(with(query(), "from", TO), "to", FROM), "to: must be after from");
		expectBadRequest(with(query(), "to", "2026-12-01T00:00:00+02:00"),
				"to: must not be more than 40 days after from");
		expectBadRequest(with(query(), "groupBy", List.of("SHOE_SIZE")), null);
		expectBadRequest(with(query(), "groupBy", List.of("DAY", "CHANNEL", "DIRECTION", "ACCOUNT_TYPE")),
				"groupBy: must not contain more than 3 dimensions besides CURRENCY");
		expectBadRequest(with(query(), "timeZone", "+02:00"), "timeZone: must be an IANA time zone id");
		expectBadRequest(with(query(), "size", 21), "size: must be less than or equal to 20");
		expectBadRequest(with(query(), "size", 9), "size: must be greater than or equal to 10");
		expectBadRequest(with(query(), "page", -1), "page: must be greater than or equal to 0");
	}

	@Test
	void reportsEveryValidationErrorAtOnce() throws Exception {
		Map<String, Object> invalid = with(with(without(query(), "customerId"), "timeZone", "Mars/Olympus"), "size", 9);

		aggregate(invalid).andExpect(status().isBadRequest())
			.andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
			.andExpect(jsonPath("$.errors")
				.value(contains("customerId: must not be blank", "size: must be greater than or equal to 10",
						"timeZone: must be an IANA time zone id such as Africa/Johannesburg")));
	}

	@Test
	void errorsDoNotRepeatTheIdentifiersThatWereSent() throws Exception {
		Map<String, Object> invalid = with(with(query(), "from", TO), "to", FROM);
		with(invalid, "filters", Map.of("accountNumbers", List.of(ACCOUNT)));

		aggregate(invalid).andExpect(status().isBadRequest())
			.andExpect(content().string(not(containsString(CUSTOMER))))
			.andExpect(content().string(not(containsString(ACCOUNT))));
	}

	private void expectBadRequest(final Map<String, Object> query, final String detail) throws Exception {
		ResultActions result = aggregate(query).andExpect(status().isBadRequest());
		if (detail != null) {
			result.andExpect(jsonPath("$.detail").value(containsString(detail)));
		}
	}

	private Map<String, Object> query() {
		Map<String, Object> query = new HashMap<>();
		query.put("customerId", CUSTOMER);
		query.put("from", FROM);
		query.put("to", TO);
		return query;
	}

	private ResultActions aggregate(final Map<String, Object> query) throws Exception {
		return this.mvc.perform(post("/api/v1/transactions/aggregates/query").contentType(MediaType.APPLICATION_JSON)
			.content(this.jsonMapper.writeValueAsString(query)));
	}

	@SafeVarargs
	private void store(final Map<String, Object>... transactions) throws Exception {
		this.mvc
			.perform(post("/api/v1/transactions/batch").contentType(MediaType.APPLICATION_JSON)
				.content(this.jsonMapper.writeValueAsString(Map.of("transactions", List.of(transactions)))))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.failed").value(0));
	}

	private Map<String, Object> transaction(final String direction, final String amount) {
		Map<String, Object> transaction = new HashMap<>();
		transaction.put("transactionId", UUID.randomUUID().toString());
		transaction.put("sourceSystem", "CARD_SWITCH");
		transaction.put("sourceReference", "CS%012d".formatted(++this.sourceReference));
		transaction.put("customerId", CUSTOMER);
		transaction.put("accountNumber", ACCOUNT);
		transaction.put("accountType", "CHEQUE");
		transaction.put("transactionType", "CARD_PURCHASE");
		transaction.put("direction", direction);
		transaction.put("amount", amount);
		transaction.put("currency", "ZAR");
		transaction.put("transactionTimestamp", "2026-10-15T12:00:00+02:00");
		transaction.put("channel", "POS");
		return transaction;
	}

	private static Map<String, Object> with(final Map<String, Object> map, final String field, final Object value) {
		map.put(field, value);
		return map;
	}

	private static Map<String, Object> without(final Map<String, Object> map, final String field) {
		map.remove(field);
		return map;
	}

	/**
	 * Matches a serialized date-time that denotes the same instant, whatever offset it is
	 * written with.
	 */
	private static org.hamcrest.Matcher<Object> sameInstant(final String expected) {
		return new org.hamcrest.CustomTypeSafeMatcher<>("the same instant as " + expected) {
			@Override
			protected boolean matchesSafely(final Object actual) {
				return OffsetDateTime.parse(actual.toString()).isEqual(OffsetDateTime.parse(expected));
			}
		};
	}

}
