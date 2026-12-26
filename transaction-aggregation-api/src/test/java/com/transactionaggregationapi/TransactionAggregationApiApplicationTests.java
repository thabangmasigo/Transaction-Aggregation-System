package com.transactionaggregationapi;

import org.junit.jupiter.api.Test;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("local")
@SpringBootTest
class TransactionAggregationApiApplicationTests {

	@Test
	void contextLoads() {
	}

}
