package com.transactionaggregation.ingestion.source;

import java.util.List;

import com.transactionaggregation.ingestion.api.CanonicalTransaction;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.stereotype.Component;

/**
 * Transforms a source transaction event into the canonical format. Source events are JSON
 * objects with snake_case fields, as the source systems (and the transaction generator)
 * produce them. The transform only renames fields and tidies values: text is trimmed and
 * blank text becomes {@code null}, since CSV sources can't tell empty from missing.
 * Numbers are kept exactly as written. Whether a value is valid is left to the API.
 */
@Component
public class SourceTransactionMapper {

	// Floats as BigDecimal, so an amount sent as a JSON number keeps its exact digits.
	private final JsonMapper jsonMapper = JsonMapper.builder()
		.enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
		.build();

	public Result map(final String event) {
		if (event == null) {
			return new Unreadable(List.of("event has no value"));
		}
		JsonNode source;
		try {
			source = this.jsonMapper.readTree(event);
		}
		catch (JacksonException ex) {
			return new Unreadable(List.of("event is not valid JSON"));
		}
		if (source == null || !source.isObject()) {
			return new Unreadable(List.of("event must be a JSON object"));
		}
		Fields fields = new Fields(source);
		CanonicalTransaction transaction = new CanonicalTransaction(fields.text("transaction_id"),
				fields.text("source_system"), fields.text("source_reference"), fields.text("customer_id"),
				fields.text("account_number"), fields.text("account_type"), fields.text("transaction_type"),
				fields.text("direction"), fields.text("amount"), fields.text("currency"),
				fields.text("transaction_timestamp"), fields.text("channel"), fields.text("merchant_name"),
				fields.text("merchant_category_code"), fields.text("merchant_city"), fields.text("description"),
				fields.text("related_transaction_id"));
		return fields.errors.isEmpty() ? new Mapped(transaction) : new Unreadable(List.copyOf(fields.errors));
	}

	public sealed interface Result permits Mapped, Unreadable {

	}

	public record Mapped(CanonicalTransaction transaction) implements Result {

	}

	/**
	 * The event can't be turned into a transaction at all, so it's never sent to the API.
	 */
	public record Unreadable(List<String> errors) implements Result {

	}

	private static final class Fields {

		private final JsonNode source;

		private final List<String> errors = new java.util.ArrayList<>();

		Fields(final JsonNode source) {
			this.source = source;
		}

		String text(final String name) {
			JsonNode value = this.source.get(name);
			if (value == null || value.isNull()) {
				return null;
			}
			if (value.isString()) {
				String text = value.stringValue().strip();
				return text.isEmpty() ? null : text;
			}
			if (value.isNumber()) {
				return value.decimalValue().toPlainString();
			}
			if (value.isBoolean()) {
				return value.asString();
			}
			this.errors.add(name + ": must be text or a number");
			return null;
		}

	}

}
