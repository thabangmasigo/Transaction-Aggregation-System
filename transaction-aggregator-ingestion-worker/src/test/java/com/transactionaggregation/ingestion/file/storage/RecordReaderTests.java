package com.transactionaggregation.ingestion.file.storage;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

class RecordReaderTests {

	private final List<RecordReader.Record> records = new ArrayList<>();

	@Test
	void turnsCsvRowsIntoJsonObjectsOfTheHeaderFields() {
		List<String> columns = read(FileFormat.CSV, """
				transaction_id,customer_id,amount,merchant_name,description
				t1,CUST1,10.00,,"KWELA, DURBAN"
				t2,CUST2,5.50,Shop,"says ""hi"" twice"
				""");

		assertThat(columns).containsExactly("transaction_id", "customer_id", "amount", "merchant_name", "description");
		assertThat(this.records).containsExactly(new RecordReader.Parsed(1, "CUST1",
				"{\"transaction_id\":\"t1\",\"customer_id\":\"CUST1\",\"amount\":\"10.00\",\"merchant_name\":\"\",\"description\":\"KWELA, DURBAN\"}"),
				new RecordReader.Parsed(2, "CUST2",
						"{\"transaction_id\":\"t2\",\"customer_id\":\"CUST2\",\"amount\":\"5.50\",\"merchant_name\":\"Shop\",\"description\":\"says \\\"hi\\\" twice\"}"));
	}

	@Test
	void reportsARowWithTheWrongNumberOfFieldsAndCarriesOn() {
		read(FileFormat.CSV, """
				transaction_id,customer_id,amount
				t1,CUST1
				t2,CUST2,1.00
				""");

		assertThat(this.records).containsExactly(
				new RecordReader.Unparsed(1, List.of("record has 2 fields, the header has 3"), "[\"t1\",\"CUST1\"]"),
				new RecordReader.Parsed(2, "CUST2",
						"{\"transaction_id\":\"t2\",\"customer_id\":\"CUST2\",\"amount\":\"1.00\"}"));
	}

	@Test
	void ignoresAByteOrderMarkAndHasNoKeyWithoutACustomer() {
		read(FileFormat.CSV, "﻿transaction_id,customer_id\nt1,  \n");

		assertThat(this.records)
			.containsExactly(new RecordReader.Parsed(1, null, "{\"transaction_id\":\"t1\",\"customer_id\":\"  \"}"));
	}

	@Test
	void failsTheFileWhenCsvCanNotBeReadFurther() {
		assertThatExceptionOfType(FileUnavailableException.class)
			.isThrownBy(() -> read(FileFormat.CSV, "a,b\n1,2\n\"unterminated,3\n"))
			.withMessageStartingWith("CSV can't be read after record 1");
	}

	@Test
	void passesJsonLinesOnAsWrittenNumberedByLine() {
		List<String> columns = read(FileFormat.JSONL, """
				{"transaction_id": "t1", "customer_id": "CUST1", "amount": "10.00"}

				not json
				[1, 2]
				{"transaction_id": "t5"}
				""");

		assertThat(columns).isEmpty();
		assertThat(this.records).containsExactly(
				new RecordReader.Parsed(1, "CUST1",
						"{\"transaction_id\": \"t1\", \"customer_id\": \"CUST1\", \"amount\": \"10.00\"}"),
				new RecordReader.Unparsed(3, List.of("record is not valid JSON"), "not json"),
				new RecordReader.Unparsed(4, List.of("record is not a JSON object"), "[1, 2]"),
				new RecordReader.Parsed(5, null, "{\"transaction_id\": \"t5\"}"));
	}

	@Test
	void readsAnEmptyFile() {
		assertThat(read(FileFormat.CSV, "")).isEmpty();
		assertThat(read(FileFormat.JSONL, "")).isEmpty();
		assertThat(this.records).isEmpty();
	}

	private List<String> read(final FileFormat format, final String content) {
		return RecordReader.read(new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)), format,
				this.records::add);
	}

}
