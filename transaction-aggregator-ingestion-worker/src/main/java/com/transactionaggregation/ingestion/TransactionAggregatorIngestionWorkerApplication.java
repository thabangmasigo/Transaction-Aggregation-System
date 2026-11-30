package com.transactionaggregation.ingestion;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class TransactionAggregatorIngestionWorkerApplication {

	public static void main(String[] args) {
		SpringApplication.run(TransactionAggregatorIngestionWorkerApplication.class, args);
	}

}
