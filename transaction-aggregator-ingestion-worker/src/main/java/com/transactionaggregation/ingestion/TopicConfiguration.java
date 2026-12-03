package com.transactionaggregation.ingestion;

import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.config.TopicConfig;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaAdmin;

/**
 * The transaction aggregation system owns its topics, and this is their definition.
 * Spring Boot's {@link KafkaAdmin} applies it on startup, before the listener starts:
 * <ul>
 * <li>creates a topic that doesn't exist</li>
 * <li>adds partitions when the definition has more (it never removes any)</li>
 * <li>updates changed settings such as retention
 * ({@code spring.kafka.admin.modify-topic-configs})</li>
 * </ul>
 * Startup fails if this can't be done ({@code spring.kafka.admin.fail-fast}), so the
 * worker never runs against topics that don't match. The replication factor of an
 * existing topic is never changed.
 */
@Configuration(proxyBeanMethods = false)
class TopicConfiguration {

	@Bean
	KafkaAdmin.NewTopics ownedTopics(final WorkerProperties properties) {
		WorkerProperties.Topics topics = properties.topics();
		return new KafkaAdmin.NewTopics(topic(topics.transactionEvents()), topic(topics.badTransactions()),
				topic(topics.fileEvents()), compacted(topics.fileOutcomes()));
	}

	private static NewTopic topic(final WorkerProperties.Topic topic) {
		return builder(topic).config(TopicConfig.RETENTION_MS_CONFIG, Long.toString(topic.retention().toMillis()))
			.config(TopicConfig.CLEANUP_POLICY_CONFIG, TopicConfig.CLEANUP_POLICY_DELETE)
			.build();
	}

	/**
	 * Keeps the latest event per key; {@code retention} is how long a deleted key's
	 * tombstone stays.
	 */
	private static NewTopic compacted(final WorkerProperties.Topic topic) {
		return builder(topic)
			.config(TopicConfig.DELETE_RETENTION_MS_CONFIG, Long.toString(topic.retention().toMillis()))
			.config(TopicConfig.CLEANUP_POLICY_CONFIG, TopicConfig.CLEANUP_POLICY_COMPACT)
			.build();
	}

	private static TopicBuilder builder(final WorkerProperties.Topic topic) {
		return TopicBuilder.name(topic.name())
			.partitions(topic.partitions())
			.replicas(topic.replicas())
			.config(TopicConfig.MIN_IN_SYNC_REPLICAS_CONFIG, Integer.toString(topic.minInSyncReplicas()));
	}

}
