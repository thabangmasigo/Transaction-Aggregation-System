package com.transactionaggregation.ingestion.file;

import java.util.Map;

import com.transactionaggregation.ingestion.WorkerProperties;
import org.apache.kafka.clients.admin.TopicDescription;

import org.springframework.context.SmartLifecycle;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.stereotype.Component;

/**
 * Refuses to start unless the file events topic has exactly one partition, so a single
 * consumer receives every file event, in order. File ingestion is built for one worker
 * instance and isn't safe to spread over several (see "File ingestion decisions" in the
 * MVP assumptions).
 * <p>
 * The definition alone isn't enough: Kafka can add partitions but never remove them, so a
 * topic created earlier with more stays that way. Runs after the topics are created and
 * before the listeners start, so no file event is consumed from a topic in the wrong
 * shape.
 */
@Component
class SinglePartitionFileEvents implements SmartLifecycle {

	/** Before the listener containers, which start in a late phase. */
	private static final int PHASE = 0;

	private final KafkaAdmin kafkaAdmin;

	private final WorkerProperties.Topic topic;

	private volatile boolean running;

	SinglePartitionFileEvents(final KafkaAdmin kafkaAdmin, final WorkerProperties properties) {
		this.kafkaAdmin = kafkaAdmin;
		this.topic = properties.topics().fileEvents();
	}

	@Override
	public void start() {
		if (this.topic.partitions() != 1) {
			throw new IllegalStateException("The file events topic must be defined with 1 partition, not "
					+ this.topic.partitions() + " (transaction-aggregator.topics.file-events.partitions)");
		}
		Map<String, TopicDescription> topics = this.kafkaAdmin.describeTopics(this.topic.name());
		int partitions = topics.get(this.topic.name()).partitions().size();
		if (partitions != 1) {
			throw new IllegalStateException("The file events topic " + this.topic.name() + " has " + partitions
					+ " partitions; file ingestion needs exactly 1. Kafka can't remove partitions: once no file event is"
					+ " waiting on it, delete the topic and the worker recreates it with 1 on its next start.");
		}
		this.running = true;
	}

	@Override
	public void stop() {
		this.running = false;
	}

	@Override
	public boolean isRunning() {
		return this.running;
	}

	@Override
	public int getPhase() {
		return PHASE;
	}

}
