package com.transactionaggregation.ingestion;

import java.time.Duration;
import java.util.Collection;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.DescribeClusterOptions;
import org.apache.kafka.common.Node;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.health.contributor.AbstractHealthIndicator;
import org.springframework.boot.health.contributor.Health;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.stereotype.Component;

/**
 * The worker is healthy when it can reach the Kafka cluster and its listeners are
 * running. Shown as {@code kafka} in {@code /actuator/health} and part of the readiness
 * group, not liveness: restarting the worker doesn't fix an unreachable broker. A
 * listener that is paused while a poll is being retried still counts as running; that
 * state shows up in {@code ingestion_retries_total} and consumer lag instead.
 */
@Component("kafka")
class KafkaHealthIndicator extends AbstractHealthIndicator implements DisposableBean {

	private static final Duration TIMEOUT = Duration.ofSeconds(3);

	private final Admin admin;

	private final KafkaListenerEndpointRegistry listeners;

	KafkaHealthIndicator(final KafkaAdmin kafkaAdmin, final KafkaListenerEndpointRegistry listeners) {
		super("Kafka health check failed");
		this.admin = Admin.create(kafkaAdmin.getConfigurationProperties());
		this.listeners = listeners;
	}

	@Override
	protected void doHealthCheck(final Health.Builder builder) throws Exception {
		Collection<Node> nodes = this.admin
			.describeCluster(new DescribeClusterOptions().timeoutMs((int) TIMEOUT.toMillis()))
			.nodes()
			.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
		long stopped = this.listeners.getListenerContainers().stream().filter((c) -> !c.isRunning()).count();
		builder.withDetail("brokers", nodes.size())
			.withDetail("listeners", this.listeners.getListenerContainers().size())
			.withDetail("pausedListeners",
					this.listeners.getListenerContainers()
						.stream()
						.filter(MessageListenerContainer::isPauseRequested)
						.count());
		if (nodes.isEmpty() || stopped > 0) {
			builder.down().withDetail("stoppedListeners", stopped);
		}
		else {
			builder.up();
		}
	}

	@Override
	public void destroy() {
		this.admin.close(Duration.ofSeconds(1));
	}

}
