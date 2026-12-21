package com.transactionaggregation.gateway.security;

import java.net.URI;

import jakarta.validation.constraints.NotNull;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Keycloak as the browser sees it.
 *
 * @param endSessionUri where signing out sends the browser, so the Keycloak session ends
 * too (OpenID Connect RP-initiated logout)
 */
@Validated
@ConfigurationProperties("gateway.keycloak")
public record KeycloakProperties(@NotNull URI endSessionUri) {

}
