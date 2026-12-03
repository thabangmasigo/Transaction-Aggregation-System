package com.transactionaggregation.ingestion.file;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Deletes the failed records of files that finished longer ago than the retention
 * ({@code bad-record-retention}). Until then they can be queried in the database; after,
 * the file's bad-transactions file is their only copy. A file in progress is never
 * purged. Each file is deleted in its own transaction, so a large backlog never becomes
 * one huge delete.
 */
@Component
class BadRecordPurge {

	private static final Logger logger = LoggerFactory.getLogger(BadRecordPurge.class);

	private final FileTracking files;

	private final FileMetrics metrics;

	private final Duration retention;

	BadRecordPurge(final FileTracking files, final FileMetrics metrics, final FileProperties properties) {
		this.files = files;
		this.metrics = metrics;
		this.retention = properties.badRecordRetention();
	}

	@Scheduled(fixedDelayString = "${transaction-aggregator.files.bad-record-purge-interval}")
	void purge() {
		List<String> expired = this.files.filesWithBadRecordsFinishedBefore(Instant.now().minus(this.retention));
		long purged = 0;
		for (String fileId : expired) {
			purged += this.files.purgeBadRecords(fileId);
		}
		if (purged > 0) {
			this.metrics.purged(purged);
			logger.info("Deleted {} failed records of {} files finished over {} ago", purged, expired.size(),
					this.retention);
		}
	}

}
