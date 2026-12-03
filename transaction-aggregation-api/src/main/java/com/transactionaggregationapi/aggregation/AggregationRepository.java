package com.transactionaggregationapi.aggregation;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import com.transactionaggregationapi.aggregation.api.AggregationResponse.Group;
import lombok.AllArgsConstructor;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Computes aggregates at query time from the {@code transactions} table. The SQL is
 * assembled only from {@link Dimension} fragments and fixed text; every caller-supplied
 * value is a bind parameter.
 */
@Repository
@AllArgsConstructor
class AggregationRepository {

	private static final int AMOUNT_SCALE = 4;

	private final NamedParameterJdbcTemplate jdbc;

	Page aggregate(final AggregationQuery query) {
		Statement statement = statement(query);
		long[] totalGroups = { -1 };
		List<Group> groups = this.jdbc.query(statement.sql(), statement.params(), (rs, rowNum) -> {
			totalGroups[0] = rs.getLong("total_groups");
			return group(rs, query.groupBy());
		});
		if (totalGroups[0] < 0) {
			// No rows on this page: either nothing matched or the page is past the end.
			totalGroups[0] = (query.page() == 0) ? 0 : countGroups(statement);
		}
		return new Page(groups, totalGroups[0]);
	}

	private long countGroups(final Statement statement) {
		Long count = this.jdbc.queryForObject("SELECT COUNT(*) FROM (" + statement.groupedSql() + ") g",
				statement.params(), Long.class);
		return (count != null) ? count : 0;
	}

	// TODO need to better understand this implementation especially group count vs
	// pagination, may be inneficient
	static Statement statement(final AggregationQuery query) {
		MapSqlParameterSource params = new MapSqlParameterSource().addValue("customerId", query.customerId())
			.addValue("from", query.from())
			.addValue("to", query.to())
			.addValue("size", query.size())
			.addValue("offset", (long) query.page() * query.size());
		if (query.groupBy().stream().anyMatch(Dimension::isTimeBucket)) {
			params.addValue("timeZone", query.timeZone().getId());
		}
		StringBuilder where = new StringBuilder(
				"customer_id = :customerId AND transaction_timestamp >= :from AND transaction_timestamp < :to");
		AggregationQuery.Filters filters = query.filters();
		in(where, params, "account_number", "accountNumbers", filters.accountNumbers());
		in(where, params, "account_type", "accountTypes", names(filters.accountTypes()));
		in(where, params, "transaction_type", "transactionTypes", names(filters.transactionTypes()));
		in(where, params, "direction", "directions", names(filters.directions()));
		in(where, params, "channel", "channels", names(filters.channels()));
		in(where, params, "currency", "currencies", filters.currencies());

		List<Dimension> groupBy = query.groupBy();
		String dimensions = IntStream.range(0, groupBy.size())
			.mapToObj((i) -> groupBy.get(i).sql() + " AS d" + i)
			.collect(Collectors.joining(", "));
		// Positional references: a dimension that uses :timeZone binds a new placeholder
		// each time it appears, so
		// repeating the expression in GROUP BY would not be recognised by PostgreSQL as
		// the same expression.
		String ordinals = IntStream.rangeClosed(1, groupBy.size())
			.mapToObj(Integer::toString)
			.collect(Collectors.joining(", "));
		String grouped = """
				SELECT %s,
				    COUNT(*) AS count,
				    COUNT(*) FILTER (WHERE direction = 'DEBIT') AS debit_count,
				    COUNT(*) FILTER (WHERE direction = 'CREDIT') AS credit_count,
				    COALESCE(SUM(amount) FILTER (WHERE direction = 'DEBIT'), 0) AS debit_total,
				    COALESCE(SUM(amount) FILTER (WHERE direction = 'CREDIT'), 0) AS credit_total,
				    MIN(amount) AS min_amount,
				    MAX(amount) AS max_amount,
				    AVG(amount) AS average_amount
				FROM transactions
				WHERE %s
				GROUP BY %s""".formatted(dimensions, where, ordinals);
		String paged = """
				SELECT g.*, COUNT(*) OVER () AS total_groups
				FROM (%s) g
				ORDER BY %s NULLS LAST
				LIMIT :size OFFSET :offset""".formatted(grouped,
				IntStream.range(0, groupBy.size())
					.mapToObj((i) -> "d" + i)
					.collect(Collectors.joining(" NULLS LAST, ")));
		return new Statement(paged, grouped, params);
	}

	private static void in(final StringBuilder where, final MapSqlParameterSource params, final String column,
			final String param, final Collection<String> values) {
		if (!values.isEmpty()) {
			where.append(" AND ").append(column).append(" IN (:").append(param).append(')');
			params.addValue(param, values);
		}
	}

	private static List<String> names(final List<? extends Enum<?>> values) {
		return values.stream().map(Enum::name).toList();
	}

	private static Group group(final ResultSet rs, final List<Dimension> groupBy) throws SQLException {
		Map<String, Object> dimensions = new LinkedHashMap<>();
		for (int i = 0; i < groupBy.size(); i++) {
			Dimension dimension = groupBy.get(i);
			Object value = dimension.isTimeBucket() ? rs.getObject("d" + i, LocalDate.class) : rs.getString("d" + i);
			dimensions.put(dimension.key(), value);
		}
		BigDecimal debitTotal = amount(rs, "debit_total");
		BigDecimal creditTotal = amount(rs, "credit_total");
		return new Group(dimensions, rs.getLong("count"), rs.getLong("debit_count"), rs.getLong("credit_count"),
				debitTotal, creditTotal, creditTotal.subtract(debitTotal), amount(rs, "min_amount"),
				amount(rs, "max_amount"), amount(rs, "average_amount"));
	}

	private static BigDecimal amount(final ResultSet rs, final String column) throws SQLException {
		return rs.getBigDecimal(column).setScale(AMOUNT_SCALE, RoundingMode.HALF_EVEN);
	}

	record Page(List<Group> groups, long totalGroups) {

	}

	/**
	 * The aggregation query and its parameters.
	 *
	 * @param groupedSql the query without ordering and paging, for counting groups
	 */
	record Statement(String sql, String groupedSql, MapSqlParameterSource params) {

	}

}
