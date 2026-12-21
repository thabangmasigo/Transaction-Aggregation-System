package com.transactionaggregation.ingestion.file;

import java.net.URI;
import java.time.Duration;

import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Settings of file ingestion (the topics are with the worker's other topics).
 *
 * @param instanceId identifies this worker instance in leader election; empty for the
 * host name plus a random suffix
 * @param consumerGroup consumer group of the file events listener (the transaction events
 * listener has its own)
 * @param pollInterval how often the queue is checked for the next file
 * @param outboxRelayInterval how often pending file outcome events are sent
 * @param maxAttempts attempts at a file without progress (S3 or the API unavailable)
 * before it's failed
 * @param retryInitialDelay delay before the second attempt, doubling for each one after
 * @param badRecordRetention how long a finished file's failed records stay in the
 * database (they're always in its bad-transactions file)
 * @param badRecordPurgeInterval how often failed records past their retention are deleted
 * @param uploads where files uploaded through the file API are stored
 */
@Validated
@ConfigurationProperties("transaction-aggregator.files")
public record FileProperties(String instanceId, @NotBlank String consumerGroup, @NotNull Duration pollInterval,
		@NotNull Duration outboxRelayInterval, @Min(1) int maxAttempts, @NotNull Duration retryInitialDelay,
		@NotNull Duration retryMaxDelay, @NotNull Duration badRecordRetention, @NotNull Duration badRecordPurgeInterval,
		@Valid @NotNull Leadership leadership, @Valid @NotNull BadFiles badFiles, @Valid @NotNull S3 s3,
		@Valid @NotNull Uploads uploads) {

	/**
	 * Leader election for file processing (see {@code FileLeadership}).
	 *
	 * @param leaseDuration how long leadership lasts without renewal; a leader that
	 * doesn't renew in time loses it to the next instance that tries
	 * @param renewInterval how often every instance renews (the leader) or tries to take
	 * (the others) leadership; well under the lease, so a slow renewal doesn't cost it
	 */
	public record Leadership(@NotNull Duration leaseDuration, @NotNull Duration renewInterval) {

		@AssertTrue(message = "must be shorter than the lease duration")
		public boolean isRenewIntervalShorterThanLease() {
			return this.renewInterval == null || this.leaseDuration == null
					|| this.renewInterval.compareTo(this.leaseDuration) < 0;
		}

	}

	/**
	 * Where bad-transactions files go:
	 * {@code s3://<bucket or the input file's bucket>/<prefix><file id>/<name>}.
	 *
	 * @param bucket empty to write next to the input file, in its bucket
	 */
	public record BadFiles(String bucket,
			@NotNull @Pattern(regexp = "|.*/", message = "must be empty or end with /") String prefix) {

	}

	/**
	 * How to reach S3.
	 *
	 * @param endpoint empty for AWS itself; set for an S3-compatible store such as the
	 * local emulator
	 * @param pathStyleAccess {@code true} for most S3-compatible stores, which don't
	 * support bucket host names
	 * @param accessKeyId with {@code secretAccessKey}, the credentials to use; when
	 * either is missing, the AWS SDK's default chain (environment, profile, container or
	 * instance role) is used instead, which is preferable in AWS. Given as secrets, never
	 * in plain configuration.
	 * @param secretAccessKey see {@code accessKeyId}
	 */
	public record S3(@NotBlank String region, URI endpoint, @DefaultValue("false") boolean pathStyleAccess,
			String accessKeyId, String secretAccessKey) {

		/** Whether both credentials are given. */
		public boolean hasCredentials() {
			return this.accessKeyId != null && !this.accessKeyId.isBlank() && this.secretAccessKey != null
					&& !this.secretAccessKey.isBlank();
		}

		/** Keeps the secret out of logs and error messages. */
		@Override
		public String toString() {
			return "S3[region=" + this.region + ", endpoint=" + this.endpoint + ", pathStyleAccess="
					+ this.pathStyleAccess + ", credentials=" + (hasCredentials() ? "given" : "default chain") + "]";
		}

	}

	/**
	 * Where files uploaded through the file API are stored:
	 * {@code s3://<bucket>/<prefix><file id>/<name>}.
	 *
	 * @param bucket the bucket
	 * @param prefix empty, or ending with {@code /}
	 */
	public record Uploads(@NotBlank String bucket,
			@NotNull @Pattern(regexp = "|.*/", message = "must be empty or end with /") String prefix) {

	}

}
