package com.transactionaggregation.gateway.security;

import com.transactionaggregation.gateway.web.RequestLoggingFilter;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;

/**
 * Who may do what at the gateway:
 * <ul>
 * <li>Everything needs a signed-in user, except health checks and the UI's static assets.
 * Signing in is Keycloak's login page (OpenID Connect, authorization code); the user's
 * tokens stay on the server, in the session, and the browser gets only a session cookie
 * (HttpOnly).</li>
 * <li>Unauthenticated API calls ({@code /api/**}) get 401, for the UI to send the user to
 * the login; other requests are redirected there.</li>
 * <li>Changes (POST and the like) need the CSRF token: the UI reads it from the
 * {@code XSRF-TOKEN} cookie and sends it as the {@code X-XSRF-TOKEN} header.</li>
 * <li>Signing out ({@code POST /logout}) ends the Keycloak session too.</li>
 * <li>Once signed in, the user goes into the request's logs
 * ({@link RequestLoggingFilter.User}).</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
class SecurityConfiguration {

	@Bean
	SecurityFilterChain securityFilterChain(final HttpSecurity http, final KeycloakProperties keycloak,
			final ClientRegistrationRepository registrations) throws Exception {
		http.authorizeHttpRequests((requests) -> requests
			.requestMatchers("/actuator/health", "/actuator/health/**", "/actuator/info", "/actuator/prometheus")
			.permitAll()
			.requestMatchers("/assets/**", "/favicon.svg", "/error")
			.permitAll()
			.anyRequest()
			.authenticated())
			.oauth2Login(Customizer.withDefaults())
			.logout((logout) -> logout.logoutSuccessHandler(new KeycloakLogoutSuccessHandler(keycloak, registrations)))
			.csrf((csrf) -> csrf.spa())
			.exceptionHandling((exceptions) -> exceptions.defaultAuthenticationEntryPointFor(
					new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED),
					PathPatternRequestMatcher.withDefaults().matcher("/api/**")))
			.addFilterAfter(new RequestLoggingFilter.User(), AnonymousAuthenticationFilter.class);
		return http.build();
	}

}
