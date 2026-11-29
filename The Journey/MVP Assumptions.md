1 Million Clients total
Average: 30% client base with 1-5 transactions per day
Peak: client usage 10-20 transactions per client (pay day)


Phase 1.
Lets build a monolith modularised solution one service that will serve aggregation api traffic and be a worker that 
consumes transaction events for persistence to the database.

Why this approach? We are not happy with the worker and the API having to share the same database managing data access 
object between the two may become a pain an option is to have the worker to transformation and send create/update 
requests to the api but we will address this later.


Future things to address:
1. Consider keeping cache of customer last seen unprocessed transaction id/date that we invalidate once transaction is 
processed, this will allow us to let the client know if their data is outdated and by how many days.
2. How do we handle duplicates? consider exact vs duplicate id with different monetary entries. How do we tie this in 
with recon? Should conflict be based on transaction id only or should we also consider source system and reference even 
though transaction id is different?
3. How do we handle correction?
4. File processing, we will start off by reading a whole file in one short to simplify things, but we need to think about
the file size and how we ensure we can read in parts. e.g. if csv we probably need to have a file size limit and think 
of batch of files for one upload some file name pattern that helps identify a batch. parquet would be ideal as we can 
store a lot of data in one file and we can still query the file in parts. Favour is for parquet to save on storage cost 
but will have to consider read speeds, parquet read speed advantage is usually due to not having to read all columns, 
might be more expensive than CSV with requiring a full row of data. Still storage saving might be worth it?
5. Transaction Figerprint may lead to issues when we extend the transaction schema, fingerprints may have mismatches or 
misleading matches.
6. 

Aggregation API decisions:
1. Data access stays on plain JDBC (NamedParameterJdbcTemplate) rather than JPA entity models. Aggregates are grouped
projections, not entities, so JPA would need the Criteria API or native queries for dynamic GROUP BY anyway. Ingestion
also depends on INSERT ... ON CONFLICT DO NOTHING with per-row counts, which JPA can't express. Dynamic SQL is kept
safe by building it only from the Dimension enum's fixed fragments, with every caller value as a bind parameter. If
the SQL surface grows (more tables, joins, rollups), reconsider jOOQ for type-safe SQL generated from the Flyway schema.
2. Aggregation is per customer only and computed at query time, using the (customer_id, transaction_timestamp) index.
Platform-wide aggregation at our volume (~1.5M/day, ~20M on payday) would need rollup tables maintained on ingestion.
3. Currency is always a grouping dimension; we never sum across currencies and don't do FX conversion.
4. Reversals are counted as their own transactions by direction; they aren't netted against the original. Revisit
together with corrections (item 3 above).
5. Day/month/year buckets are evaluated in a caller-supplied IANA time zone, default Africa/Johannesburg.
6. Aggregation queries are POST /api/v1/transactions/aggregates/query with the customer id and account numbers in
the body, not the URL. TLS protects the URL in transit, but URLs are written to gateway/proxy access logs, traces and
browser history, outside our data controls (POPIA). Responses are Cache-Control: no-store. The HTTP QUERY method
(GET with a body) would fit better once it's standardised and supported.
7. Future: once authentication exists, customer-facing callers should not send customerId at all. It should come from
the authenticated token, which also stops one customer querying another. Only staff/service callers with an explicit
permission may name a customer.
8. Future: filter by opaque account references instead of raw account numbers. This needs an account reference
mapping, and request bodies must never be logged.
