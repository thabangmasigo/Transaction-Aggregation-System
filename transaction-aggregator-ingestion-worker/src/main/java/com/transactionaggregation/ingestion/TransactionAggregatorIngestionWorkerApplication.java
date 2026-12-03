package com.transactionaggregation.ingestion;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class TransactionAggregatorIngestionWorkerApplication {

	static void main(final String[] args) {
		SpringApplication.run(TransactionAggregatorIngestionWorkerApplication.class, args);
	}

}
