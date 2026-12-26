package com.transactionaggregation.ingestion.file;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import com.transactionaggregation.ingestion.TestcontainersConfiguration;
import com.transactionaggregation.ingestion.api.AggregationApiClient;
import com.transactionaggregation.ingestion.api.BatchIngestion;
import com.transactionaggregation.ingestion.api.BatchRejectedException;
import com.transactionaggregation.ingestion.api.CanonicalTransaction;
import com.transactionaggregation.ingestion.file.storage.FileStore;
import com.transactionaggregation.ingestion.file.storage.FileUnavailableException;
import com.transactionaggregation.ingestion.file.storage.S3Location;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.client.ResourceAccessException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.BDDMockito.given;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("local")
@SpringBootTest(properties = { "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
		"transaction-aggregator.aggregation-api.batch-size=2", "transaction-aggregator.files.poll-interval=200ms",
		"transaction-aggregator.files.outbox-relay-interval=200ms",
		"transaction-aggregator.files.retry-initial-delay=100ms", "transaction-aggregator.files.max-attempts=3",
		// Short leases, so takeovers happen within a test.
		"transaction-aggregator.files.leadership.lease-duration=2s",
		"transaction-aggregator.files.leadership.renew-interval=200ms" })
// No topics here and no auto-creation: the worker creates the topics it owns.
@EmbeddedKafka(brokerProperties = "auto.create.topics.enable=false")
@AutoConfigureMockMvc
class FileIngestionIntegrationTests {

	private static final String HEADER = "transaction_id,customer_id,amount,currency\n";

	@Autowired
	private KafkaTemplate<String, String> kafkaTemplate;

	@Autowired
	private EmbeddedKafkaBroker broker;

	@Autowired
	private JsonMapper jsonMapper;

	@Autowired
	private FileTracking files;

	@Autowired
	private TrackedFileRepository trackedFiles;

	@Autowired
	private BadRecordPurge badRecordPurge;

	@Autowired
	private FileLeadership leadership;

	@Autowired
	private MeterRegistry meterRegistry;

	@Autowired
	private JdbcClient jdbc;

	@Autowired
	private InMemoryFileStore store;

	@Autowired
	private MockMvc mvc;

	@MockitoBean
	private AggregationApiClient api;

	/** Transaction ids the API has stored, as a real API would remember them. */
	private final Set<String> stored = ConcurrentHashMap.newKeySet();

	/** Every batch sent to the API. */
	private final List<List<CanonicalTransaction>> sent = new CopyOnWriteArrayList<>();

	private Consumer<String, String> outcomes;

	private final Map<String, List<JsonNode>> received = new HashMap<>();

	@BeforeEach
	void setUp() {
		this.jdbc.sql("DELETE FROM files").update();
		this.jdbc.sql("DELETE FROM outbox").update();
		this.store.reset();
		// No leader: this instance wins the election at its next heartbeat (its own view
		// may still say it leads, so wait for the lease itself).
		this.jdbc.sql("DELETE FROM file_processing_leader").update();
		await().until(() -> this.leadership.instanceId().equals(currentLeaseHolder()) && this.leadership.isLeader());
		apiStoresValidTransactions();
		Map<String, Object> props = KafkaTestUtils.consumerProps(this.broker, "outcomes-" + UUID.randomUUID(), false);
		props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
		this.outcomes = new DefaultKafkaConsumerFactory<>(props, new StringDeserializer(), new StringDeserializer())
			.createConsumer();
		this.outcomes.subscribe(List.of("transaction-file-outcomes"));
	}

	@AfterEach
	void tearDown() {
		this.outcomes.close();
	}

	@Test
	void ingestsAFileAndWritesWhatCouldNotBeStoredToItsBadFile() {
		String fileId = UUID.randomUUID().toString();
		this.store.put("s3://transaction-files/incoming/october.csv", HEADER + """
				t1,CUST1,10.00,ZAR
				t2,CUST2,-5.00,ZAR
				t3,CUST3
				t4,CUST4,7.00,ZAR
				t5,CUST5,1.00,ZAR
				""");

		submit(fileId, """
				{"fileId": "%s", "location": "s3://transaction-files/incoming/october.csv",
				 "sourceSystem": "CORE_BANKING", "expectedRecordCount": 5}""".formatted(fileId));

		TrackedFile completed = awaitState(fileId, FileState.COMPLETED);
		String badFile = "s3://transaction-files/bad-transactions/" + fileId + "/october.bad.csv";
		assertThat(completed.recordsRead()).isEqualTo(5);
		assertThat(completed.recordsCreated()).isEqualTo(3);
		assertThat(completed.badRecords()).isEqualTo(2);
		assertThat(completed.badFile()).isEqualTo(badFile);
		assertThat(completed.errors()).isEmpty();
		assertThat(this.store.get(badFile)).isEqualTo("""
				transaction_id,customer_id,amount,currency,bad_record_number,bad_reason,bad_errors\r
				t2,CUST2,-5.00,ZAR,2,INVALID,amount: must be greater than 0\r
				t3,CUST3,,,3,UNREADABLE,"record has 2 fields, the header has 4"\r
				""");
		// Transformed like transaction events, in batches of the API's batch size.
		assertThat(sentIds()).containsExactly("t1", "t2", "t4", "t5");
		assertThat(this.sent).allSatisfy((batch) -> assertThat(batch).hasSizeLessThanOrEqualTo(2));

		JsonNode outcome = awaitOutcome(fileId);
		assertThat(outcome.get("state").stringValue()).isEqualTo("COMPLETED");
		assertThat(outcome.get("recordsRead").asLong()).isEqualTo(5);
		assertThat(outcome.get("recordsCreated").asLong()).isEqualTo(3);
		assertThat(outcome.get("badRecords").asLong()).isEqualTo(2);
		assertThat(outcome.get("badFile").stringValue()).isEqualTo(badFile);
	}

	@Test
	void processesAFileUploadedThroughTheFileApiAndShowsItOnlyToWhoUploadedIt() throws Exception {
		String content = HEADER + """
				t1,CUST1,10.00,ZAR
				t2,CUST2,-5.00,ZAR
				""";
		String created = this.mvc
			.perform(multipart("/api/v1/files")
				.file(new MockMultipartFile("file", "october.csv", "text/csv",
						content.getBytes(StandardCharsets.UTF_8)))
				.param("expectedRecordCount", "2")
				.with(jwt().jwt((token) -> token.subject("alice"))))
			.andExpect(status().isCreated())
			.andReturn()
			.getResponse()
			.getContentAsString();
		String fileId = this.jsonMapper.readTree(created).get("fileId").stringValue();
		assertThat(this.store.get("s3://transaction-files/incoming/" + fileId + "/october.csv")).isEqualTo(content);

		TrackedFile completed = awaitState(fileId, FileState.COMPLETED);
		assertThat(completed.submittedBy()).isEqualTo("alice");
		assertThat(sentIds()).containsExactly("t1", "t2");
		this.mvc.perform(get("/api/v1/files/" + fileId).with(jwt().jwt((token) -> token.subject("alice"))))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.state").value("COMPLETED"))
			.andExpect(jsonPath("$.progress").value(100))
			.andExpect(jsonPath("$.recordsRead").value(2))
			.andExpect(jsonPath("$.badRecords").value(1))
			.andExpect(jsonPath("$.sizeBytes").value(content.getBytes(StandardCharsets.UTF_8).length))
			.andExpect(jsonPath("$.badFileAvailable").value(true));
		this.mvc.perform(get("/api/v1/files").with(jwt().jwt((token) -> token.subject("alice"))))
			.andExpect(jsonPath("$.files[0].fileId").value(fileId))
			.andExpect(jsonPath("$.files[0].sizeBytes").value(content.getBytes(StandardCharsets.UTF_8).length));
		this.mvc.perform(get("/api/v1/files").with(jwt().jwt((token) -> token.subject("bob"))))
			.andExpect(jsonPath("$.totalElements").value(0));
		this.mvc.perform(get("/api/v1/files/" + fileId).with(jwt().jwt((token) -> token.subject("bob"))))
			.andExpect(status().isNotFound());
	}

	@Test
	void acknowledgesFileEventsAtOnceAndProcessesOneFileAtATime() throws Exception {
		String first = UUID.randomUUID().toString();
		String second = UUID.randomUUID().toString();
		String start = HEADER + "a1,CUST1,1.00,ZAR\n";
		CountDownLatch resume = this.store.putPausing("s3://transaction-files/first.csv", start + "a2,CUST2,2.00,ZAR\n",
				start.length());
		this.store.put("s3://transaction-files/second.csv", HEADER + "b1,CUST3,3.00,ZAR\n");

		submit(first, "{\"fileId\": \"%s\", \"location\": \"s3://transaction-files/first.csv\"}".formatted(first));
		submit(second, "{\"fileId\": \"%s\", \"location\": \"s3://transaction-files/second.csv\"}".formatted(second));

		awaitState(first, FileState.PROCESSING);
		// Both file events are acknowledged although neither file is done, and the second
		// waits for the first.
		await().untilAsserted(() -> assertThat(committedFileEvents()).isGreaterThanOrEqualTo(2));
		await().during(Duration.ofSeconds(1))
			.atMost(Duration.ofSeconds(3))
			.until(() -> this.files.find(second).orElseThrow().state() == FileState.QUEUED);

		resume.countDown();
		TrackedFile firstDone = awaitState(first, FileState.COMPLETED);
		TrackedFile secondDone = awaitState(second, FileState.COMPLETED);
		assertThat(secondDone.startedAt()).isAfterOrEqualTo(firstDone.finishedAt());
		assertThat(sentIds()).containsExactly("a1", "a2", "b1");
	}

	@Test
	void resumesAFileAfterItsLastCheckpoint() {
		String fileId = UUID.randomUUID().toString();
		this.store.put("s3://transaction-files/resume.csv", HEADER + """
				t1,CUST1,-1.00,ZAR
				t2,CUST2,2.00,ZAR
				t3,CUST3,3.00,ZAR
				t4,CUST4,-4.00,ZAR
				t5,CUST5,5.00,ZAR
				""");
		// As a crash would leave it: records 1 and 2 sent, record 1's failure saved.
		this.jdbc.sql("""
				INSERT INTO files (file_id, state, location, file_name, format, event, received_at, started_at,
				    updated_at, checkpoint_record, records_created)
				VALUES (:id, 'PROCESSING', 's3://transaction-files/resume.csv', 'resume.csv', 'CSV', '{}', now(), now(),
				    now(), 2, 1)
				""").param("id", fileId).update();
		this.jdbc.sql("""
				INSERT INTO file_bad_records (file_id, record_number, reason, errors, payload)
				VALUES (:id, 1, 'INVALID', '["amount: must be greater than 0"]',
				    '{"transaction_id":"t1","customer_id":"CUST1","amount":"-1.00","currency":"ZAR"}')
				""").param("id", fileId).update();

		TrackedFile completed = awaitState(fileId, FileState.COMPLETED);
		assertThat(sentIds()).containsExactly("t3", "t4", "t5");
		assertThat(completed.recordsRead()).isEqualTo(5);
		assertThat(completed.recordsCreated()).isEqualTo(3);
		assertThat(completed.badRecords()).isEqualTo(2);
		assertThat(this.store.get(completed.badFile())).contains("t1,CUST1,-1.00,ZAR,1,INVALID")
			.contains("t4,CUST4,-4.00,ZAR,4,INVALID");
	}

	@Test
	void completesAFileThatWasReadCompletelyBeforeARestart() {
		String fileId = UUID.randomUUID().toString();
		// Read and sent before a restart; only its bad file was left. The input isn't
		// read again.
		this.jdbc.sql("""
				INSERT INTO files (file_id, state, location, file_name, format, event, received_at, started_at,
				    updated_at, checkpoint_record, records_created, records_read, columns)
				VALUES (:id, 'PROCESSING', 's3://transaction-files/gone.jsonl', 'gone.jsonl', 'JSONL', '{}', now(),
				    now(), now(), 2, 1, 2, '[]')
				""").param("id", fileId).update();
		this.jdbc
			.sql("""
					INSERT INTO file_bad_records (file_id, record_number, reason, errors, payload)
					VALUES (:id, 2, 'CONFLICT', '["transactionId: already stored with different content"]', '{"transaction_id": "x"}')
					""")
			.param("id", fileId)
			.update();

		TrackedFile completed = awaitState(fileId, FileState.COMPLETED);
		assertThat(this.store.get(completed.badFile())).isEqualTo(
				"""
						{"record_number":2,"reason":"CONFLICT","errors":["transactionId: already stored with different content"],"record":{"transaction_id":"x"}}
						""");
		assertThat(this.sent).isEmpty();
	}

	@Test
	void retriesWhileTheApiIsUnavailable() {
		String fileId = UUID.randomUUID().toString();
		this.store.put("s3://transaction-files/flaky.csv", HEADER + "t1,CUST1,1.00,ZAR\n");
		AtomicInteger calls = new AtomicInteger();
		given(this.api.ingest(anyList())).willAnswer((invocation) -> {
			if (calls.incrementAndGet() <= 2) {
				throw new ResourceAccessException("Connection refused");
			}
			return storeValid(invocation.getArgument(0));
		});

		submit(fileId, "{\"fileId\": \"%s\", \"location\": \"s3://transaction-files/flaky.csv\"}".formatted(fileId));

		TrackedFile completed = awaitState(fileId, FileState.COMPLETED);
		assertThat(calls.get()).isEqualTo(3);
		assertThat(completed.recordsCreated()).isEqualTo(1);
		assertThat(completed.attempts()).isZero();
	}

	@Test
	void failsAFileWhenProcessingKeepsFailing() {
		String fileId = UUID.randomUUID().toString();
		this.store.put("s3://transaction-files/broken.csv", HEADER + "t1,CUST1,1.00,ZAR\n");
		given(this.api.ingest(anyList())).willThrow(new ResourceAccessException("Connection refused"));

		submit(fileId, "{\"fileId\": \"%s\", \"location\": \"s3://transaction-files/broken.csv\"}".formatted(fileId));

		TrackedFile failed = awaitState(fileId, FileState.FAILED);
		assertThat(failed.errors()).singleElement()
			.asString()
			.isEqualTo("processing failed 3 times: ResourceAccessException: Connection refused");
		assertThat(awaitOutcome(fileId).get("state").stringValue()).isEqualTo("FAILED");
	}

	@Test
	void recordsABatchTheApiRejectsAsBadRecords() {
		String fileId = UUID.randomUUID().toString();
		this.store.put("s3://transaction-files/rejected.csv", HEADER + "t1,CUST1,1.00,ZAR\n");
		given(this.api.ingest(anyList()))
			.willThrow(new BatchRejectedException("API rejected the batch with 400: nope"));

		submit(fileId, "{\"fileId\": \"%s\", \"location\": \"s3://transaction-files/rejected.csv\"}".formatted(fileId));

		TrackedFile completed = awaitState(fileId, FileState.COMPLETED);
		assertThat(this.store.get(completed.badFile()))
			.contains("t1,CUST1,1.00,ZAR,1,REJECTED,API rejected the batch with 400: nope");
	}

	@Test
	void cancelsAFileBeingProcessedAtItsNextCheckpoint() {
		String fileId = UUID.randomUUID().toString();
		String start = HEADER + "t1,CUST1,1.00,ZAR\nt2,CUST2,2.00,ZAR\n";
		CountDownLatch resume = this.store.putPausing("s3://transaction-files/long.csv",
				start + "t3,CUST3,3.00,ZAR\nt4,CUST4,4.00,ZAR\nt5,CUST5,5.00,ZAR\nt6,CUST6,6.00,ZAR\n", start.length());

		submit(fileId, "{\"fileId\": \"%s\", \"location\": \"s3://transaction-files/long.csv\"}".formatted(fileId));
		// Records 1 and 2 are sent and checkpointed, then reading waits for more of the
		// file.
		await().atMost(Duration.ofSeconds(20))
			.until(() -> this.files.find(fileId).map(TrackedFile::checkpointRecord).orElse(0L) == 2);

		submit(fileId, "{\"fileId\": \"%s\", \"action\": \"CANCEL\"}".formatted(fileId));
		await().until(() -> this.files.find(fileId).orElseThrow().cancelRequested());
		resume.countDown();

		TrackedFile cancelled = awaitState(fileId, FileState.CANCELLED);
		assertThat(cancelled.checkpointRecord()).isEqualTo(4);
		assertThat(sentIds()).containsExactly("t1", "t2", "t3", "t4");
		assertThat(cancelled.badFile()).isNull();
		assertThat(awaitOutcome(fileId).get("state").stringValue()).isEqualTo("CANCELLED");
	}

	@Test
	void cancelsAQueuedFile() {
		String first = UUID.randomUUID().toString();
		String second = UUID.randomUUID().toString();
		String start = HEADER + "a1,CUST1,1.00,ZAR\n";
		CountDownLatch resume = this.store.putPausing("s3://transaction-files/a.csv", start + "a2,CUST2,2.00,ZAR\n",
				start.length());
		this.store.put("s3://transaction-files/b.csv", HEADER + "b1,CUST3,3.00,ZAR\n");
		submit(first, "{\"fileId\": \"%s\", \"location\": \"s3://transaction-files/a.csv\"}".formatted(first));
		submit(second, "{\"fileId\": \"%s\", \"location\": \"s3://transaction-files/b.csv\"}".formatted(second));
		awaitState(first, FileState.PROCESSING);

		submit(second, "{\"fileId\": \"%s\", \"action\": \"CANCEL\"}".formatted(second));
		awaitState(second, FileState.CANCELLED);
		resume.countDown();

		awaitState(first, FileState.COMPLETED);
		assertThat(sentIds()).doesNotContain("b1");
		assertThat(awaitOutcome(second).get("state").stringValue()).isEqualTo("CANCELLED");
	}

	@Test
	void ignoresAFileEventForAKnownFileButQueuesAFailedFileAgain() {
		String fileId = UUID.randomUUID().toString();
		String event = "{\"fileId\": \"%s\", \"location\": \"s3://transaction-files/late.csv\"}".formatted(fileId);

		submit(fileId, event);
		assertThat(awaitState(fileId, FileState.FAILED).errors())
			.containsExactly("s3://transaction-files/late.csv doesn't exist");

		this.store.put("s3://transaction-files/late.csv", HEADER + "t1,CUST1,1.00,ZAR\n");
		submit(fileId, event);
		awaitState(fileId, FileState.COMPLETED);
		submit(fileId, event); // redelivered: ignored
		await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(3)).until(() -> sentIds().size() == 1);
	}

	@Test
	void rejectsAnInvalidFileEvent() {
		String fileId = UUID.randomUUID().toString();

		submit(fileId, "{\"fileId\": \"%s\", \"location\": \"https://example.com/file.csv\"}".formatted(fileId));

		TrackedFile rejected = awaitState(fileId, FileState.REJECTED);
		assertThat(rejected.errors()).containsExactly("location: must be an s3://bucket/key location");
		assertThat(rejected.finishedAt()).isNotNull();
		assertThat(awaitOutcome(fileId).get("state").stringValue()).isEqualTo("REJECTED");
	}

	@Test
	void sendsAnOutcomeEventOnlyForTheFinalState() {
		String fileId = UUID.randomUUID().toString();
		this.store.put("s3://transaction-files/once.csv", HEADER + "t1,CUST1,1.00,ZAR\n");

		submit(fileId, "{\"fileId\": \"%s\", \"location\": \"s3://transaction-files/once.csv\"}".formatted(fileId));
		awaitState(fileId, FileState.COMPLETED);

		await().during(Duration.ofSeconds(1))
			.atMost(Duration.ofSeconds(5))
			.untilAsserted(() -> assertThat(outcomesFor(fileId)).extracting((n) -> n.get("state").stringValue())
				.containsExactly("COMPLETED"));
	}

	@Test
	void aChangeBasedOnAStaleReadOfAFileFailsInsteadOfOverwritingANewerOne() {
		String fileId = UUID.randomUUID().toString();
		this.jdbc
			.sql("""
					INSERT INTO files (file_id, state, location, file_name, format, event, received_at, started_at, updated_at)
					VALUES (:id, 'PROCESSING', 's3://transaction-files/never-read.csv', 'never-read.csv', 'CSV', '{}',
					    now(), now(), now())
					""")
			.param("id", fileId)
			.update();
		TrackedFile stale = this.trackedFiles.findById(fileId).orElseThrow();

		// Meanwhile a cancel request is saved...
		assertThat(this.files.requestCancel(fileId, Instant.now())).isTrue();

		// ...so a change based on the earlier read is refused, rather than undoing the
		// cancel request.
		stale.checkpoint(new FileTracking.Checkpoint(1, 1, 0), Instant.now());
		assertThatExceptionOfType(ObjectOptimisticLockingFailureException.class)
			.isThrownBy(() -> this.trackedFiles.save(stale));
		assertThat(this.files.find(fileId).orElseThrow().cancelRequested()).isTrue();
	}

	@Test
	void deletesFailedRecordsOfFilesFinishedLongerAgoThanTheRetention() {
		String old = UUID.randomUUID().toString();
		String recent = UUID.randomUUID().toString();
		String processing = UUID.randomUUID().toString();
		insertFileWithFailedRecords(old, "COMPLETED", "now() - interval '40 days'");
		insertFileWithFailedRecords(recent, "COMPLETED", "now() - interval '1 day'");
		insertFileWithFailedRecords(processing, "PROCESSING", "NULL");
		double purgedBefore = this.meterRegistry.get("file.bad.records.purged").counter().count();

		this.badRecordPurge.purge();

		assertThat(failedRecordCount(old)).isZero();
		assertThat(failedRecordCount(recent)).isEqualTo(2);
		assertThat(failedRecordCount(processing)).isEqualTo(2);
		assertThat(this.meterRegistry.get("file.bad.records.purged").counter().count() - purgedBefore).isEqualTo(2);
		// The file itself stays, with its outcome.
		assertThat(this.files.find(old)).hasValueSatisfying((file) -> assertThat(file.badRecords()).isEqualTo(2));
	}

	private void insertFileWithFailedRecords(final String fileId, final String state, final String finishedAt) {
		this.jdbc.sql("""
				INSERT INTO files (file_id, state, location, file_name, format, event, received_at, started_at,
				    updated_at, finished_at, bad_records)
				VALUES (:id, :state, 's3://transaction-files/%s.csv', 'x.csv', 'CSV', '{}', now(), now(), now(), %s, 2)
				""".formatted(fileId, finishedAt)).param("id", fileId).param("state", state).update();
		for (int number = 1; number <= 2; number++) {
			this.jdbc.sql("""
					INSERT INTO file_bad_records (file_id, record_number, reason, errors, payload)
					VALUES (:id, :number, 'INVALID', '["amount: must be greater than 0"]', '{}')
					""").param("id", fileId).param("number", number).update();
		}
	}

	private long failedRecordCount(final String fileId) {
		return this.jdbc.sql("SELECT count(*) FROM file_bad_records WHERE file_id = :id")
			.param("id", fileId)
			.query(Long.class)
			.single();
	}

	@Test
	void leadsAndKeepsRenewingItsLease() {
		Instant firstExpiry = leaseExpiry();

		await().atMost(Duration.ofSeconds(5)).until(() -> leaseExpiry().isAfter(firstExpiry));

		assertThat(leaseHolder()).isEqualTo(this.leadership.instanceId());
		assertThat(this.meterRegistry.get("file.processing.leader").gauge().value()).isEqualTo(1);
	}

	@Test
	void queuesFileEventsWithoutLeadingButOnlyTheLeaderProcessesThem() {
		otherInstanceLeads(Duration.ofHours(1));
		String fileId = UUID.randomUUID().toString();
		this.store.put("s3://transaction-files/waiting.csv", HEADER + "t1,CUST1,1.00,ZAR\n");

		// This instance consumes the file event and queues the file, but doesn't lead, so
		// it doesn't process it.
		submit(fileId, "{\"fileId\": \"%s\", \"location\": \"s3://transaction-files/waiting.csv\"}".formatted(fileId));
		awaitState(fileId, FileState.QUEUED);
		await().during(Duration.ofSeconds(1))
			.atMost(Duration.ofSeconds(3))
			.until(() -> this.files.find(fileId).orElseThrow().state() == FileState.QUEUED);

		// The other instance stops renewing: once its lease expires, this one takes over
		// and processes the file.
		expireOtherInstancesLease();
		awaitState(fileId, FileState.COMPLETED);
		assertThat(leaseHolder()).isEqualTo(this.leadership.instanceId());
	}

	@Test
	void takesOverOnlyOnceTheLeadersLeaseHasExpired() {
		otherInstanceLeads(Duration.ofSeconds(2));

		await().atMost(Duration.ofSeconds(1)).until(() -> !this.leadership.isLeader());
		assertThat(leaseHolder()).isEqualTo("another-instance");

		await().atMost(Duration.ofSeconds(5)).until(this.leadership::isLeader);
		assertThat(leaseHolder()).isEqualTo(this.leadership.instanceId());
	}

	@Test
	void stopsWhenAnotherInstanceLeadsAndTheNewLeaderResumesFromTheLastCheckpoint() {
		String fileId = UUID.randomUUID().toString();
		String start = HEADER + "t1,CUST1,1.00,ZAR\nt2,CUST2,2.00,ZAR\n";
		CountDownLatch resume = this.store.putPausing("s3://transaction-files/handover.csv",
				start + "t3,CUST3,3.00,ZAR\nt4,CUST4,4.00,ZAR\nt5,CUST5,5.00,ZAR\nt6,CUST6,6.00,ZAR\n", start.length());
		submit(fileId, "{\"fileId\": \"%s\", \"location\": \"s3://transaction-files/handover.csv\"}".formatted(fileId));
		await().atMost(Duration.ofSeconds(20))
			.until(() -> this.files.find(fileId).map(TrackedFile::checkpointRecord).orElse(0L) == 2);

		// Another instance leads while this one is mid-file (as if this one had stalled
		// past its lease).
		otherInstanceLeads(Duration.ofHours(1));
		resume.countDown();

		// This one stops: before its next record, or at its next checkpoint, which is
		// refused. The file stays at
		// record 2.
		await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(5)).until(() -> {
			TrackedFile file = this.files.find(fileId).orElseThrow();
			return file.state() == FileState.PROCESSING && file.checkpointRecord() == 2;
		});

		// Leading again, it resumes after record 2; anything sent after that is sent
		// again, as duplicates.
		expireOtherInstancesLease();
		TrackedFile completed = awaitState(fileId, FileState.COMPLETED);
		assertThat(sentIds()).startsWith("t1", "t2").endsWith("t3", "t4", "t5", "t6");
		assertThat(completed.recordsRead()).isEqualTo(6);
		assertThat(completed.recordsCreated() + completed.recordsDuplicate()).isEqualTo(6);
	}

	/** Another instance holds a lease, written directly in the database. */
	private void otherInstanceLeads(final Duration remaining) {
		this.jdbc.sql("""
				UPDATE file_processing_leader
				SET holder = 'another-instance', acquired_at = now(), renewed_at = now(),
				    expires_at = now() + make_interval(secs => :seconds)
				""").param("seconds", remaining.toSeconds()).update();
	}

	/** The other instance stopped renewing and its lease ran out. */
	private void expireOtherInstancesLease() {
		this.jdbc.sql("UPDATE file_processing_leader SET expires_at = now() - interval '1 second'").update();
	}

	private String currentLeaseHolder() {
		return this.jdbc.sql("SELECT holder FROM file_processing_leader WHERE expires_at > now()")
			.query(String.class)
			.optional()
			.orElse(null);
	}

	private String leaseHolder() {
		return this.jdbc.sql("SELECT holder FROM file_processing_leader").query(String.class).single();
	}

	private Instant leaseExpiry() {
		return this.jdbc.sql("SELECT expires_at FROM file_processing_leader")
			.query(java.time.OffsetDateTime.class)
			.single()
			.toInstant();
	}

	@Test
	void keepsNoKafkaDetailsInTheDatabase() {
		List<String> columns = this.jdbc.sql("""
				SELECT table_name || '.' || column_name FROM information_schema.columns
				WHERE table_schema = 'file_ingestion' AND table_name <> 'flyway_schema_history'
				""").query(String.class).list();

		assertThat(columns).isNotEmpty().noneMatch((c) -> c.matches(".*(topic|partition|offset|kafka).*"));
	}

	private void apiStoresValidTransactions() {
		this.stored.clear();
		this.sent.clear();
		given(this.api.ingest(anyList())).willAnswer((invocation) -> storeValid(invocation.getArgument(0)));
	}

	/**
	 * Like the API: a negative amount is invalid, a transaction id seen before is a
	 * duplicate.
	 */
	private List<BatchIngestion.Result> storeValid(final List<CanonicalTransaction> batch) {
		this.sent.add(List.copyOf(batch));
		return IntStream.range(0, batch.size()).mapToObj((i) -> {
			CanonicalTransaction transaction = batch.get(i);
			if (transaction.amount().startsWith("-")) {
				return new BatchIngestion.Result(i, transaction.transactionId(), BatchIngestion.Status.FAILURE,
						"INVALID", List.of("amount: must be greater than 0"));
			}
			String outcome = this.stored.add(transaction.transactionId()) ? "CREATED" : "DUPLICATE";
			return new BatchIngestion.Result(i, transaction.transactionId(), BatchIngestion.Status.SUCCESS, outcome,
					List.of());
		}).toList();
	}

	private List<String> sentIds() {
		return this.sent.stream().flatMap(List::stream).map(CanonicalTransaction::transactionId).toList();
	}

	private void submit(final String fileId, final String event) {
		this.kafkaTemplate.send("transaction-files", fileId, event).join();
	}

	private TrackedFile awaitState(final String fileId, final FileState state) {
		await().atMost(Duration.ofSeconds(20))
			.untilAsserted(() -> assertThat(this.files.find(fileId))
				.hasValueSatisfying((f) -> assertThat(f.state()).isEqualTo(state)));
		return this.files.find(fileId).orElseThrow();
	}

	private JsonNode awaitOutcome(final String fileId) {
		await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(outcomesFor(fileId)).isNotEmpty());
		return outcomesFor(fileId).getLast();
	}

	/** All outcome events for the file read so far, after reading what has arrived. */
	private List<JsonNode> outcomesFor(final String fileId) {
		for (ConsumerRecord<String, String> record : this.outcomes.poll(Duration.ofMillis(200))) {
			this.received.computeIfAbsent(record.key(), (key) -> new ArrayList<>())
				.add(this.jsonMapper.readTree(record.value()));
		}
		return this.received.getOrDefault(fileId, List.of());
	}

	private long committedFileEvents() throws Exception {
		try (Admin admin = Admin
			.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, this.broker.getBrokersAsString()))) {
			return admin.listConsumerGroupOffsets("transaction-aggregator-file-intake")
				.partitionsToOffsetAndMetadata()
				.get()
				.values()
				.stream()
				.filter(java.util.Objects::nonNull)
				.mapToLong((offset) -> offset.offset())
				.sum();
		}
	}

	@TestConfiguration(proxyBeanMethods = false)
	static class Files {

		@Bean
		@Primary
		InMemoryFileStore inMemoryFileStore() {
			return new InMemoryFileStore();
		}

	}

	static class InMemoryFileStore implements FileStore {

		private final Map<String, byte[]> contents = new ConcurrentHashMap<>();

		private final Map<String, Supplier<InputStream>> pausing = new ConcurrentHashMap<>();

		void reset() {
			this.contents.clear();
			this.pausing.clear();
		}

		void put(final String location, final String content) {
			this.contents.put(location, content.getBytes(StandardCharsets.UTF_8));
		}

		String get(final String location) {
			byte[] content = this.contents.get(location);
			return (content != null) ? new String(content, StandardCharsets.UTF_8) : null;
		}

		/**
		 * A file whose stream stops after {@code pauseAt} bytes until the returned latch
		 * is released, so the file stays being processed meanwhile.
		 */
		CountDownLatch putPausing(final String location, final String content, final int pauseAt) {
			CountDownLatch resume = new CountDownLatch(1);
			byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
			this.pausing.put(location, () -> new InputStream() {

				private int position;

				@Override
				public int read() {
					byte[] one = new byte[1];
					return (read(one, 0, 1) == -1) ? -1 : one[0] & 0xFF;
				}

				@Override
				public int read(final byte[] buffer, final int offset, final int length) {
					if (this.position == pauseAt) {
						try {
							resume.await();
						}
						catch (InterruptedException ex) {
							Thread.currentThread().interrupt();
							return -1;
						}
					}
					if (this.position >= bytes.length) {
						return -1;
					}
					int end = (this.position < pauseAt) ? pauseAt : bytes.length;
					int count = Math.min(length, end - this.position);
					System.arraycopy(bytes, this.position, buffer, offset, count);
					this.position += count;
					return count;
				}

			});
			return resume;
		}

		@Override
		public InputStream open(final S3Location location) {
			Supplier<InputStream> pausingStream = this.pausing.get(location.toString());
			if (pausingStream != null) {
				return pausingStream.get();
			}
			byte[] content = this.contents.get(location.toString());
			if (content == null) {
				throw new FileUnavailableException(location + " doesn't exist", null);
			}
			return new ByteArrayInputStream(content);
		}

		@Override
		public void write(final S3Location location, final byte[] content, final String contentType,
				final Map<String, String> metadata) {
			this.contents.put(location.toString(), content);
		}

		@Override
		public void write(final S3Location location, final InputStream content, final long length,
				final String contentType, final Map<String, String> metadata) {
			try {
				this.contents.put(location.toString(), content.readAllBytes());
			}
			catch (java.io.IOException ex) {
				throw new java.io.UncheckedIOException(ex);
			}
		}

	}

}
