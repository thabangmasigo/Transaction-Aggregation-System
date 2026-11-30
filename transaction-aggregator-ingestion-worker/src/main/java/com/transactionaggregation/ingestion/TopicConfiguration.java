package com.transactionaggregation.ingestion;

import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.config.TopicConfig;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaAdmin;

/**
 * The transaction aggregation system owns its topics, and this is their definition. Spring Boot's {@link KafkaAdmin}
 * applies it on startup, before the listener starts:
 * <ul>
 * <li>creates a topic that doesn't exist</li>
 * <li>adds partitions when the definition has more (it never removes any)</li>
 * <li>updates changed settings such as retention ({@code spring.kafka.admin.modify-topic-configs})</li>
 * </ul>
 * Startup fails if this can't be done ({@code spring.kafka.admin.fail-fast}), so the worker never runs against topics
 * that don't match. The replication factor of an existing topic is never changed.
 */
@Configuration(proxyBeanMethods = false)
class TopicConfiguration {

	@Bean
	KafkaAdmin.NewTopics ownedTopics(WorkerProperties properties) {
		return new KafkaAdmin.NewTopics(topic(properties.topics().transactionEvents()),
				topic(properties.topics().badTransactions()));
	}

	private static NewTopic topic(WorkerProperties.Topic topic) {
		return TopicBuilder.name(topic.name())
			.partitions(topic.partitions())
			.replicas(topic.replicas())
			.config(TopicConfig.MIN_IN_SYNC_REPLICAS_CONFIG, Integer.toString(topic.minInSyncReplicas()))
			.config(TopicConfig.RETENTION_MS_CONFIG, Long.toString(topic.retention().toMillis()))
			.config(TopicConfig.CLEANUP_POLICY_CONFIG, TopicConfig.CLEANUP_POLICY_DELETE)
			.build();
	}

}
