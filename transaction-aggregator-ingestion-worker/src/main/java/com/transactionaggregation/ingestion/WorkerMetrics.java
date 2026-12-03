package com.transactionaggregation.ingestion;

import java.time.Instant;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.stereotype.Component;

/**
 * The worker's own metrics, next to the Kafka client and listener metrics Spring adds:
 * <ul>
 * <li>{@code ingestion_events_total{outcome}}: events by what became of them.
 * {@code created} and {@code duplicate} are stored; the rest went to the bad-transactions
 * topic. Counted only once a poll is fully done, so a poll that is retried is counted
 * once.</li>
 * <li>{@code ingestion_retries_total}: failed attempts at a poll (API or Kafka
 * unavailable) that will be retried.</li>
 * <li>{@code ingestion_last_success_seconds}: when a poll last completed, as a Unix time.
 * With lag above zero, a value that stops moving means the worker is stuck.</li>
 * </ul>
 */
@Component
public class WorkerMetrics {

	public enum Outcome {

		CREATED, DUPLICATE, UNREADABLE, INVALID, CONFLICT, REJECTED

	}

	private final Map<Outcome, Counter> outcomes = new EnumMap<>(Outcome.class);

	private final Counter retries;

	private final AtomicLong lastSuccess = new AtomicLong();

	WorkerMetrics(final MeterRegistry registry) {
		for (Outcome outcome : Outcome.values()) {
			this.outcomes.put(outcome,
					Counter.builder("ingestion.events")
						.description("Transaction events processed, by outcome")
						.tag("outcome", outcome.name().toLowerCase(Locale.ROOT))
						.register(registry));
		}
		this.retries = Counter.builder("ingestion.retries")
			.description("Failed attempts at processing a poll that will be retried")
			.register(registry);
		Gauge.builder("ingestion.last.success", this.lastSuccess, AtomicLong::get)
			.description("Unix time at which a poll was last processed completely")
			.baseUnit("seconds")
			.register(registry);
	}

	void processed(final Map<Outcome, Integer> counts) {
		counts.forEach((outcome, count) -> this.outcomes.get(outcome).increment(count));
		this.lastSuccess.set(Instant.now().getEpochSecond());
	}

	void retrying() {
		this.retries.increment();
	}

}
