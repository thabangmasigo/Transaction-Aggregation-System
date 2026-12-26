package com.transactionaggregationapi.web;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Logs each request as it comes in and its response as it goes out (status and time
 * taken), and gives every log line written while handling it the request's id: MDC
 * {@code requestId}, shown by {@code logging.pattern.correlation}. The id is the caller's
 * {@code X-Request-Id} (the gateway sends one with every request it forwards, so a
 * request can be followed from the gateway to here), or a new one. Runs before every
 * other filter. Actuator requests (health checks, metrics scrapes) aren't logged.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class RequestLoggingFilter extends OncePerRequestFilter {

	static final String REQUEST_ID_HEADER = "X-Request-Id";

	static final String REQUEST_ID = "requestId";

	/**
	 * Ids from callers are kept only if they look like one, so they can't forge log
	 * lines.
	 */
	private static final Pattern VALID_REQUEST_ID = Pattern.compile("[A-Za-z0-9._-]{1,64}");

	private static final Logger log = LoggerFactory.getLogger(RequestLoggingFilter.class);

	@Override
	protected boolean shouldNotFilter(final HttpServletRequest request) {
		return request.getRequestURI().startsWith(request.getContextPath() + "/actuator");
	}

	@Override
	protected void doFilterInternal(final HttpServletRequest request, final HttpServletResponse response,
			final FilterChain chain) throws ServletException, IOException {
		MDC.put(REQUEST_ID, requestId(request));
		long start = System.nanoTime();
		log.info("Request {} {} from {}{}", request.getMethod(), target(request), request.getRemoteAddr(),
				(request.getContentLengthLong() >= 0) ? " (" + request.getContentLengthLong() + " bytes)" : "");
		Throwable failure = null;
		try {
			chain.doFilter(request, response);
		}
		catch (IOException | ServletException | RuntimeException ex) {
			failure = ex;
			throw ex;
		}
		finally {
			long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
			int status = (failure != null) ? HttpServletResponse.SC_INTERNAL_SERVER_ERROR : response.getStatus();
			String message = "Response {} to {} {} in {} ms{}";
			Object[] arguments = { status, request.getMethod(), request.getRequestURI(), millis,
					(failure != null) ? ", failed: " + failure : "" };
			if (status >= HttpServletResponse.SC_INTERNAL_SERVER_ERROR) {
				log.warn(message, arguments);
			}
			else {
				log.info(message, arguments);
			}
			MDC.remove(REQUEST_ID);
		}
	}

	private static String requestId(final HttpServletRequest request) {
		String requestId = request.getHeader(REQUEST_ID_HEADER);
		return (requestId != null && VALID_REQUEST_ID.matcher(requestId).matches()) ? requestId
				: UUID.randomUUID().toString();
	}

	private static String target(final HttpServletRequest request) {
		return (request.getQueryString() != null) ? request.getRequestURI() + "?" + request.getQueryString()
				: request.getRequestURI();
	}

}
