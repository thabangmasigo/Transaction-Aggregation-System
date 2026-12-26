package com.transactionaggregation.gateway;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.OidcLoginRequestPostProcessor;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oidcLogin;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("local")
@SpringBootTest(properties = {
		// Actuator on the main port, so MockMvc reaches it too.
		"management.server.port=", "spring.security.oauth2.client.registration.keycloak.client-secret=test-secret",
		"gateway.keycloak.end-session-uri=https://login.test/realms/demo/protocol/openid-connect/logout" })
@AutoConfigureMockMvc
class GatewayTests {

	/** Stands in for the worker, recording the requests the gateway forwards. */
	private static final HttpServer worker = startWorker();

	private static final List<Headers> forwarded = new CopyOnWriteArrayList<>();

	@Autowired
	private MockMvc mvc;

	@Autowired
	private ClientRegistrationRepository registrations;

	@DynamicPropertySource
	static void routes(final DynamicPropertyRegistry registry) {
		registry.add("WORKER_URL", () -> "http://localhost:" + worker.getAddress().getPort());
	}

	@AfterAll
	static void stopWorker() {
		worker.stop(0);
	}

	@BeforeEach
	void setUp() {
		forwarded.clear();
	}

	@Test
	void answersUnauthenticatedApiCallsWith401() throws Exception {
		this.mvc.perform(get("/api/v1/files")).andExpect(status().isUnauthorized());
		this.mvc.perform(get("/api/me")).andExpect(status().isUnauthorized());
		assertThat(forwarded).isEmpty();
	}

	@Test
	void sendsUnauthenticatedPageRequestsToTheLogin() throws Exception {
		// As a browser navigates: asking for a page.
		this.mvc.perform(get("/files").accept(MediaType.TEXT_HTML))
			.andExpect(status().is3xxRedirection())
			.andExpect(header().string("Location", endsWith("/oauth2/authorization/keycloak")));
	}

	@Test
	void keepsHealthChecksOpen() throws Exception {
		this.mvc.perform(get("/actuator/health")).andExpect(status().isOk());
	}

	@Test
	void tellsTheUiWhoIsSignedIn() throws Exception {
		this.mvc.perform(get("/api/me").with(user()))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.username").value("demo"))
			.andExpect(jsonPath("$.name").value("Demo User"))
			.andExpect(jsonPath("$.roles[0]").value("admin"))
			.andExpect(jsonPath("$.roles[1]").value("user"));
	}

	@Test
	void relaysTheUsersAccessTokenToTheWorkerButNotTheirCookies() throws Exception {
		this.mvc.perform(get("/api/v1/files").param("page", "0").with(user()).header("Cookie", "SESSION=abc"))
			.andExpect(status().isOk())
			.andExpect(content().json("{\"files\":[]}"));

		assertThat(forwarded).hasSize(1);
		// The access token of the user's session (the test's is a placeholder value).
		assertThat(forwarded.getFirst().getFirst("Authorization")).startsWith("Bearer ").hasSizeGreaterThan(7);
		assertThat(forwarded.getFirst().containsKey("Cookie")).isFalse();
	}

	@Test
	void givesEachRequestAnIdAndSendsItAlong() throws Exception {
		String requestId = this.mvc.perform(get("/api/v1/files").with(user()))
			.andExpect(status().isOk())
			.andReturn()
			.getResponse()
			.getHeader("X-Request-Id");

		assertThat(requestId).isNotBlank();
		assertThat(forwarded.getFirst().get("X-Request-Id")).containsExactly(requestId);
	}

	@Test
	void keepsTheCallersRequestIdOnlyIfItLooksLikeOne() throws Exception {
		this.mvc.perform(get("/api/v1/files").with(user()).header("X-Request-Id", "from-the-caller.1"))
			.andExpect(header().string("X-Request-Id", "from-the-caller.1"));
		assertThat(forwarded.getFirst().get("X-Request-Id")).containsExactly("from-the-caller.1");

		String forged = this.mvc
			.perform(get("/api/v1/files").with(user()).header("X-Request-Id", "x\" INFO forged log line"))
			.andReturn()
			.getResponse()
			.getHeader("X-Request-Id");
		assertThat(forged).isNotBlank().doesNotContain(" ");
		assertThat(forwarded.get(1).get("X-Request-Id")).containsExactly(forged);
	}

	@Test
	void needsTheCsrfTokenForChanges() throws Exception {
		this.mvc.perform(post("/api/v1/files/f1/cancel").with(user())).andExpect(status().isForbidden());
		assertThat(forwarded).isEmpty();

		this.mvc.perform(post("/api/v1/files/f1/cancel").with(user()).with(xsrf())).andExpect(status().isOk());
		assertThat(forwarded).hasSize(1);
	}

	@Test
	void signingOutEndsTheKeycloakSessionToo() throws Exception {
		this.mvc.perform(post("/logout").with(user()).with(xsrf()))
			.andExpect(status().is3xxRedirection())
			.andExpect(header().string("Location",
					allOf(startsWith("https://login.test/realms/demo/protocol/openid-connect/logout?"),
							containsString("client_id=gateway"), containsString("id_token_hint="),
							containsString("post_logout_redirect_uri=http://localhost/"))));
	}

	@Test
	void signingOutFromTheUiSaysWhereToEndTheKeycloakSession() throws Exception {
		this.mvc.perform(
				post("/logout").with(user()).with(xsrf()).header(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.location",
					allOf(startsWith("https://login.test/realms/demo/protocol/openid-connect/logout?"),
							containsString("id_token_hint="))));
	}

	/**
	 * The CSRF token as the UI sends it: the XSRF-TOKEN cookie's value, back in a header.
	 * (Spring Security's csrf() would replace the token repository for the whole
	 * context.)
	 */
	private static RequestPostProcessor xsrf() {
		String token = UUID.randomUUID().toString();
		return (request) -> {
			request.setCookies(new Cookie("XSRF-TOKEN", token));
			request.addHeader("X-XSRF-TOKEN", token);
			return request;
		};
	}

	private OidcLoginRequestPostProcessor user() {
		return oidcLogin().clientRegistration(this.registrations.findByRegistrationId("keycloak"))
			.idToken((token) -> token.claim("preferred_username", "demo")
				.claim("name", "Demo User")
				.claim("realm_access", Map.of("roles", List.of("user", "admin"))));
	}

	private static HttpServer startWorker() {
		try {
			HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
			server.createContext("/", (exchange) -> {
				forwarded.add(exchange.getRequestHeaders());
				byte[] body = "{\"files\":[]}".getBytes(StandardCharsets.UTF_8);
				exchange.getResponseHeaders().add("Content-Type", "application/json");
				exchange.sendResponseHeaders(200, body.length);
				try (OutputStream output = exchange.getResponseBody()) {
					output.write(body);
				}
			});
			server.start();
			return server;
		}
		catch (IOException ex) {
			throw new IllegalStateException(ex);
		}
	}

}
