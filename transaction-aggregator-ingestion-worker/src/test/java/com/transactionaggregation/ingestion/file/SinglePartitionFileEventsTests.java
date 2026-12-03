package com.transactionaggregation.ingestion.file;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import com.transactionaggregation.ingestion.WorkerProperties;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.kafka.common.TopicPartitionInfo;
import org.junit.jupiter.api.Test;

import org.springframework.kafka.core.KafkaAdmin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

class SinglePartitionFileEventsTests {

	private final KafkaAdmin kafkaAdmin = mock(KafkaAdmin.class);

	@Test
	void startsWhenTheTopicHasOnePartition() {
		topicHas(1);
		SinglePartitionFileEvents check = new SinglePartitionFileEvents(this.kafkaAdmin, properties(1));

		check.start();

		assertThat(check.isRunning()).isTrue();
	}

	@Test
	void refusesToStartWhenTheTopicHasMorePartitions() {
		topicHas(3);

		assertThatIllegalStateException()
			.isThrownBy(() -> new SinglePartitionFileEvents(this.kafkaAdmin, properties(1)).start())
			.withMessageStartingWith("The file events topic transaction-files has 3 partitions");
	}

	@Test
	void refusesToStartWhenDefinedWithMorePartitions() {
		assertThatIllegalStateException()
			.isThrownBy(() -> new SinglePartitionFileEvents(this.kafkaAdmin, properties(2)).start())
			.withMessageStartingWith("The file events topic must be defined with 1 partition, not 2");
	}

	private void topicHas(final int partitions) {
		List<TopicPartitionInfo> infos = IntStream.range(0, partitions)
			.mapToObj((partition) -> new TopicPartitionInfo(partition, null, List.of(), List.of()))
			.toList();
		given(this.kafkaAdmin.describeTopics("transaction-files"))
			.willReturn(Map.of("transaction-files", new TopicDescription("transaction-files", false, infos)));
	}

	private static WorkerProperties properties(final int fileEventPartitions) {
		WorkerProperties.Topic other = new WorkerProperties.Topic("other", 1, (short) 1, 1, Duration.ofDays(1));
		WorkerProperties.Topic fileEvents = new WorkerProperties.Topic("transaction-files", fileEventPartitions,
				(short) 1, 1, Duration.ofDays(1));
		return new WorkerProperties(new WorkerProperties.AggregationApi(URI.create("http://localhost"), 500),
				new WorkerProperties.Topics(other, other, fileEvents, other));
	}

}
