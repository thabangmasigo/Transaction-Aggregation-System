package com.transactionaggregation.ingestion.file.storage;

import java.util.Locale;

public enum FileFormat {

	/** Comma-separated with a header row naming the source's fields. */
	CSV("csv", "text/csv"),
	/** One JSON object per line. */
	JSONL("jsonl", "application/jsonl");

	private final String extension;

	private final String contentType;

	FileFormat(final String extension, final String contentType) {
		this.extension = extension;
		this.contentType = contentType;
	}

	public String extension() {
		return this.extension;
	}

	public String contentType() {
		return this.contentType;
	}

	/**
	 * The format named, or else the one the file name's extension implies.
	 * @throws IllegalArgumentException when neither gives a supported format
	 */
	public static FileFormat of(final String name, final String fileName) {
		if (name != null && !name.isBlank()) {
			try {
				return valueOf(name.strip().toUpperCase(Locale.ROOT));
			}
			catch (IllegalArgumentException ex) {
				throw new IllegalArgumentException("format must be CSV or JSONL");
			}
		}
		String lower = (fileName != null) ? fileName.toLowerCase(Locale.ROOT) : "";
		if (lower.endsWith(".csv")) {
			return CSV;
		}
		if (lower.endsWith(".jsonl") || lower.endsWith(".ndjson")) {
			return JSONL;
		}
		throw new IllegalArgumentException("format must be given, or the file name must end in .csv or .jsonl");
	}

}
