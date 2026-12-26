package com.transactionaggregationapi.ingestion;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.transactionaggregationapi.TestcontainersConfiguration;
import io.micrometer.core.instrument.MeterRegistry;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("local")
@SpringBootTest(properties = "transaction-aggregation.ingestion.max-batch-size=5")
@AutoConfigureMockMvc
class TransactionIngestionIntegrationTests {

	@Autowired
	private MockMvc mvc;

	@Autowired
	private JsonMapper jsonMapper;

	@Autowired
	private JdbcClient jdbc;

	@Autowired
	private MeterRegistry meterRegistry;

	private int sourceReference;

	@BeforeEach
	void clearTransactions() {
		this.jdbc.sql("DELETE FROM transactions").update();
	}

	@Test
	void storesNewTransactions() throws Exception {
		Map<String, Object> first = transaction();
		Map<String, Object> second = transaction();

		ingest(first, second).andExpect(status().isOk())
			.andExpect(jsonPath("$.total").value(2))
			.andExpect(jsonPath("$.succeeded").value(2))
			.andExpect(jsonPath("$.failed").value(0))
			.andExpect(jsonPath("$.results[*].transactionId")
				.value(contains(first.get("transactionId"), second.get("transactionId"))))
			.andExpect(jsonPath("$.results[*].status").value(contains("SUCCESS", "SUCCESS")))
			.andExpect(jsonPath("$.results[*].outcome").value(contains("CREATED", "CREATED")))
			.andExpect(jsonPath("$.results[0].errors").doesNotExist());

		assertThat(storedCount()).isEqualTo(2);
		Map<String, Object> row = this.jdbc
			.sql("SELECT amount, currency, direction FROM transactions WHERE transaction_id = ?")
			.param(UUID.fromString((String) first.get("transactionId")))
			.query()
			.singleRow();
		assertThat(row.get("amount").toString()).isEqualTo("622.4500");
		assertThat(row).containsEntry("currency", "ZAR").containsEntry("direction", "DEBIT");
	}

	@Test
	void countsEachTransactionByOutcome() throws Exception {
		Map<String, Double> before = outcomeCounts();
		Map<String, Object> stored = transaction();
		ingest(stored).andExpect(status().isOk());
		Map<String, Object> conflicting = new HashMap<>(stored);
		conflicting.put("amount", "1.00");

		ingest(transaction(), stored, with(transaction(), "currency", "ZZZ"), conflicting).andExpect(status().isOk());

		Map<String, Double> after = outcomeCounts();
		assertThat(after.get("created") - before.get("created")).isEqualTo(2);
		assertThat(after.get("duplicate") - before.get("duplicate")).isEqualTo(1);
		assertThat(after.get("invalid") - before.get("invalid")).isEqualTo(1);
		assertThat(after.get("conflict") - before.get("conflict")).isEqualTo(1);
	}

	private Map<String, Double> outcomeCounts() {
		Map<String, Double> counts = new HashMap<>();
		for (String outcome : List.of("created", "duplicate", "invalid", "conflict")) {
			counts.put(outcome,
					this.meterRegistry.get("ingestion.transactions").tag("outcome", outcome).counter().count());
		}
		return counts;
	}

	@Test
	void resendingTheSameTransactionIsAnIdempotentSuccess() throws Exception {
		Map<String, Object> transaction = transaction();
		ingest(transaction).andExpect(jsonPath("$.results[0].outcome").value("CREATED"));

		// Same content written differently: trailing zero on the amount, same instant in
		// UTC.
		Map<String, Object> resend = new HashMap<>(transaction);
		resend.put("amount", "622.450");
		resend.put("transactionTimestamp", "2026-10-01T10:15:50.226Z");

		ingest(resend).andExpect(status().isOk())
			.andExpect(jsonPath("$.results[0].status").value("SUCCESS"))
			.andExpect(jsonPath("$.results[0].outcome").value("DUPLICATE"));
		assertThat(storedCount()).isEqualTo(1);
	}

	@Test
	void sameIdWithDifferentContentIsAConflict() throws Exception {
		Map<String, Object> transaction = transaction();
		ingest(transaction);

		Map<String, Object> changed = new HashMap<>(transaction);
		changed.put("amount", "999.00");

		ingest(changed).andExpect(status().isOk())
			.andExpect(jsonPath("$.results[0].status").value("FAILURE"))
			.andExpect(jsonPath("$.results[0].outcome").value("CONFLICT"))
			.andExpect(
					jsonPath("$.results[0].errors[0]").value("transactionId: already stored with different content"));
		assertThat(this.jdbc.sql("SELECT amount FROM transactions").query(String.class).single()).isEqualTo("622.4500");
	}

	@Test
	void sourceReferenceReusedByAnotherTransactionIsAConflict() throws Exception {
		Map<String, Object> transaction = transaction();
		ingest(transaction);

		Map<String, Object> other = transaction();
		other.put("sourceReference", transaction.get("sourceReference"));

		ingest(other).andExpect(jsonPath("$.results[0].outcome").value("CONFLICT"))
			.andExpect(jsonPath("$.results[0].errors[0]")
				.value("sourceReference: already stored for another transaction from CARD_SWITCH"));
		assertThat(storedCount()).isEqualTo(1);
	}

	@Test
	void repeatsWithinOneBatchAreResolvedAgainstTheFirstOccurrence() throws Exception {
		Map<String, Object> transaction = transaction();
		Map<String, Object> changed = new HashMap<>(transaction);
		changed.put("amount", "1.00");

		ingest(transaction, transaction, changed)
			.andExpect(jsonPath("$.results[*].outcome").value(contains("CREATED", "DUPLICATE", "CONFLICT")));
		assertThat(storedCount()).isEqualTo(1);
	}

	@Test
	void invalidTransactionsFailIndividuallyWhileTheRestAreStored() throws Exception {
		Map<String, Object> valid = transaction();
		Map<String, Object> unparseableAmount = with(transaction(), "amount", "abc");
		Map<String, Object> missingFields = with(with(transaction(), "accountNumber", null), "customerId", " ");
		Map<String, Object> unknownCurrency = with(transaction(), "currency", "ZZZ");
		Map<String, Object> tooManyDecimals = with(transaction(), "amount", "10.505");

		ingest(valid, unparseableAmount, missingFields, unknownCurrency, tooManyDecimals).andExpect(status().isOk())
			.andExpect(jsonPath("$.succeeded").value(1))
			.andExpect(jsonPath("$.failed").value(4))
			.andExpect(jsonPath("$.results[*].outcome")
				.value(contains("CREATED", "INVALID", "INVALID", "INVALID", "INVALID")))
			.andExpect(jsonPath("$.results[1].transactionId").value(unparseableAmount.get("transactionId")))
			.andExpect(jsonPath("$.results[1].errors[0]").value("amount: has an invalid value"))
			.andExpect(jsonPath("$.results[2].errors")
				.value(contains("accountNumber: must not be blank", "customerId: must not be blank")))
			.andExpect(jsonPath("$.results[3].errors[0]").value("currency: must be an ISO 4217 currency code"))
			.andExpect(jsonPath("$.results[4].errors[0]").value("amount: must have at most 2 decimal places for ZAR"));
		assertThat(storedCount()).isEqualTo(1);
	}

	@Test
	void reportsItemsThatCannotBeIdentified() throws Exception {
		String body = """
				{"transactions": [{"transactionId": "not-a-uuid"}, 42, null]}
				""";
		this.mvc.perform(post("/api/v1/transactions/batch").contentType(MediaType.APPLICATION_JSON).content(body))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.results[*].index").value(contains(0, 1, 2)))
			.andExpect(jsonPath("$.results[*].outcome").value(contains("INVALID", "INVALID", "INVALID")))
			.andExpect(jsonPath("$.results[0].transactionId").value("not-a-uuid"))
			.andExpect(jsonPath("$.results[0].errors[0]").value("transactionId: has an invalid value"))
			.andExpect(jsonPath("$.results[1].errors[0]").value("transaction must be a JSON object"));
	}

	@Test
	void reversalRequiresTheTransactionItReverses() throws Exception {
		Map<String, Object> reversal = with(with(transaction(), "transactionType", "REVERSAL"), "direction", "CREDIT");

		ingest(reversal).andExpect(jsonPath("$.results[0].outcome").value("INVALID"))
			.andExpect(
					jsonPath("$.results[0].errors").value(hasItem("relatedTransactionId: is required for a REVERSAL")));
	}

	@Test
	void rejectsAnEmptyBatch() throws Exception {
		ingest().andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.detail").value("transactions must contain at least one transaction"));
	}

	@Test
	void rejectsABatchOverTheSizeLimitWithoutStoringAnything() throws Exception {
		Map<?, ?>[] batch = new Map<?, ?>[6];
		Arrays.setAll(batch, (i) -> transaction());

		ingest(batch).andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.detail").value("transactions must not contain more than 5 transactions"));
		assertThat(storedCount()).isZero();
	}

	private ResultActions ingest(final Map<?, ?>... transactions) throws Exception {
		String body = this.jsonMapper.writeValueAsString(Map.of("transactions", List.of(transactions)));
		return this.mvc
			.perform(post("/api/v1/transactions/batch").contentType(MediaType.APPLICATION_JSON).content(body));
	}

	private Map<String, Object> transaction() {
		Map<String, Object> transaction = new HashMap<>();
		transaction.put("transactionId", UUID.randomUUID().toString());
		transaction.put("sourceSystem", "CARD_SWITCH");
		transaction.put("sourceReference", "CS%012d".formatted(++this.sourceReference));
		transaction.put("customerId", "CUST00000231");
		transaction.put("accountNumber", "1000002300");
		transaction.put("accountType", "CHEQUE");
		transaction.put("transactionType", "CARD_PURCHASE");
		transaction.put("direction", "DEBIT");
		transaction.put("amount", "622.45");
		transaction.put("currency", "ZAR");
		transaction.put("transactionTimestamp", "2026-10-01T12:15:50.226+02:00");
		transaction.put("channel", "POS");
		transaction.put("merchantName", "Kwela Supermarket");
		transaction.put("merchantCategoryCode", "5411");
		transaction.put("merchantCity", "Durban");
		transaction.put("description", "KWELA SUPERMARKET DURBAN");
		return transaction;
	}

	private static Map<String, Object> with(final Map<String, Object> transaction, final String field,
			final Object value) {
		transaction.put(field, value);
		return transaction;
	}

	private int storedCount() {
		return this.jdbc.sql("SELECT count(*) FROM transactions").query(Integer.class).single();
	}

}
