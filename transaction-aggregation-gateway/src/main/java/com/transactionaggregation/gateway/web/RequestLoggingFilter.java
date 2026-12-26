package com.transactionaggregation.gateway.web;

import java.io.IOException;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Logs each request as it comes in and its response as it goes out (status and time
 * taken), and gives every log line written while handling it the request's context (MDC
 * {@code requestId}, and {@code user} once signed in), shown by
 * {@code logging.pattern.correlation}. The id is the caller's {@code X-Request-Id}, or a
 * new one; it goes back in the response's {@code X-Request-Id} (for a user to quote) and
 * along with the request to the worker or API, which log it too, so a request can be
 * followed through the services. Runs before every other filter, so requests that
 * security turns away are logged too; the user is added by {@link User}, inside the
 * security filter chain. Actuator requests (health checks, metrics scrapes) and the UI's
 * static assets aren't logged, and neither are the query strings of the sign-in callbacks
 * ({@code /login/**}), which carry Keycloak's one-time code.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestLoggingFilter extends OncePerRequestFilter {

	static final String REQUEST_ID_HEADER = "X-Request-Id";

	static final String REQUEST_ID = "requestId";

	static final String USER = "user";

	private static final String USER_ATTRIBUTE = RequestLoggingFilter.class.getName() + ".user";

	/**
	 * Ids from callers are kept only if they look like one, so they can't forge log
	 * lines.
	 */
	private static final Pattern VALID_REQUEST_ID = Pattern.compile("[A-Za-z0-9._-]{1,64}");

	private static final Logger log = LoggerFactory.getLogger(RequestLoggingFilter.class);

	@Override
	protected boolean shouldNotFilter(final HttpServletRequest request) {
		String path = request.getRequestURI().substring(request.getContextPath().length());
		return path.startsWith("/actuator") || path.startsWith("/assets/") || path.equals("/favicon.svg");
	}

	@Override
	protected void doFilterInternal(final HttpServletRequest request, final HttpServletResponse response,
			final FilterChain chain) throws ServletException, IOException {
		String requestId = requestId(request);
		MDC.put(REQUEST_ID, requestId);
		response.setHeader(REQUEST_ID_HEADER, requestId);
		long start = System.nanoTime();
		log.info("Request {} {} from {}{}", request.getMethod(), target(request), request.getRemoteAddr(),
				(request.getContentLengthLong() >= 0) ? " (" + request.getContentLengthLong() + " bytes)" : "");
		Throwable failure = null;
		try {
			chain.doFilter(new WithRequestId(request, requestId), response);
		}
		catch (IOException | ServletException | RuntimeException ex) {
			failure = ex;
			throw ex;
		}
		finally {
			long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
			int status = (failure != null) ? HttpServletResponse.SC_INTERNAL_SERVER_ERROR : response.getStatus();
			// The user, if one signed in, for this line too (User has taken them out
			// again).
			if (request.getAttribute(USER_ATTRIBUTE) instanceof String user) {
				MDC.put(USER, user);
			}
			String message = "Response {} to {} {} in {} ms{}";
			Object[] arguments = { status, request.getMethod(), request.getRequestURI(), millis,
					(failure != null) ? ", failed: " + failure : "" };
			if (status >= HttpServletResponse.SC_INTERNAL_SERVER_ERROR) {
				log.warn(message, arguments);
			}
			else {
				log.info(message, arguments);
			}
			MDC.remove(USER);
			MDC.remove(REQUEST_ID);
		}
	}

	private static String requestId(final HttpServletRequest request) {
		String requestId = request.getHeader(REQUEST_ID_HEADER);
		return (requestId != null && VALID_REQUEST_ID.matcher(requestId).matches()) ? requestId
				: UUID.randomUUID().toString();
	}

	private static String target(final HttpServletRequest request) {
		return (request.getQueryString() != null
				&& !request.getRequestURI().startsWith(request.getContextPath() + "/login/"))
						? request.getRequestURI() + "?" + request.getQueryString() : request.getRequestURI();
	}

	/**
	 * Adds the signed-in user (their name, Keycloak's {@code preferred_username}) to the
	 * MDC for the rest of the request and the response line. Goes in the security filter
	 * chain, after authentication.
	 */
	public static final class User extends OncePerRequestFilter {

		@Override
		protected void doFilterInternal(final HttpServletRequest request, final HttpServletResponse response,
				final FilterChain chain) throws ServletException, IOException {
			Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
			if (authentication == null || !authentication.isAuthenticated()
					|| authentication instanceof AnonymousAuthenticationToken) {
				chain.doFilter(request, response);
				return;
			}
			request.setAttribute(USER_ATTRIBUTE, authentication.getName());
			MDC.put(USER, authentication.getName());
			try {
				chain.doFilter(request, response);
			}
			finally {
				MDC.remove(USER);
			}
		}

	}

	/** The request with its id in {@code X-Request-Id}, which the gateway forwards. */
	private static final class WithRequestId extends HttpServletRequestWrapper {

		private final String requestId;

		WithRequestId(final HttpServletRequest request, final String requestId) {
			super(request);
			this.requestId = requestId;
		}

		@Override
		public String getHeader(final String name) {
			return REQUEST_ID_HEADER.equalsIgnoreCase(name) ? this.requestId : super.getHeader(name);
		}

		@Override
		public Enumeration<String> getHeaders(final String name) {
			return REQUEST_ID_HEADER.equalsIgnoreCase(name) ? Collections.enumeration(Set.of(this.requestId))
					: super.getHeaders(name);
		}

		@Override
		public Enumeration<String> getHeaderNames() {
			Set<String> names = new LinkedHashSet<>();
			for (Enumeration<String> each = super.getHeaderNames(); each.hasMoreElements();) {
				String name = each.nextElement();
				if (!REQUEST_ID_HEADER.equalsIgnoreCase(name)) {
					names.add(name);
				}
			}
			names.add(REQUEST_ID_HEADER);
			return Collections.enumeration(names);
		}

	}

}
