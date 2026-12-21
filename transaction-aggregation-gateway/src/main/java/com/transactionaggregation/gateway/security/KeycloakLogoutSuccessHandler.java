package com.transactionaggregation.gateway.security;

import java.io.IOException;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.web.authentication.logout.LogoutSuccessHandler;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * After the gateway's own session ends, sends the browser to Keycloak to end the user's
 * Keycloak session too, and back to the UI from there (OpenID Connect RP-initiated
 * logout). Spring Security's own handler for this needs Keycloak's discovery document,
 * which the gateway doesn't load: it reaches Keycloak by an internal name, while browsers
 * use a public one.
 */
class KeycloakLogoutSuccessHandler implements LogoutSuccessHandler {

	private final KeycloakProperties keycloak;

	private final ClientRegistrationRepository registrations;

	KeycloakLogoutSuccessHandler(final KeycloakProperties keycloak, final ClientRegistrationRepository registrations) {
		this.keycloak = keycloak;
		this.registrations = registrations;
	}

	@Override
	public void onLogoutSuccess(final HttpServletRequest request, final HttpServletResponse response,
			final Authentication authentication) throws IOException {
		String home = ServletUriComponentsBuilder.fromContextPath(request).path("/").build().toUriString();
		UriComponentsBuilder logout = UriComponentsBuilder.fromUri(this.keycloak.endSessionUri())
			.queryParam("post_logout_redirect_uri", home);
		if (authentication instanceof OAuth2AuthenticationToken token
				&& token.getPrincipal() instanceof OidcUser user) {
			ClientRegistration registration = this.registrations
				.findByRegistrationId(token.getAuthorizedClientRegistrationId());
			if (registration != null) {
				logout.queryParam("client_id", registration.getClientId());
			}
			logout.queryParam("id_token_hint", user.getIdToken().getTokenValue());
		}
		String location = logout.encode().build().toUriString();
		if (wantsJson(request)) {
			// The UI signs out with fetch, which can't follow a redirect to another
			// origin: it gets where to go instead, and goes there itself.
			response.setStatus(HttpServletResponse.SC_OK);
			response.setContentType(MediaType.APPLICATION_JSON_VALUE);
			response.getWriter().write(JsonMapper.shared().writeValueAsString(Map.of("location", location)));
			return;
		}
		response.sendRedirect(location);
	}

	private static boolean wantsJson(final HttpServletRequest request) {
		String accept = request.getHeader(HttpHeaders.ACCEPT);
		return accept != null && MediaType.parseMediaTypes(accept)
			.stream()
			.anyMatch((type) -> type.isCompatibleWith(MediaType.APPLICATION_JSON) && !type.isWildcardType());
	}

}
