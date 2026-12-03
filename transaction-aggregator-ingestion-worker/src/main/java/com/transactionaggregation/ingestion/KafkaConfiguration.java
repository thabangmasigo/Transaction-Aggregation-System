package com.transactionaggregation.ingestion;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.RetryListener;
import org.springframework.util.backoff.ExponentialBackOff;

@Configuration(proxyBeanMethods = false)
class KafkaConfiguration {

	/**
	 * Retries a failed poll with exponential backoff (1s doubling, capped at 30s) and
	 * never gives up: a failure that reaches here means the API or Kafka is unavailable,
	 * and skipping the events would lose transactions. The consumer stays paused on that
	 * partition meanwhile, and consumer lag shows the backlog.
	 */
	@Bean
	DefaultErrorHandler kafkaErrorHandler(final WorkerMetrics metrics) {
		ExponentialBackOff backOff = new ExponentialBackOff(1_000, 2);
		backOff.setMaxInterval(30_000);
		DefaultErrorHandler errorHandler = new DefaultErrorHandler(backOff);
		errorHandler.setRetryListeners(new RetryListener() {

			@Override
			public void failedDelivery(final ConsumerRecord<?, ?> record, final Exception ex,
					final int deliveryAttempt) {
				metrics.retrying();
			}

			@Override
			public void failedDelivery(final ConsumerRecords<?, ?> records, final Exception ex,
					final int deliveryAttempt) {
				metrics.retrying();
			}

		});
		return errorHandler;
	}

}
