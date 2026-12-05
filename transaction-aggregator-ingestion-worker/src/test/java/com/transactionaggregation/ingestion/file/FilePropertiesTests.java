package com.transactionaggregation.ingestion.file;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class FilePropertiesTests {

	@Test
	void leadershipMustBeRenewedWithinTheLease() {
		assertThat(leadership(Duration.ofSeconds(30), Duration.ofSeconds(10)).isRenewIntervalShorterThanLease())
			.isTrue();
		assertThat(leadership(Duration.ofSeconds(30), Duration.ofSeconds(30)).isRenewIntervalShorterThanLease())
			.isFalse();
		assertThat(leadership(Duration.ofSeconds(10), Duration.ofSeconds(30)).isRenewIntervalShorterThanLease())
			.isFalse();
	}

	@Test
	void usesS3CredentialsOnlyWhenBothAreGiven() {
		assertThat(s3("key", "secret").hasCredentials()).isTrue();
		assertThat(s3("key", null).hasCredentials()).isFalse();
		assertThat(s3(null, "secret").hasCredentials()).isFalse();
		assertThat(s3(" ", "secret").hasCredentials()).isFalse();
	}

	@Test
	void neverShowsTheS3SecretInText() {
		assertThat(s3("key", "top-secret-value"))
			.hasToString("S3[region=af-south-1, endpoint=null, pathStyleAccess=false, credentials=given]");
		assertThat(s3(null, null).toString()).contains("credentials=default chain");
	}

	private static FileProperties.S3 s3(final String accessKeyId, final String secretAccessKey) {
		return new FileProperties.S3("af-south-1", null, false, accessKeyId, secretAccessKey);
	}

	private static FileProperties.Leadership leadership(final Duration lease, final Duration renewInterval) {
		return new FileProperties.Leadership(lease, renewInterval);
	}

}
