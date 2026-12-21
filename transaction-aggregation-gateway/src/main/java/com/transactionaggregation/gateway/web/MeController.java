package com.transactionaggregation.gateway.web;

import java.util.List;
import java.util.Map;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** The signed-in user, for the UI: who they are and their roles. */
@RestController
class MeController {

	@GetMapping("/api/me")
	Me me(@AuthenticationPrincipal final OidcUser user) {
		return new Me(user.getPreferredUsername(), user.getFullName(), realmRoles(user));
	}

	/** Keycloak's realm roles, from the ID token's {@code realm_access.roles}. */
	private static List<String> realmRoles(final OidcUser user) {
		if (!(user.getClaims().get("realm_access") instanceof Map<?, ?> realmAccess)
				|| !(realmAccess.get("roles") instanceof List<?> roles)) {
			return List.of();
		}
		return roles.stream().filter(String.class::isInstance).map(String.class::cast).sorted().toList();
	}

	/**
	 * The signed-in user.
	 *
	 * @param username their Keycloak user name
	 * @param name their full name, if known
	 * @param roles their realm roles, e.g. {@code user}, {@code admin}
	 */
	record Me(String username, String name, List<String> roles) {

	}

}
