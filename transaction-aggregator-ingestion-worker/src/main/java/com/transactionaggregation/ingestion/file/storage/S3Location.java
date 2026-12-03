package com.transactionaggregation.ingestion.file.storage;

import jakarta.validation.constraints.NotNull;

/** An object in S3, written {@code s3://bucket/key}. */
public record S3Location(String bucket, String key) {

	public S3Location {
		if (bucket == null || bucket.isBlank() || key == null || key.isBlank()) {
			throw new IllegalArgumentException("bucket and key are required");
		}
	}

	public static S3Location parse(String location) {
		if (location == null || !location.startsWith("s3://")) {
			throw new IllegalArgumentException("must be an s3://bucket/key location");
		}
		String path = location.substring("s3://".length());
		int slash = path.indexOf('/');
		if (slash <= 0 || slash == path.length() - 1) {
			throw new IllegalArgumentException("must be an s3://bucket/key location");
		}
		return new S3Location(path.substring(0, slash), path.substring(slash + 1));
	}

	/** The last part of the key. */
	public String name() {
		return this.key.substring(this.key.lastIndexOf('/') + 1);
	}

	@Override
	public String toString() {
		return "s3://" + this.bucket + "/" + this.key;
	}

}
