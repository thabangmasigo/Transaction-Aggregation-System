package com.transactionaggregationapi.web;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

class RequestLoggingFilterTests {

	private final RequestLoggingFilter filter = new RequestLoggingFilter();

	@Test
	void putsTheCallersRequestIdInTheLogsWhileHandlingTheRequest() throws Exception {
		MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/transactions/batch");
		request.addHeader("X-Request-Id", "from-the-gateway");

		assertThat(mdcWhileHandling(request)).containsEntry("requestId", "from-the-gateway");
		assertThat(MDC.get("requestId")).isNull();
	}

	@Test
	void makesUpARequestIdWhenTheCallersDoesNotLookLikeOne() throws Exception {
		MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/transactions/batch");
		request.addHeader("X-Request-Id", "x\" INFO forged log line");

		assertThat(mdcWhileHandling(request).get("requestId")).isNotBlank().doesNotContain(" ");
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
