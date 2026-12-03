package com.transactionaggregationapi.aggregation.api;

import java.time.Duration;
import java.time.ZoneId;

import com.transactionaggregationapi.aggregation.AggregationProperties;
import com.transactionaggregationapi.aggregation.AggregationQuery;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

/**
 * Validates {@link ValidAggregationRequest}. Created by Spring's constraint validator
 * factory, so the configured limits are injected. Messages are plain text built from
 * configuration, never from request values, so an error can't repeat an identifier that
 * was sent.
 */
class AggregationRequestValidator implements ConstraintValidator<ValidAggregationRequest, AggregationRequest> {

	private final AggregationProperties properties;

	AggregationRequestValidator(final AggregationProperties properties) {
		this.properties = properties;
	}

	@Override
	public boolean isValid(final AggregationRequest request, final ConstraintValidatorContext context) {
		if (request == null) {
			return true;
		}
		context.disableDefaultConstraintViolation();
		Violations violations = new Violations(context);
		// Missing from/to are reported by @NotNull on the fields.
		if (request.from() != null && request.to() != null) {
			if (!request.to().isAfter(request.from())) {
				violations.add("to", "must be after from");
			}
			else if (Duration.between(request.from(), request.to())
				.compareTo(Duration.ofDays(this.properties.maxRangeDays())) > 0) {
				violations.add("to", "must not be more than " + this.properties.maxRangeDays() + " days after from");
			}
		}
		if (request.groupBy() != null) {
			// The implicit currency doesn't count towards the limit.
			int requested = AggregationQuery.withCurrency(request.groupBy()).size() - 1;
			if (requested > this.properties.maxDimensions()) {
				violations.add("groupBy", "must not contain more than " + this.properties.maxDimensions()
						+ " dimensions besides CURRENCY");
			}
		}
		// Region ids only: PostgreSQL reads POSIX-style offsets such as "+02:00" with the
		// sign inverted.
		if (request.timeZone() != null && !ZoneId.getAvailableZoneIds().contains(request.timeZone())) {
			violations.add("timeZone", "must be an IANA time zone id such as Africa/Johannesburg");
		}
		if (request.size() != null && request.size() > this.properties.maxPageSize()) {
			violations.add("size", "must be less than or equal to " + this.properties.maxPageSize());
		}
		return violations.none();
	}

	private static final class Violations {

		private final ConstraintValidatorContext context;

		private boolean found;

		Violations(final ConstraintValidatorContext context) {
			this.context = context;
		}

		void add(final String field, final String message) {
			// Escape so the validator's message interpolation treats the text literally.
			String literal = message.replace("\\", "\\\\").replace("{", "\\{").replace("}", "\\}").replace("$", "\\$");
			this.context.buildConstraintViolationWithTemplate(literal).addPropertyNode(field).addConstraintViolation();
			this.found = true;
		}

		boolean none() {
			return !this.found;
		}

	}

}
