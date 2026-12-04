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

	private static FileProperties.Leadership leadership(final Duration lease, final Duration renewInterval) {
		return new FileProperties.Leadership(lease, renewInterval);
	}

}
