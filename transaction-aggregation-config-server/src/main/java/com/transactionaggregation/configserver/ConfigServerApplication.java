package com.transactionaggregation.configserver;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.config.server.EnableConfigServer;

/**
 * Serves the services' deployment configuration: the files in config-repo/ of this
 * repository's main branch, per application and profile (Spring Cloud Config Server). The
 * services read it once, at startup.
 */
@SpringBootApplication
@EnableConfigServer
public class ConfigServerApplication {

	public static void main(final String[] args) {
		SpringApplication.run(ConfigServerApplication.class, args);
	}

}
