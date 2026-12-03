package com.transactionaggregationapi;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class TransactionAggregationApiApplication {

	public static void main(final String[] args) {
		SpringApplication.run(TransactionAggregationApiApplication.class, args);
	}

}
