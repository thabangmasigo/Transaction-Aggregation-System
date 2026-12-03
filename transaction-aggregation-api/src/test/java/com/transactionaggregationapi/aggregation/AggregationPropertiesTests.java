package com.transactionaggregationapi.aggregation;

import org.junit.jupiter.api.Test;

import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.validation.autoconfigure.ValidationAutoConfiguration;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;

class AggregationPropertiesTests {

	private final ApplicationContextRunner runner = new ApplicationContextRunner()
		.withConfiguration(AutoConfigurations.of(ValidationAutoConfiguration.class))
		.withUserConfiguration(Config.class);

	@Test
	void defaultsAreValid() {
		this.runner.run((context) -> assertThat(context).hasNotFailed()
			.getBean(AggregationProperties.class)
			.satisfies((properties) -> assertThat(properties.maxPageSize()).isEqualTo(1000)));
	}

	@Test
	void failsAtStartupWhenAPageSizeIsBelowTheRequestMinimum() {
		this.runner.withPropertyValues("transaction-aggregation.aggregation.max-page-size=5")
			.run((context) -> assertThat(context).hasFailed());
		this.runner.withPropertyValues("transaction-aggregation.aggregation.default-page-size=5")
			.run((context) -> assertThat(context).hasFailed());
	}

	@Configuration(proxyBeanMethods = false)
	@EnableConfigurationProperties(AggregationProperties.class)
	static class Config {

	}

}
