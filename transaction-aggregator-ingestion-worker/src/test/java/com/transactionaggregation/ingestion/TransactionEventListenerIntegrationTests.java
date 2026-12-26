package com.transactionaggregation.ingestion;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.IntStream;

import com.transactionaggregation.ingestion.api.AggregationApiClient;
import com.transactionaggregation.ingestion.api.BatchIngestion;
import com.transactionaggregation.ingestion.api.BatchRejectedException;
import com.transactionaggregation.ingestion.api.CanonicalTransaction;
import com.transactionaggregation.ingestion.events.BadTransaction;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.Config;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.config.ConfigResource;
import org.apache.kafka.common.config.TopicConfig;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.client.ResourceAccessException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.BDDMockito.given;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("local")
@SpringBootTest(properties = { "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
		"transaction-aggregator.aggregation-api.batch-size=2",
		"transaction-aggregator.topics.transaction-events.partitions=4",
		"transaction-aggregator.topics.bad-transactions.retention=14d" })
// No topics here and no auto-creation: the worker must create the topics it owns.
@EmbeddedKafka(brokerProperties = "auto.create.topics.enable=false")
class TransactionEventListenerIntegrationTests {

	@Autowired
	private KafkaTemplate<String, String> kafkaTemplate;

	@Autowired
	private EmbeddedKafkaBroker broker;

	@Autowired
	private JsonMapper jsonMapper;

	@Autowired
	private MeterRegistry meterRegistry;

	@MockitoBean
	private AggregationApiClient api;

	/** Every batch the worker sent to the API. */
	private final List<List<CanonicalTransaction>> sent = new CopyOnWriteArrayList<>();

	private Consumer<String, String> badTransactions;

	private String key;

	@BeforeEach
	void setUp() {
		// A fresh key per test, so each test only looks at its own events on the shared
		// topics.
		this.key = "CUST-" + UUID.randomUUID();
		Map<String, Object> props = KafkaTestUtils.consumerProps(this.broker, "test-" + this.key, false);
		this.badTransactions = new DefaultKafkaConsumerFactory<>(props, new StringDeserializer(),
				new StringDeserializer())
			.createConsumer();
		// Created by the worker, not declared on the embedded broker.
		this.badTransactions.subscribe(List.of("bad-transactions"));
	}

	@AfterEach
	void tearDown() {
		this.badTransactions.close();
	}

	@Test
	void createsTheTopicsItOwnsAsDefined() throws Exception {
		try (Admin admin = Admin
			.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, this.broker.getBrokersAsString()))) {
			Map<String, TopicDescription> topics = admin
				.describeTopics(List.of("transaction-events", "bad-transactions", "transaction-files"))
				.allTopicNames()
				.get();
			assertThat(topics.get("transaction-events").partitions()).hasSize(4);
			assertThat(topics.get("transaction-files").partitions()).hasSize(1);
			assertThat(topics.get("bad-transactions").partitions()).hasSize(3);
			ConfigResource badTopic = new ConfigResource(ConfigResource.Type.TOPIC, "bad-transactions");
			Config config = admin.describeConfigs(List.of(badTopic)).all().get().get(badTopic);
			assertThat(config.get(TopicConfig.RETENTION_MS_CONFIG).value())
				.isEqualTo(Long.toString(Duration.ofDays(14).toMillis()));
			assertThat(config.get(TopicConfig.MIN_IN_SYNC_REPLICAS_CONFIG).value()).isEqualTo("1");
			assertThat(config.get(TopicConfig.CLEANUP_POLICY_CONFIG).value()).isEqualTo("delete");
		}
	}

	@Autowired
	private org.springframework.boot.health.contributor.HealthIndicator kafka;

	@Test
	void isHealthyWhenKafkaIsReachableAndTheListenerRuns() {
		org.springframework.boot.health.contributor.Health health = this.kafka.health(true);
		assertThat(health.getStatus()).isEqualTo(org.springframework.boot.health.contributor.Status.UP);
		assertThat(health.getDetails()).containsEntry("brokers", 1).containsEntry("listeners", 2); // transaction
																									// events
																									// and
																									// file
																									// events
	}

	@Test
	void sendsTransformedTransactionsToTheApiInBatches() {
		answerEveryTransactionWith("SUCCESS", "CREATED");
		List<String> ids = IntStream.range(0, 3).mapToObj((i) -> UUID.randomUUID().toString()).toList();

		ids.forEach((id) -> publish(event(id, "10.00")));

		await().untilAsserted(() -> assertThat(sentIds()).containsExactlyElementsOf(ids));
		assertThat(this.sent).allSatisfy((batch) -> assertThat(batch).hasSizeLessThanOrEqualTo(2));
		CanonicalTransaction first = sentTransactions().getFirst();
		assertThat(first.customerId()).isEqualTo(this.key);
		assertThat(first.amount()).isEqualTo("10.00");
		assertThat(first.merchantName()).isNull();
		assertThat(badTransactions(0)).isEmpty();
	}

	@Test
	void sendsWhatCannotBeStoredToTheBadTransactionsTopic() {
		String invalid = UUID.randomUUID().toString();
		String conflict = UUID.randomUUID().toString();
		given(this.api.ingest(anyList())).willAnswer((invocation) -> {
			List<CanonicalTransaction> batch = invocation.getArgument(0);
			this.sent.add(List.copyOf(batch));
			return IntStream.range(0, batch.size()).mapToObj((i) -> {
				String id = batch.get(i).transactionId();
				if (id.equals(invalid)) {
					return result(i, id, "FAILURE", "INVALID", List.of("amount: must be greater than 0"));
				}
				if (id.equals(conflict)) {
					return result(i, id, "FAILURE", "CONFLICT",
							List.of("transactionId: already stored with different content"));
				}
				return result(i, id, "SUCCESS", "CREATED", List.of());
			}).toList();
		});

		Map<String, Double> before = outcomeCounts();

		publish("not json");
		publish(event(invalid, "-1.00"));
		publish(event(UUID.randomUUID().toString(), "5.00"));
		publish(event(conflict, "7.00"));

		List<BadTransaction> bad = badTransactions(3);
		assertThat(bad).extracting(BadTransaction::reason)
			.containsExactly(BadTransaction.Reason.UNREADABLE, BadTransaction.Reason.INVALID,
					BadTransaction.Reason.CONFLICT);
		assertThat(bad.get(0).errors()).containsExactly("event is not valid JSON");
		assertThat(bad.get(0).payload()).isEqualTo("not json");
		assertThat(bad.get(1).transactionId()).isEqualTo(invalid);
		assertThat(bad.get(1).errors()).containsExactly("amount: must be greater than 0");
		assertThat(bad.get(1).payload()).isEqualTo(event(invalid, "-1.00"));
		assertThat(bad.get(1).sourceTopic()).isEqualTo("transaction-events");
		assertThat(bad.get(2).transactionId()).isEqualTo(conflict);
		// The unreadable event never reaches the API.
		assertThat(sentTransactions()).hasSize(3);
		await().untilAsserted(() -> {
			Map<String, Double> after = outcomeCounts();
			assertThat(after.get("unreadable") - before.get("unreadable")).isEqualTo(1);
			assertThat(after.get("invalid") - before.get("invalid")).isEqualTo(1);
			assertThat(after.get("conflict") - before.get("conflict")).isEqualTo(1);
			assertThat(after.get("created") - before.get("created")).isEqualTo(1);
		});
	}

	@Test
	void sendsABatchTheApiRejectsToTheBadTransactionsTopic() {
		given(this.api.ingest(anyList()))
			.willThrow(new BatchRejectedException("API rejected the batch with 400: nope"));
		String id = UUID.randomUUID().toString();

		publish(event(id, "1.00"));

		List<BadTransaction> bad = badTransactions(1);
		assertThat(bad.getFirst().reason()).isEqualTo(BadTransaction.Reason.REJECTED);
		assertThat(bad.getFirst().transactionId()).isEqualTo(id);
		assertThat(bad.getFirst().errors()).containsExactly("API rejected the batch with 400: nope");
	}

	@Test
	void retriesWhileTheApiIsUnavailable() {
		List<String> attempts = new CopyOnWriteArrayList<>();
		given(this.api.ingest(anyList())).willAnswer((invocation) -> {
			List<CanonicalTransaction> batch = invocation.getArgument(0);
			attempts.add(batch.getFirst().transactionId());
			if (attempts.size() < 3) {
				throw new ResourceAccessException("Connection refused");
			}
			return List.of(result(0, batch.getFirst().transactionId(), "SUCCESS", "CREATED", List.of()));
		});
		String id = UUID.randomUUID().toString();
		double retriesBefore = this.meterRegistry.get("ingestion.retries").counter().count();

		publish(event(id, "1.00"));

		await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(attempts).containsExactly(id, id, id));
		assertThat(badTransactions(0)).isEmpty();
		assertThat(this.meterRegistry.get("ingestion.retries").counter().count() - retriesBefore).isEqualTo(2);
		assertThat(this.meterRegistry.get("ingestion.last.success").gauge().value())
			.isCloseTo(java.time.Instant.now().getEpochSecond(), org.assertj.core.data.Offset.offset(60.0));
	}

	private Map<String, Double> outcomeCounts() {
		Map<String, Double> counts = new java.util.HashMap<>();
		for (String outcome : List.of("created", "duplicate", "unreadable", "invalid", "conflict", "rejected")) {
			counts.put(outcome, this.meterRegistry.get("ingestion.events").tag("outcome", outcome).counter().count());
		}
		return counts;
	}

	private void answerEveryTransactionWith(final String status, final String outcome) {
		given(this.api.ingest(anyList())).willAnswer((invocation) -> {
			List<CanonicalTransaction> batch = invocation.getArgument(0);
			this.sent.add(List.copyOf(batch));
			return IntStream.range(0, batch.size())
				.mapToObj((i) -> result(i, batch.get(i).transactionId(), status, outcome, List.of()))
				.toList();
		});
	}

	private static BatchIngestion.Result result(final int index, final String id, final String status,
			final String outcome, final List<String> errors) {
		return new BatchIngestion.Result(index, id, BatchIngestion.Status.valueOf(status), outcome, errors);
	}

	private void publish(final String value) {
		this.kafkaTemplate.send("transaction-events", this.key, value).join();
	}

	private String event(final String transactionId, final String amount) {
		return """
				{"transaction_id":"%s","source_system":"CARD_SWITCH","source_reference":"CS%s","customer_id":"%s",\
				"account_number":"1000002300","account_type":"CHEQUE","transaction_type":"CARD_PURCHASE",\
				"direction":"DEBIT","amount":"%s","currency":"ZAR","transaction_timestamp":"2026-10-01T10:00:00+02:00",\
				"channel":"POS","merchant_name":"","related_transaction_id":""}""".formatted(transactionId,
				transactionId.substring(0, 8), this.key, amount);
	}

	private List<CanonicalTransaction> sentTransactions() {
		return this.sent.stream().flatMap(List::stream).filter((t) -> this.key.equals(t.customerId())).toList();
	}

	private List<String> sentIds() {
		return sentTransactions().stream().map(CanonicalTransaction::transactionId).toList();
	}

	/**
	 * Reads this test's bad transactions until {@code expected} have arrived, or a short
	 * while when 0.
	 */
	private List<BadTransaction> badTransactions(final int expected) {
		List<BadTransaction> found = new ArrayList<>();
		long deadline = System.nanoTime() + Duration.ofSeconds((expected == 0) ? 3 : 20).toNanos();
		while (System.nanoTime() < deadline && (expected == 0 || found.size() < expected)) {
			for (ConsumerRecord<String, String> record : KafkaTestUtils.getRecords(this.badTransactions,
					Duration.ofMillis(500))) {
				if (this.key.equals(record.key())) {
					found.add(this.jsonMapper.readValue(record.value(), BadTransaction.class));
				}
			}
		}
		return found;
	}

}
