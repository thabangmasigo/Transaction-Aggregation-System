package com.transactionaggregation.ingestion.events;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import com.transactionaggregation.ingestion.WorkerProperties;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.stereotype.Component;

/** Publishes {@link BadTransaction}s, keyed like the original event so they land in the same order per key. */
@Component
public class BadTransactionPublisher {

	private final KafkaTemplate<String, String> kafkaTemplate;

	private final JsonMapper jsonMapper;

	private final String topic;

	BadTransactionPublisher(KafkaTemplate<String, String> kafkaTemplate, JsonMapper jsonMapper,
			WorkerProperties properties) {
		this.kafkaTemplate = kafkaTemplate;
		this.jsonMapper = jsonMapper;
		this.topic = properties.topics().badTransactions().name();
	}

	public CompletableFuture<SendResult<String, String>> publish(ConsumerRecord<String, String> event,
			BadTransaction.Reason reason, String transactionId, List<String> errors) {
		BadTransaction bad = new BadTransaction(reason, errors, transactionId, event.topic(), event.partition(),
				event.offset(), event.value());
		return this.kafkaTemplate.send(this.topic, event.key(), this.jsonMapper.writeValueAsString(bad));
	}

}
