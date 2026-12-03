package com.transactionaggregationapi.aggregation;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;

import com.transactionaggregationapi.ingestion.Transaction.AccountType;
import com.transactionaggregationapi.ingestion.Transaction.Channel;
import com.transactionaggregationapi.ingestion.Transaction.Direction;
import com.transactionaggregationapi.ingestion.Transaction.TransactionType;

/**
 * A validated aggregation request for one customer over the half-open range
 * {@code [from, to)}.
 *
 * @param groupBy the dimensions to group by, in order, without duplicates and always
 * ending with or containing {@link Dimension#CURRENCY}
 */
public record AggregationQuery(String customerId, OffsetDateTime from, OffsetDateTime to, List<Dimension> groupBy,
		Filters filters, ZoneId timeZone, int page, int size) {

	public AggregationQuery {
		groupBy = List.copyOf(groupBy);
		if (!groupBy.contains(Dimension.CURRENCY)) {
			throw new IllegalArgumentException("groupBy must contain CURRENCY");
		}
	}

	/**
	 * The dimensions to group by as requested, without repeats or {@code null}s, with
	 * {@link Dimension#CURRENCY} added last unless the caller already placed it.
	 */
	public static List<Dimension> withCurrency(final List<Dimension> requested) {
		LinkedHashSet<Dimension> dimensions = new LinkedHashSet<>();
		if (requested != null) {
			requested.stream().filter(Objects::nonNull).forEach(dimensions::add);
		}
		dimensions.add(Dimension.CURRENCY);
		return List.copyOf(dimensions);
	}

	/**
	 * Restrictions on which transactions are aggregated. An empty list means no
	 * restriction.
	 */
	public record Filters(List<String> accountNumbers, List<AccountType> accountTypes,
			List<TransactionType> transactionTypes, List<Direction> directions, List<Channel> channels,
			List<String> currencies) {

		public Filters {
			accountNumbers = copy(accountNumbers);
			accountTypes = copy(accountTypes);
			transactionTypes = copy(transactionTypes);
			directions = copy(directions);
			channels = copy(channels);
			currencies = copy(currencies);
		}

		public static Filters none() {
			return new Filters(null, null, null, null, null, null);
		}

		private static <T> List<T> copy(final List<T> values) {
			return (values != null) ? List.copyOf(values) : List.of();
		}

	}

}
