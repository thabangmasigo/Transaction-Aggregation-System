package com.transactionaggregation.ingestion.source;

import com.transactionaggregation.ingestion.api.CanonicalTransaction;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SourceTransactionMapperTests {

	private final SourceTransactionMapper mapper = new SourceTransactionMapper();

	@Test
	void mapsSourceFieldsToTheCanonicalFormat() {
		String event = """
				{"transaction_id":"e0bd202c-54e1-4f3a-bba4-1ae0adf8f767","source_system":"CARD_SWITCH",
				 "source_reference":"CS000000000078","customer_id":"CUST00000231","account_number":"1000002300",
				 "account_type":"CHEQUE","transaction_type":"CARD_PURCHASE","direction":"DEBIT","amount":"622.45",
				 "currency":"ZAR","transaction_timestamp":"2026-10-01T00:15:50.226+02:00","channel":"POS",
				 "merchant_name":"Kwela Supermarket","merchant_category_code":"5411","merchant_city":"Durban",
				 "description":"KWELA SUPERMARKET DURBAN","related_transaction_id":""}""";

		assertThat(this.mapper.map(event)).isEqualTo(new SourceTransactionMapper.Mapped(new CanonicalTransaction(
				"e0bd202c-54e1-4f3a-bba4-1ae0adf8f767", "CARD_SWITCH", "CS000000000078", "CUST00000231", "1000002300",
				"CHEQUE", "CARD_PURCHASE", "DEBIT", "622.45", "ZAR", "2026-10-01T00:15:50.226+02:00", "POS",
				"Kwela Supermarket", "5411", "Durban", "KWELA SUPERMARKET DURBAN", null)));
	}

	@Test
	void trimsTextAndTreatsBlankAsMissing() {
		CanonicalTransaction transaction = mapped("""
				{"customer_id":"  CUST1  ","account_number":"   ","merchant_name":null}""");

		assertThat(transaction.customerId()).isEqualTo("CUST1");
		assertThat(transaction.accountNumber()).isNull();
		assertThat(transaction.merchantName()).isNull();
		assertThat(transaction.transactionId()).isNull();
	}

	@Test
	void keepsNumbersExactlyAsWritten() {
		assertThat(mapped("{\"amount\": 0.1}").amount()).isEqualTo("0.1");
		assertThat(mapped("{\"amount\": 12345678901234.5678}").amount()).isEqualTo("12345678901234.5678");
		assertThat(mapped("{\"merchant_category_code\": 5411}").merchantCategoryCode()).isEqualTo("5411");
	}

	@Test
	void leavesValidationToTheApi() {
		assertThat(mapped("{\"amount\":\"-12.50\",\"currency\":\"ZZZ\"}").amount()).isEqualTo("-12.50");
	}

	@Test
	void reportsEventsThatAreNotATransaction() {
		assertThat(this.mapper.map("not json")).isEqualTo(unreadable("event is not valid JSON"));
		assertThat(this.mapper.map("[1, 2]")).isEqualTo(unreadable("event must be a JSON object"));
		assertThat(this.mapper.map(null)).isEqualTo(unreadable("event has no value"));
		assertThat(this.mapper.map("{\"amount\":{\"value\":\"1.00\"}}"))
			.isEqualTo(unreadable("amount: must be text or a number"));
	}

	private CanonicalTransaction mapped(final String event) {
		SourceTransactionMapper.Result result = this.mapper.map(event);
		assertThat(result).isInstanceOf(SourceTransactionMapper.Mapped.class);
		return ((SourceTransactionMapper.Mapped) result).transaction();
	}

	private static SourceTransactionMapper.Unreadable unreadable(final String error) {
		return new SourceTransactionMapper.Unreadable(java.util.List.of(error));
	}

}
