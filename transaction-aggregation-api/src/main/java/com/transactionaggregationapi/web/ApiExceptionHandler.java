package com.transactionaggregationapi.web;

import java.util.List;
import java.util.stream.Stream;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * Writes errors as RFC 9457 problem details. It takes the place of Spring Boot's own
 * problem-details handler and keeps its behaviour, except that a request body that fails
 * validation lists every error, e.g.
 * {@code "errors": ["customerId: must not be blank", "to: must be after from"]}. Only
 * field names and constraint messages are reported, never the rejected values, so an
 * error can't repeat an identifier that was sent.
 */
@RestControllerAdvice
class ApiExceptionHandler extends ResponseEntityExceptionHandler {

	@Override
	protected ResponseEntity<Object> handleMethodArgumentNotValid(final MethodArgumentNotValidException ex,
			final HttpHeaders headers, final HttpStatusCode status, final WebRequest request) {
		List<String> errors = Stream
			.concat(ex.getBindingResult()
				.getFieldErrors()
				.stream()
				.map((error) -> error.getField() + ": " + error.getDefaultMessage()),
					ex.getBindingResult().getGlobalErrors().stream().map((error) -> error.getDefaultMessage()))
			.sorted()
			.toList();
		ProblemDetail body = ex.getBody();
		body.setDetail("Invalid request: " + String.join("; ", errors));
		body.setProperty("errors", errors);
		return handleExceptionInternal(ex, body, headers, status, request);
	}

}
