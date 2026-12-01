# Transaction-Aggregation-System
A proof of concept for a transaction aggregation system

## Services

| Service | Port | Role |
|---|---|---|
| `transaction-aggregation-api` | 8080 (API), 8090 (actuator) | Stores transactions and serves aggregate queries; the only service with database access (PostgreSQL) |
| `transaction-aggregator-ingestion-worker` | 8081 (actuator only) | Worker: consumes transaction events from Kafka, transforms them and sends them to the API for storage |
| `postgres` | 5432 | Transaction storage (accessed only through the API) |
| `kafka` | 9092 (host), 29092 (in-network) | Transaction events (KRaft, single node) |

Both services are Spring Boot 4.1 on Java 25.

Test data: `transaction-generator/` generates synthetic transactions to a file, see its [README](transaction-generator/README.md).
To run a file through the whole pipeline, publish it to Kafka with the temporary
`transaction-generator/publish_to_kafka.py` (see [Ingestion worker](#ingestion-worker)).

## Running

```sh
docker compose up -d --build
```

Health checks: `http://localhost:8090/actuator/health` (API) and `http://localhost:8081/actuator/health` (worker).
Dashboards and alerts: see [Observability](#observability).

To run a service from the IDE instead, start only the infrastructure (`docker compose up -d postgres kafka`); the defaults in each `application.yml` point at `localhost`.

Tests use Testcontainers, so they need Docker. Without a local JDK 25 they can be run in a container:

```sh
cd transaction-aggregation-api
docker run --rm -v "$PWD":/workspace -w /workspace -v tas-m2:/root/.m2 \
  -v /var/run/docker.sock:/var/run/docker.sock \
  -e TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal -e TESTCONTAINERS_RYUK_DISABLED=true \
  eclipse-temurin:25-jdk ./mvnw -B test
```

## Observability

| | URL | |
|---|---|---|
| Grafana | http://localhost:3000 | "Transaction Aggregation" dashboard (anonymous view; admin/admin to edit) |
| Prometheus | http://localhost:9090 | Metrics, alert rules and their state (`/alerts`) |
| Alertmanager | http://localhost:9093 | Firing alerts; no notification receiver configured locally |

Config is in `observability/`. Each service exposes `/actuator/prometheus` and `/actuator/health` on its management
port (API 8090, worker 8081), never on the public API port.

**Health.** `/actuator/health` lists its components: the API needs its database (`db`), the worker needs Kafka
reachable with its listener running (`kafka`). These are in the readiness group only, so a lost dependency takes an
instance out of traffic without restarting it. blackbox-exporter probes both endpoints, so Prometheus sees a service
that is running but unhealthy, not just one that is down.

**Metrics** (beyond JVM, HTTP, database pool and Kafka client metrics):

| Metric | From | Meaning |
|---|---|---|
| `kafka_consumergroup_lag` | kafka-exporter | Events waiting per partition, as the broker sees it (still reported when the worker is down) |
| `ingestion_events_total{outcome}` | worker | Events by outcome: `created`, `duplicate`, `unreadable`, `invalid`, `conflict`, `rejected` |
| `ingestion_retries_total` | worker | Failed attempts at a poll that will be retried (API or Kafka unavailable) |
| `ingestion_last_success_seconds` | worker | When a poll last completed (Unix time) |
| `ingestion_transactions_total{outcome}` | API | Transactions by outcome, counted after commit |
| `ingestion_batch_size` | API | Transactions per ingestion request |

**Alerts** (`observability/prometheus/alerts.yml`; `critical` pages, `warning` waits for working hours):

| Alert | Severity | Fires when |
|---|---|---|
| `ServiceDown` | critical | A service doesn't answer scrapes for 1 minute |
| `ServiceUnhealthy` | critical | A health endpoint isn't 200 for 2 minutes |
| `ConsumerLagBehind` | warning | Clearing the backlog at the current pace would take over 1 minute, for 5 minutes |
| `ConsumerLagCritical` | critical | ... over 15 minutes, for 10 minutes |
| `IngestionStalled` | critical | Events are waiting but no poll has completed for 5 minutes |
| `IngestionRetrying` | warning | The worker has been retrying for about 5 minutes |
| `BatchRejected` | critical | The API rejected whole batches (worker/API contract mismatch) |
| `BadTransactionRateHigh` | warning | Over 2% of events can't be stored, for 15 minutes (usual: ~0.5%) |
| `TransactionConflicts` | warning | Any transaction conflicts with a stored one (needs reconciliation) |
| `ApiErrorRateHigh` | critical | Over 1% of API requests fail with a 5xx, for 5 minutes |
| `ApiLatencyHigh` | warning | An endpoint's p95 is over 500 ms, for 10 minutes |
| `DatabasePoolSaturated` | warning | Requests wait for a database connection, for 5 minutes |
| `JvmMemoryPressure` | warning | Over 90% of the heap stays in use after GC, for 10 minutes |

Lag is alerted on as time ("how long to catch up at the current pace"), not as a count of events, so the
thresholds hold at both quiet and payday volumes. The rules have unit tests:

```sh
docker run --rm --entrypoint promtool -v "$PWD/observability/prometheus:/etc/prometheus:ro" \
  prom/prometheus:v3.1.0 test rules /etc/prometheus/alerts.test.yml
```

To get notified, add a receiver (Slack, PagerDuty, ...) in `observability/alertmanager/alertmanager.yml`; the file
shows how.

## Ingestion worker

The worker consumes source transaction events from `transaction-events`, transforms them to the canonical format and
sends them to `POST /api/v1/transactions/batch`, one Kafka poll at a time (up to 500 events, `KAFKA_MAX_POLL_RECORDS`;
split into API batches of `AGGREGATION_API_BATCH_SIZE`).

- **Events** are JSON objects with the source's snake_case fields (`transaction_id`, `amount`, ...), keyed by
  `customer_id`. The transform renames fields, trims text and treats blank as missing. It doesn't validate: the API
  is the single judge of a valid transaction.
- **Every event is either stored or put on `bad-transactions`** before its offset is committed. A bad transaction
  carries the `reason` (`UNREADABLE`, `INVALID`, `CONFLICT`, `REJECTED`), the `errors`, the source
  topic/partition/offset and the original event unchanged, so it can be fixed and replayed.
- **When the API or Kafka is unavailable** (connection failure, 5xx), the poll is retried with backoff (1s doubling to
  30s) until it succeeds; nothing is skipped. This is safe because the API stores idempotently. Delivery is at least
  once, so after a retry a bad transaction can appear twice; the source offset identifies repeats.
- Logs carry counts and Kafka coordinates only, never transaction content.

### Topics

This system owns both topics, and the worker defines them (`TopicConfiguration`, settings under
`transaction-aggregator.topics` in its `application.yml`). On startup, before consuming, it creates a missing topic,
adds partitions when the definition has more, and updates changed settings such as retention. It refuses to start if
it can't. The broker's auto-creation is off, so no other client can create a topic by accident.

| Topic | Partitions | Retention | Env prefix |
|---|---|---|---|
| `transaction-events` | 6 | 7 days (replay window) | `TOPIC_TRANSACTION_EVENTS_` |
| `bad-transactions` | 3 | 30 days (investigate and replay) | `TOPIC_BAD_TRANSACTIONS_` |

Each topic takes `_PARTITIONS`, `_REPLICAS`, `_MIN_ISR` and `_RETENTION` (e.g. `TOPIC_BAD_TRANSACTIONS_RETENTION=90d`).
Replicas and min in-sync replicas default to 1 for the single local broker; production needs at least 3 and 2.
Partitions can only grow: a topic with more partitions than its definition is left as it is (and logged). Adding
partitions moves keys to other partitions, so a customer's in-flight events may briefly be consumed out of order.
The replication factor of an existing topic is never changed.

Publishing a generated file (temporary stand-in for the source systems; standard library only, it pipes into the
Kafka container's console producer):

```sh
docker compose up -d --build
python3 transaction-generator/publish_to_kafka.py transaction-generator/output/transactions_2026-10-01_2026-10-31.csv
python3 transaction-generator/publish_to_kafka.py <file> --limit 100      # first 100 records only
python3 transaction-generator/publish_to_kafka.py <file> --dry-run | head # print instead of publishing
```

Reconciling a run against the generator's `.summary.json`:

```sh
docker compose exec postgres psql -U transactions -d transactions \
  -c "select currency, direction, count(*), sum(amount) from transactions group by 1, 2 order by 1, 2"
docker compose exec kafka /opt/kafka/bin/kafka-get-offsets.sh --bootstrap-server localhost:9092 --topic bad-transactions
```

With the default generator output, the stored rows match `clean_unique_records` and the per-currency totals, and
`bad-transactions` holds one event per malformed record.

## Transaction ingestion

`POST /api/v1/transactions/batch` stores a batch of transactions (at most 1000, `INGESTION_MAX_BATCH_SIZE`) in
the canonical format and returns an outcome per transaction, in request order.

```json
{
  "transactions": [
    {
      "transactionId": "e0bd202c-54e1-4f3a-bba4-1ae0adf8f767",
      "sourceSystem": "CARD_SWITCH",
      "sourceReference": "CS000000000078",
      "customerId": "CUST00000231",
      "accountNumber": "1000002300",
      "accountType": "CHEQUE",
      "transactionType": "CARD_PURCHASE",
      "direction": "DEBIT",
      "amount": "622.45",
      "currency": "ZAR",
      "transactionTimestamp": "2026-10-01T00:15:50.226+02:00",
      "channel": "POS",
      "merchantName": "Kwela Supermarket",
      "merchantCategoryCode": "5411",
      "merchantCity": "Durban",
      "description": "KWELA SUPERMARKET DURBAN",
      "relatedTransactionId": null
    }
  ]
}
```

```json
{
  "total": 3, "succeeded": 2, "failed": 1,
  "results": [
    { "index": 0, "transactionId": "e0bd202c-…", "status": "SUCCESS", "outcome": "CREATED" },
    { "index": 1, "transactionId": "23f47a55-…", "status": "SUCCESS", "outcome": "DUPLICATE" },
    { "index": 2, "transactionId": "08f61b3f-…", "status": "FAILURE", "outcome": "INVALID",
      "errors": ["currency: must be an ISO 4217 currency code"] }
  ]
}
```

| Outcome | Status | Meaning |
|---|---|---|
| `CREATED` | SUCCESS | Stored for the first time |
| `DUPLICATE` | SUCCESS | Already stored with identical content; resending is safe |
| `INVALID` | FAILURE | Failed validation (see `errors`); resending it unchanged fails again |
| `CONFLICT` | FAILURE | The `transactionId`, or the `sourceSystem` + `sourceReference`, is already stored with different content |

HTTP status:
- **200** whenever the batch itself is acceptable, even if some or all transactions failed.
- **400** when the batch is empty or too large, or the body is not valid JSON. Nothing is stored.
- **5xx** on a server or database error. Nothing is stored (one database transaction per batch), and because
  ingestion is idempotent the whole batch can be retried.

Errors for the whole request use RFC 9457 problem details (`application/problem+json`).

## Transaction aggregation

`POST /api/v1/transactions/aggregates/query` returns one customer's aggregates over the half-open range
`[from, to)`, computed from the stored transactions on every request. It's a read, but it's a POST so that
identifiers such as the customer id and account numbers travel in the body. URLs end up in access logs, traces and
browser history; bodies don't. Responses carry `Cache-Control: no-store`.

```json
{
  "customerId": "CUST00000231",
  "from": "2026-10-01T00:00:00+02:00",
  "to": "2026-11-01T00:00:00+02:00",
  "groupBy": ["TRANSACTION_TYPE", "MONTH"],
  "filters": { "accountNumbers": ["1000002300"], "directions": ["DEBIT"], "channels": ["POS", "ONLINE"] },
  "timeZone": "Africa/Johannesburg",
  "page": 0,
  "size": 100
}
```

| Field | Required | Meaning |
|---|---|---|
| `customerId` | yes | The customer whose transactions are aggregated |
| `from`, `to` | yes | ISO-8601 date-times with offset; at most 366 days apart (`AGGREGATION_MAX_RANGE_DAYS`) |
| `groupBy` | no | Up to 3 of `ACCOUNT_NUMBER`, `ACCOUNT_TYPE`, `TRANSACTION_TYPE`, `DIRECTION`, `CHANNEL`, `MERCHANT_NAME`, `MERCHANT_CATEGORY_CODE`, `DAY`, `MONTH`, `YEAR` |
| `filters` | no | Any of `accountNumbers`, `accountTypes`, `transactionTypes`, `directions`, `channels`, `currencies`; each a list of accepted values |
| `timeZone` | no | IANA zone for `DAY`/`MONTH`/`YEAR` buckets, default `Africa/Johannesburg` |
| `page`, `size` | no | Paging over groups; `size` defaults to 100, max 1000 |

`CURRENCY` is always grouped, so amounts in different currencies are never added together.

```json
{
  "customerId": "CUST00000231", "from": "2026-09-30T22:00:00Z", "to": "2026-10-31T22:00:00Z",
  "groupBy": ["TRANSACTION_TYPE", "MONTH", "CURRENCY"], "timeZone": "Africa/Johannesburg",
  "page": 0, "size": 100, "totalGroups": 2,
  "groups": [
    {
      "dimensions": { "transactionType": "CARD_PURCHASE", "month": "2026-10-01", "currency": "ZAR" },
      "count": 42, "debitCount": 42, "creditCount": 0,
      "debitTotal": "8123.4500", "creditTotal": "0.0000", "netAmount": "-8123.4500",
      "minAmount": "12.0000", "maxAmount": "950.0000", "averageAmount": "193.4155"
    }
  ]
}
```

- Amounts are decimal strings with 4 decimal places. `netAmount` is `creditTotal - debitTotal`. `averageAmount` is
  rounded half-even.
- Time buckets are the first day of the bucket, in `timeZone`. A dimension with no value, e.g. a transaction with no
  merchant, is `null`; those groups sort last.
- A `REVERSAL` counts under its own direction; it isn't netted against the transaction it reverses.
- `from` and `to` are echoed in UTC (same instant as sent).
- An invalid request gives **400** with a problem detail whose `errors` lists every problem, e.g.
  `["customerId: must not be blank", "to: must be after from"]`. Errors name fields but never repeat the values sent,
  so customer ids and account numbers don't leak into error logs.
- `size` must be between 10 and `AGGREGATION_MAX_PAGE_SIZE`. The app refuses to start if the configured default or
  maximum page size is below 10.
