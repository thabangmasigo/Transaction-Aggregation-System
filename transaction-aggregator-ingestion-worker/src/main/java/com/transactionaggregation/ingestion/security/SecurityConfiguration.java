package com.transactionaggregation.ingestion.security;

import java.util.Collection;
import java.util.List;
import java.util.Map;

import com.transactionaggregation.ingestion.web.RequestLoggingFilter;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;

/**
 * The file API ({@code /api/**}) needs a user's access token from Keycloak, as the
 * gateway relays it; everything else (actuator: health, metrics) stays open, as before.
 * Stateless: no sessions or cookies, so no CSRF protection is needed either. The user's
 * Keycloak realm roles become authorities {@code ROLE_<role>} (e.g. {@code ROLE_admin}).
 * Once authenticated, the user goes into the request's logs
 * ({@link RequestLoggingFilter.User}).
 */
@Configuration(proxyBeanMethods = false)
public class SecurityConfiguration {

	@Bean
	SecurityFilterChain securityFilterChain(final HttpSecurity http) throws Exception {
		http.authorizeHttpRequests(
				(requests) -> requests.requestMatchers("/api/**").authenticated().anyRequest().permitAll())
			.oauth2ResourceServer((resourceServer) -> resourceServer
				.jwt((jwt) -> jwt.jwtAuthenticationConverter(keycloakRealmRoles())))
			.sessionManagement((sessions) -> sessions.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
			.csrf((csrf) -> csrf.disable())
			.addFilterAfter(new RequestLoggingFilter.User(), AnonymousAuthenticationFilter.class);
		return http.build();
	}

	private static JwtAuthenticationConverter keycloakRealmRoles() {
		JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
		converter.setJwtGrantedAuthoritiesConverter(new RealmRoles());
		return converter;
	}

	/** Keycloak puts a user's realm roles in {@code realm_access.roles}. */
	static final class RealmRoles implements Converter<Jwt, Collection<GrantedAuthority>> {

		@Override
		public Collection<GrantedAuthority> convert(final Jwt jwt) {
			if (!(jwt.getClaims().get("realm_access") instanceof Map<?, ?> realmAccess)
					|| !(realmAccess.get("roles") instanceof List<?> roles)) {
				return List.of();
			}
			return roles.stream()
				.filter(String.class::isInstance)
				.map((role) -> (GrantedAuthority) new SimpleGrantedAuthority("ROLE_" + role))
				.toList();
		}

	}

}
