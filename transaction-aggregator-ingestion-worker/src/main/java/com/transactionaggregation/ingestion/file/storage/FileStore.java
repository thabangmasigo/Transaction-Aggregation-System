package com.transactionaggregation.ingestion.file.storage;

import java.io.InputStream;
import java.util.Map;

/** Where input files are read from and bad-transactions files are written to. */
public interface FileStore {

	/**
	 * Opens a file for streaming; the caller closes it.
	 * @throws FileUnavailableException when the file doesn't exist or can't be accessed,
	 * which retrying won't fix
	 */
	InputStream open(S3Location location);

	/** Writes a file, replacing any with the same location. */
	void write(S3Location location, byte[] content, String contentType, Map<String, String> metadata);

}
