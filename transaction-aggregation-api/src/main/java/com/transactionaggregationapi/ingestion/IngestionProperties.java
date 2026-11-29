package com.transactionaggregationapi.ingestion;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("transaction-aggregation.ingestion")
public record IngestionProperties(@DefaultValue("1000") int maxBatchSize) {

}
