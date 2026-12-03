package com.transactionaggregationapi.aggregation.api;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;

/**
 * Checks the rules of an {@link AggregationRequest} that a field annotation can't
 * express: those that compare fields ({@code to} after {@code from}) and those whose
 * limits come from configuration (range length, number of dimensions, page size, time
 * zone). Each violation is reported against the field it concerns.
 */
@Documented
@Constraint(validatedBy = AggregationRequestValidator.class)
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
public @interface ValidAggregationRequest {

	String message() default "is not a valid aggregation request";

	Class<?>[] groups() default {};

	Class<? extends Payload>[] payload() default {};

}
