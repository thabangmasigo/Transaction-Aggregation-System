package com.transactionaggregation.ingestion.file.storage;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVPrinter;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Writes the transactions of one input file that couldn't be stored, in the input's own
 * format and column order, so the file can be corrected and sent again. Each record keeps
 * its original values and gains why it failed:
 * <ul>
 * <li>CSV: the input's columns, then {@code bad_record_number}, {@code bad_reason} and
 * {@code bad_errors} (errors separated by {@code "; "}).</li>
 * <li>JSON Lines: {@code {"record_number": 12, "reason": "INVALID", "errors": [...],
 * "record": {original}}}.</li>
 * </ul>
 */
public final class BadFileWriter {

	public static final List<String> CSV_COLUMNS = List.of("bad_record_number", "bad_reason", "bad_errors");

	private static final JsonMapper JSON = JsonMapper.builder().build();

	private BadFileWriter() {
	}

	/**
	 * Writes the bad-transactions file's content.
	 * @param records in record number order, one per record
	 */
	public static byte[] write(final FileFormat format, final List<String> columns, final List<BadRecord> records) {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (Writer writer = new OutputStreamWriter(bytes, StandardCharsets.UTF_8)) {
			switch (format) {
				case CSV -> writeCsv(writer, columns, records);
				case JSONL -> writeJsonLines(writer, records);
			}
		}
		catch (IOException ex) {
			throw new UncheckedIOException(ex);
		}
		return bytes.toByteArray();
	}

	private static void writeCsv(final Writer writer, final List<String> columns, final List<BadRecord> records)
			throws IOException {
		List<String> header = new ArrayList<>(columns);
		header.addAll(CSV_COLUMNS);
		CSVFormat csv = CSVFormat.DEFAULT.builder().setHeader(header.toArray(String[]::new)).build();
		try (CSVPrinter printer = new CSVPrinter(writer, csv)) {
			for (BadRecord bad : records) {
				List<String> errors = new ArrayList<>(bad.errors());
				List<String> row = values(columns, bad.payload(), errors);
				row.add(Long.toString(bad.recordNumber()));
				row.add(bad.reason());
				row.add(String.join("; ", errors));
				printer.printRecord(row);
			}
		}
	}

	/**
	 * The record's values in column order; anything that doesn't fit the columns is added
	 * to the errors.
	 */
	private static List<String> values(final List<String> columns, final String payload, final List<String> errors) {
		List<String> row = new ArrayList<>(columns.size());
		JsonNode node = parse(payload);
		if (node != null && node.isObject()) {
			columns.forEach((column) -> row.add(text(node.get(column))));
		}
		else if (node != null && node.isArray()) {
			for (int i = 0; i < columns.size(); i++) {
				row.add((i < node.size()) ? text(node.get(i)) : "");
			}
			if (node.size() > columns.size()) {
				errors.add("original values: " + payload);
			}
		}
		else {
			columns.forEach((column) -> row.add(""));
			errors.add("original record: " + payload);
		}
		return row;
	}

	private static void writeJsonLines(final Writer writer, final List<BadRecord> records) throws IOException {
		for (BadRecord bad : records) {
			Map<String, Object> line = new LinkedHashMap<>();
			line.put("record_number", bad.recordNumber());
			line.put("reason", bad.reason());
			line.put("errors", bad.errors());
			JsonNode record = parse(bad.payload());
			line.put("record", (record != null) ? record : bad.payload());
			writer.write(JSON.writeValueAsString(line));
			writer.write('\n');
		}
	}

	private static JsonNode parse(final String payload) {
		if (payload == null) {
			return null;
		}
		try {
			return JSON.readTree(payload);
		}
		catch (JacksonException ex) {
			return null;
		}
	}

	private static String text(final JsonNode value) {
		if (value == null || value.isNull()) {
			return "";
		}
		return value.isString() ? value.stringValue() : value.toString();
	}

}
