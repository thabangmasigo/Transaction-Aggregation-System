package com.transactionaggregation.gateway;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * The only way in for users: signs them in with Keycloak, serves the demo UI, and proxies
 * the APIs ({@code /api/v1/files/**} to the worker, {@code /api/v1/transactions/**} to
 * the API) with the user's access token. Unauthenticated API calls get 401; pages
 * redirect to the login.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class GatewayApplication {

	public static void main(final String[] args) {
		SpringApplication.run(GatewayApplication.class, args);
	}

}
