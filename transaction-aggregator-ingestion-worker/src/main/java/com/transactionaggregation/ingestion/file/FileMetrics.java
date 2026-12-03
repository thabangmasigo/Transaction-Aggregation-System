package com.transactionaggregation.ingestion.file;

import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.ToDoubleFunction;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * <ul>
 * <li>{@code files_processed_total{state}}: files reaching a state: {@code queued} when
 * received, then one of {@code completed}, {@code rejected}, {@code failed} or
 * {@code cancelled}; plus {@code skipped} for file events of files already known.</li>
 * <li>{@code file_bad_records_purged_total}: failed records deleted from the database
 * after their retention.</li>
 * <li>{@code file_records_total{outcome}}: records of files by outcome: {@code created},
 * {@code duplicate}, or {@code bad} (in the file's bad-transactions file).</li>
 * <li>{@code files_queued}, {@code files_processing}: files in each state now.</li>
 * <li>{@code files_queued_oldest_seconds}: how long the oldest queued file has waited to
 * start.</li>
 * <li>{@code file_processing_progress_age_seconds}: time since the file being processed
 * last made progress (a checkpoint, or starting); growing means it's retrying or
 * stuck.</li>
 * </ul>
 * The gauges come from the database, refreshed every few seconds rather than on every
 * scrape. Records sent again after a restart are counted again (as duplicates), so
 * {@code file_records_total} measures work done, not file contents.
 */
@Component
class FileMetrics {

	private static final Logger logger = LoggerFactory.getLogger(FileMetrics.class);

	private final Map<FileState, Counter> files = new EnumMap<>(FileState.class);

	private final Counter skipped;

	private final Counter created;

	private final Counter duplicate;

	private final Counter bad;

	private final Counter purged;

	private final ObjectProvider<FileTracking> repository;

	private final AtomicReference<FileTracking.Backlog> backlog = new AtomicReference<>(
			new FileTracking.Backlog(0, 0, null, null));

	FileMetrics(final MeterRegistry registry, final ObjectProvider<FileTracking> repository) {
		this.repository = repository;
		for (FileState state : FileState.values()) {
			if (state == FileState.QUEUED || state.isFinal()) {
				this.files.put(state, filesCounter(registry, state.name().toLowerCase(Locale.ROOT)));
			}
		}
		this.skipped = filesCounter(registry, "skipped");
		this.created = records(registry, "created");
		this.duplicate = records(registry, "duplicate");
		this.bad = records(registry, "bad");
		this.purged = Counter.builder("file.bad.records.purged")
			.description("Failed records deleted from the database after their retention")
			.register(registry);
		gauge(registry, "files.queued", "Files waiting for the file before them to finish", null,
				FileTracking.Backlog::queued);
		gauge(registry, "files.processing", "Files being processed", null, FileTracking.Backlog::processing);
		gauge(registry, "files.queued.oldest", "How long the oldest queued file has waited to start", "seconds",
				(b) -> age(b.oldestQueued()));
		gauge(registry, "file.processing.progress.age", "Time since the file being processed last made progress",
				"seconds", (b) -> age(b.lastProgress()));
	}

	private static Counter filesCounter(final MeterRegistry registry, final String state) {
		return Counter.builder("files.processed")
			.description("Files reaching a state")
			.tag("state", state)
			.register(registry);
	}

	private static Counter records(final MeterRegistry registry, final String outcome) {
		return Counter.builder("file.records")
			.description("Records of input files sent to the API, by outcome")
			.tag("outcome", outcome)
			.register(registry);
	}

	private void gauge(final MeterRegistry registry, final String name, final String description, final String unit,
			final ToDoubleFunction<FileTracking.Backlog> value) {
		Gauge.builder(name, this.backlog, (b) -> value.applyAsDouble(b.get()))
			.description(description)
			.baseUnit(unit)
			.register(registry);
	}

	private static double age(final Instant since) {
		return (since != null) ? Duration.between(since, Instant.now()).toSeconds() : 0;
	}

	@Scheduled(fixedDelay = 10_000)
	void refresh() {
		try {
			this.backlog.set(this.repository.getObject().backlog());
		}
		catch (RuntimeException ex) {
			logger.debug("Couldn't refresh file metrics: {}", ex.getMessage());
		}
	}

	void file(final FileState state) {
		Counter counter = this.files.get(state);
		if (counter != null) {
			counter.increment();
		}
	}

	void skipped() {
		this.skipped.increment();
	}

	void purged(final long records) {
		this.purged.increment(records);
	}

	void records(final long created, final long duplicate, final long bad) {
		this.created.increment(created);
		this.duplicate.increment(duplicate);
		this.bad.increment(bad);
	}

}
