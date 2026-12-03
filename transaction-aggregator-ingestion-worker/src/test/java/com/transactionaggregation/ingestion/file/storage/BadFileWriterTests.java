package com.transactionaggregation.ingestion.file.storage;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class BadFileWriterTests {

	private static final List<String> COLUMNS = List.of("transaction_id", "amount", "description");

	@Test
	void writesCsvInTheInputsLayoutWithWhyEachRecordFailed() {
		String csv = write(FileFormat.CSV,
				bad(2, "INVALID", List.of("amount: must be greater than 0", "currency: bad"),
						"{\"transaction_id\":\"t2\",\"amount\":\"-1.00\",\"description\":\"A, B\"}"),
				bad(5, "UNREADABLE", List.of("record has 2 fields, the header has 3"), "[\"t5\",\"9.99\"]"));

		assertThat(csv).isEqualTo("""
				transaction_id,amount,description,bad_record_number,bad_reason,bad_errors\r
				t2,-1.00,"A, B",2,INVALID,amount: must be greater than 0; currency: bad\r
				t5,9.99,,5,UNREADABLE,"record has 2 fields, the header has 3"\r
				""");
	}

	@Test
	void keepsValuesThatDoNotFitTheColumnsInTheErrors() {
		String csv = write(FileFormat.CSV,
				bad(1, "UNREADABLE", List.of("record has 4 fields, the header has 3"), "[\"a\",\"b\",\"c\",\"d\"]"));

		assertThat(csv).contains(
				"a,b,c,1,UNREADABLE,\"record has 4 fields, the header has 3; original values: [\"\"a\"\",\"\"b\"\",\"\"c\"\",\"\"d\"\"]\"");
	}

	@Test
	void writesJsonLinesWithTheOriginalRecord() {
		String jsonl = write(FileFormat.JSONL,
				bad(1, "CONFLICT", List.of("transactionId: already stored with different content"),
						"{\"transaction_id\": \"t1\", \"amount\": \"10.00\"}"),
				bad(3, "UNREADABLE", List.of("record is not valid JSON"), "not json"));

		assertThat(jsonl).isEqualTo(
				"""
						{"record_number":1,"reason":"CONFLICT","errors":["transactionId: already stored with different content"],"record":{"transaction_id":"t1","amount":"10.00"}}
						{"record_number":3,"reason":"UNREADABLE","errors":["record is not valid JSON"],"record":"not json"}
						""");
	}

	private static String write(final FileFormat format, final BadRecord... records) {
		return new String(BadFileWriter.write(format, COLUMNS, List.of(records)), StandardCharsets.UTF_8);
	}

	private static BadRecord bad(final long recordNumber, final String reason, final List<String> errors,
			final String payload) {
		return new BadRecord(recordNumber, reason, errors, payload);
	}

}
