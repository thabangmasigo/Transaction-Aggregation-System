package com.transactionaggregation.ingestion.api;

import java.net.URI;
import java.util.List;

import com.transactionaggregation.ingestion.WorkerProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class AggregationApiClientTests {

	private static final CanonicalTransaction TRANSACTION = new CanonicalTransaction(
			"e0bd202c-54e1-4f3a-bba4-1ae0adf8f767", "CARD_SWITCH", "CS1", "CUST1", "1000002300", "CHEQUE",
			"CARD_PURCHASE", "DEBIT", "622.45", "ZAR", "2026-10-01T00:15:50.226+02:00", "POS", null, null, null, null,
			null);

	private MockRestServiceServer server;

	private AggregationApiClient client;

	@BeforeEach
	void setUp() {
		RestClient.Builder builder = RestClient.builder();
		this.server = MockRestServiceServer.bindTo(builder).build();
		WorkerProperties properties = new WorkerProperties(
				new WorkerProperties.AggregationApi(URI.create("http://api.test"), 500),
				new WorkerProperties.Topics(topic("events"), topic("bad"), topic("files"), topic("outcomes")));
		this.client = new AggregationApiClient(builder, JsonMapper.builder().build(), properties);
	}

	private static WorkerProperties.Topic topic(final String name) {
		return new WorkerProperties.Topic(name, 1, (short) 1, 1, java.time.Duration.ofDays(1));
	}

	@Test
	void sendsTheBatchAndReturnsAResultPerTransaction() {
		this.server.expect(requestTo("http://api.test/api/v1/transactions/batch"))
			.andExpect(method(HttpMethod.POST))
			.andExpect(content().json("""
					{"transactions":[{"transactionId":"e0bd202c-54e1-4f3a-bba4-1ae0adf8f767","amount":"622.45",
					 "transactionTimestamp":"2026-10-01T00:15:50.226+02:00","merchantName":null}]}"""))
			.andRespond(withSuccess(
					"""
							{"total":1,"succeeded":0,"failed":1,"results":[{"index":0,"transactionId":"e0bd202c",
							 "status":"FAILURE","outcome":"INVALID","errors":["currency: must be an ISO 4217 currency code"]}]}""",
					MediaType.APPLICATION_JSON));

		List<BatchIngestion.Result> results = this.client.ingest(List.of(TRANSACTION));

		assertThat(results).containsExactly(new BatchIngestion.Result(0, "e0bd202c", BatchIngestion.Status.FAILURE,
				"INVALID", List.of("currency: must be an ISO 4217 currency code")));
		this.server.verify();
	}

	@Test
	void successesHaveNoErrors() {
		this.server.expect(requestTo("http://api.test/api/v1/transactions/batch")).andRespond(withSuccess("""
				{"total":1,"succeeded":1,"failed":0,"results":[{"index":0,"transactionId":"e0bd202c",
				 "status":"SUCCESS","outcome":"CREATED"}]}""", MediaType.APPLICATION_JSON));

		assertThat(this.client.ingest(List.of(TRANSACTION)).getFirst().errors()).isEmpty();
	}

	@Test
	void aClientErrorRejectsTheBatch() {
		this.server.expect(requestTo("http://api.test/api/v1/transactions/batch"))
			.andRespond(withStatus(HttpStatus.BAD_REQUEST).contentType(MediaType.APPLICATION_PROBLEM_JSON)
				.body("{\"status\":400,\"detail\":\"transactions must not contain more than 1000 transactions\"}"));

		assertThatExceptionOfType(BatchRejectedException.class)
			.isThrownBy(() -> this.client.ingest(List.of(TRANSACTION)))
			.withMessage("API rejected the batch with 400: transactions must not contain more than 1000 transactions");
	}

	@Test
	void aServerErrorIsLeftToTheRetry() {
		this.server.expect(requestTo("http://api.test/api/v1/transactions/batch"))
			.andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

		assertThatExceptionOfType(HttpServerErrorException.class)
			.isThrownBy(() -> this.client.ingest(List.of(TRANSACTION)));
	}

	@Test
	void aResultCountThatDoesNotMatchTheRequestIsAnError() {
		this.server.expect(requestTo("http://api.test/api/v1/transactions/batch"))
			.andRespond(withSuccess("{\"total\":0,\"succeeded\":0,\"failed\":0,\"results\":[]}",
					MediaType.APPLICATION_JSON));

		assertThatExceptionOfType(IllegalStateException.class)
			.isThrownBy(() -> this.client.ingest(List.of(TRANSACTION)))
			.withMessage("API returned 0 results for 1 transactions");
	}

}
