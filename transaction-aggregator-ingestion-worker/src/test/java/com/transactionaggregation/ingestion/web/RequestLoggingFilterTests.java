package com.transactionaggregation.ingestion.web;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.assertj.core.api.Assertions.assertThat;

class RequestLoggingFilterTests {

	private final RequestLoggingFilter filter = new RequestLoggingFilter();

	@AfterEach
	void signOut() {
		SecurityContextHolder.clearContext();
	}

	@Test
	void putsTheCallersRequestIdInTheLogsWhileHandlingTheRequest() throws Exception {
		MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/files");
		request.addHeader("X-Request-Id", "from-the-gateway");

		assertThat(mdcWhileHandling(request)).containsEntry("requestId", "from-the-gateway");
		assertThat(MDC.get("requestId")).isNull();
	}

	@Test
	void makesUpARequestIdWhenTheCallersDoesNotLookLikeOne() throws Exception {
		MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/files");
		request.addHeader("X-Request-Id", "x\" INFO forged log line");

		assertThat(mdcWhileHandling(request).get("requestId")).isNotBlank().doesNotContain(" ");
	}

	@Test
	void addsTheSignedInUserInsideTheSecurityFilterChain() throws Exception {
		SecurityContextHolder.getContext()
			.setAuthentication(new TestingAuthenticationToken("9b1d-subject", null, "ROLE_user"));
		Map<String, String> mdc = new HashMap<>();
		this.filter.doFilter(new MockHttpServletRequest("GET", "/api/v1/files"), new MockHttpServletResponse(),
				(request, response) -> new RequestLoggingFilter.User().doFilter(request, response,
						(handled, ignored) -> mdc.putAll(MDC.getCopyOfContextMap())));

		assertThat(mdc).containsEntry("user", "9b1d-subject").containsKey("requestId");
		assertThat(MDC.get("user")).isNull();
	}

	@Test
	void leavesActuatorRequestsAlone() throws Exception {
		assertThat(mdcWhileHandling(new MockHttpServletRequest("GET", "/actuator/health"))).isEmpty();
	}

	private Map<String, String> mdcWhileHandling(final MockHttpServletRequest request) throws Exception {
		Map<String, String> mdc = new HashMap<>();
		this.filter.doFilter(request, new MockHttpServletResponse(), (handled, response) -> {
			if (MDC.getCopyOfContextMap() != null) {
				mdc.putAll(MDC.getCopyOfContextMap());
			}
		});
		return mdc;
	}

}
