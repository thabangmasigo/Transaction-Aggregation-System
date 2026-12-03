package com.transactionaggregationapi.ingestion;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Currency;
import java.util.List;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.stereotype.Component;

/**
 * Turns one item of a batch into a valid {@link Transaction}, or explains why it can't.
 * Items are read one at a time so that a single bad item fails on its own instead of
 * failing the whole batch.
 */
@Component
public class TransactionReader {

	private final JsonMapper jsonMapper;

	private final Validator validator;

	TransactionReader(final JsonMapper jsonMapper, final Validator validator) {
		this.jsonMapper = jsonMapper;
		this.validator = validator;
	}

	Result read(final JsonNode item) {
		if (item == null || !item.isObject()) {
			return new Invalid(null, List.of("transaction must be a JSON object"));
		}
		String transactionId = rawTransactionId(item);
		Transaction transaction;
		try {
			transaction = this.jsonMapper.treeToValue(item, Transaction.class);
		}
		catch (JacksonException ex) {
			return new Invalid(transactionId, List.of(describe(ex)));
		}
		List<String> errors = new ArrayList<>(this.validator.validate(transaction)
			.stream()
			.sorted(Comparator.comparing((ConstraintViolation<Transaction> v) -> v.getPropertyPath().toString()))
			.map((v) -> v.getPropertyPath() + ": " + v.getMessage())
			.toList());
		if (errors.isEmpty()) {
			checkCurrencyAndAmount(transaction, errors);
			if (transaction.transactionType() == Transaction.TransactionType.REVERSAL
					&& transaction.relatedTransactionId() == null) {
				errors.add("relatedTransactionId: is required for a REVERSAL");
			}
		}
		return errors.isEmpty() ? new Valid(transaction) : new Invalid(transactionId, errors);
	}

	private static void checkCurrencyAndAmount(final Transaction transaction, final List<String> errors) {
		Currency currency;
		try {
			currency = Currency.getInstance(transaction.currency());
		}
		catch (IllegalArgumentException ex) {
			errors.add("currency: must be an ISO 4217 currency code");
			return;
		}
		int minorUnits = currency.getDefaultFractionDigits();
		if (minorUnits >= 0 && transaction.amount().stripTrailingZeros().scale() > minorUnits) {
			errors.add("amount: must have at most %d decimal places for %s".formatted(minorUnits, currency));
		}
	}

	private static String rawTransactionId(final JsonNode item) {
		JsonNode id = item.get("transactionId");
		return (id != null && id.isString()) ? id.stringValue() : null;
	}

	private static String describe(final JacksonException ex) {
		String field = ex.getPath()
			.stream()
			.map((reference) -> (reference.getPropertyName() != null) ? reference.getPropertyName()
					: "[" + reference.getIndex() + "]")
			.reduce((a, b) -> a + "." + b)
			.orElse("transaction");
		return field + ": has an invalid value";
	}

	sealed interface Result permits Valid, Invalid {

	}

	record Valid(Transaction transaction) implements Result {

	}

	record Invalid(String transactionId, List<String> errors) implements Result {

	}

}
