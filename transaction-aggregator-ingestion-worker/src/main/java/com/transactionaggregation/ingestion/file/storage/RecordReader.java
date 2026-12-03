package com.transactionaggregation.ingestion.file.storage;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PushbackReader;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Streams an input file record by record, so a file of any size is read in constant
 * memory. Each record becomes the value of a transaction event, unchanged: a CSV row
 * becomes a JSON object of its header's fields with every value as text, a JSON Lines
 * line is passed on as written. Records are numbered from 1 (data rows for CSV, lines for
 * JSON Lines, so a number points straight at the record in the file). A record that can't
 * be turned into an event is reported as {@link Unparsed} and reading goes on; a file
 * that can't be read at all throws {@link FileUnavailableException}.
 */
public final class RecordReader {

	private static final JsonMapper JSON = JsonMapper.builder().build();

	private static final String KEY_FIELD = "customer_id";

	private RecordReader() {
	}

	/**
	 * Reads every record of the file, passing each to the sink as it's read.
	 * @return the CSV header's column names, in order; empty for JSON Lines
	 */
	public static List<String> read(final InputStream input, final FileFormat format, final Consumer<Record> sink) {
		Reader reader = withoutByteOrderMark(new InputStreamReader(input, StandardCharsets.UTF_8));
		// Whatever the sink throws (e.g. to stop reading) goes to the caller as it is,
		// not as an unreadable file.
		Consumer<Record> guarded = (record) -> {
			try {
				sink.accept(record);
			}
			catch (RuntimeException ex) {
				throw new SinkFailure(ex);
			}
		};
		try {
			return switch (format) {
				case CSV -> readCsv(reader, guarded);
				case JSONL -> readJsonLines(reader, guarded);
			};
		}
		catch (SinkFailure ex) {
			throw (RuntimeException) ex.getCause();
		}
	}

	private static List<String> readCsv(final Reader reader, final Consumer<Record> sink) {
		CSVFormat csv = CSVFormat.DEFAULT.builder().setHeader().setSkipHeaderRecord(true).build();
		long number = 0;
		try (CSVParser parser = CSVParser.parse(reader, csv)) {
			List<String> columns = List.copyOf(parser.getHeaderNames());
			for (CSVRecord row : parser) {
				number++;
				if (row.size() != columns.size()) {
					// Can't tell which value belongs to which field; pass the values on
					// as they are.
					sink.accept(new Unparsed(number,
							List.of("record has " + row.size() + " fields, the header has " + columns.size()),
							JSON.writeValueAsString(row.toList())));
					continue;
				}
				Map<String, String> fields = new LinkedHashMap<>();
				for (int i = 0; i < columns.size(); i++) {
					fields.put(columns.get(i), row.get(i));
				}
				sink.accept(new Parsed(number, blankToNull(fields.get(KEY_FIELD)), JSON.writeValueAsString(fields)));
			}
			return columns;
		}
		catch (SinkFailure ex) {
			throw ex;
		}
		catch (IOException | UncheckedIOException | IllegalArgumentException | IllegalStateException ex) {
			throw new FileUnavailableException(
					"CSV can't be read" + ((number > 0) ? " after record " + number : "") + ": " + ex.getMessage(), ex);
		}
	}

	private static List<String> readJsonLines(final Reader reader, final Consumer<Record> sink) {
		long number = 0;
		try (BufferedReader lines = new BufferedReader(reader)) {
			String line;
			while ((line = lines.readLine()) != null) {
				number++;
				String record = line.strip();
				if (record.isEmpty()) {
					continue;
				}
				JsonNode node;
				try {
					node = JSON.readTree(record);
				}
				catch (JacksonException ex) {
					sink.accept(new Unparsed(number, List.of("record is not valid JSON"), record));
					continue;
				}
				if (!node.isObject()) {
					sink.accept(new Unparsed(number, List.of("record is not a JSON object"), record));
					continue;
				}
				JsonNode key = node.get(KEY_FIELD);
				sink.accept(new Parsed(number, (key != null && key.isString()) ? blankToNull(key.stringValue()) : null,
						record));
			}
			return List.of();
		}
		catch (IOException | UncheckedIOException ex) {
			throw new FileUnavailableException("File can't be read after line " + number + ": " + ex.getMessage(), ex);
		}
	}

	private static Reader withoutByteOrderMark(final Reader reader) {
		PushbackReader pushback = new PushbackReader(reader, 1);
		try {
			int first = pushback.read();
			if (first != -1 && first != '﻿') {
				pushback.unread(first);
			}
			return pushback;
		}
		catch (IOException ex) {
			throw new FileUnavailableException("File can't be read: " + ex.getMessage(), ex);
		}
	}

	private static String blankToNull(final String value) {
		return (value == null || value.isBlank()) ? null : value.strip();
	}

	private static final class SinkFailure extends RuntimeException {

		SinkFailure(final RuntimeException cause) {
			super(cause);
		}

	}

	public sealed interface Record permits Parsed, Unparsed {

		long number();

	}

	/**
	 * A record turned into a transaction event value.
	 *
	 * @param key the event key ({@code customer_id}), so a customer's records keep their
	 * order; {@code null} if absent
	 * @param value the event value
	 */
	public record Parsed(long number, String key, String value) implements Record {

	}

	/**
	 * A record that can't be turned into a transaction event value.
	 *
	 * @param payload the record as close to the original as can be represented, for the
	 * bad-transactions file
	 */
	public record Unparsed(long number, List<String> errors, String payload) implements Record {

		public Unparsed {
			errors = List.copyOf(new ArrayList<>(errors));
		}

	}

}
