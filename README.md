# Transaction-Aggregation-System
A proof of concept for a transaction aggregation system

## Services

| Service | Port | Role |
|---|---|---|
| `transaction-aggregation-api` | 8080 | Stores transactions and serves aggregate queries; the only service with database access (PostgreSQL) |
| `transaction-aggregator-ingestion-worker` | 8081 (actuator only) | Worker: consumes transaction events from Kafka, transforms them and sends them to the API for storage |
| `postgres` | 5432 | Transaction storage (accessed only through the API) |
| `kafka` | 9092 (host), 29092 (in-network) | Transaction events (KRaft, single node) |

Both services are Spring Boot 4.1 on Java 25.

Test data: `transaction-generator/` generates synthetic transactions to a file, see its [README](transaction-generator/README.md).

## Running

```sh
docker compose up -d --build
```

Health checks: `http://localhost:8080/actuator/health` and `http://localhost:8081/actuator/health`.

To run a service from the IDE instead, start only the infrastructure (`docker compose up -d postgres kafka`); the defaults in each `application.yml` point at `localhost`.

Tests use Testcontainers, so they need Docker. Without a local JDK 25 they can be run in a container:

```sh
cd transaction-aggregation-api
docker run --rm -v "$PWD":/workspace -w /workspace -v tas-m2:/root/.m2 \
  -v /var/run/docker.sock:/var/run/docker.sock \
  -e TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal -e TESTCONTAINERS_RYUK_DISABLED=true \
  eclipse-temurin:25-jdk ./mvnw -B test
```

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
