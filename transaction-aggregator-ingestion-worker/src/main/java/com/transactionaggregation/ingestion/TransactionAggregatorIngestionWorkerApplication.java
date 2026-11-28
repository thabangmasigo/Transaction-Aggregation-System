package com.transactionaggregation.ingestion;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class TransactionAggregatorIngestionWorkerApplication {

	public static void main(String[] args) {
		SpringApplication.run(TransactionAggregatorIngestionWorkerApplication.class, args);
	}

}
