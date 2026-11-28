# Transaction-Aggregation-System
A proof of concept for a transaction aggregation system

## Services

| Service | Port | Role |
|---|---|---|
| `transaction-aggregation-api` | 8080 | Aggregate querying API (PostgreSQL) |
| `transaction-aggregator-service` | 8081 (actuator only) | Worker: consumes transaction events from Kafka, normalizes and stores them (PostgreSQL) |
| `postgres` | 5432 | Transaction storage |
| `kafka` | 9092 (host), 29092 (in-network) | Transaction events (KRaft, single node) |

Both services are Spring Boot 4.1 on Java 25.

Test data: `transaction-generator/` generates synthetic transactions to a file, see its [README](transaction-generator/README.md).

## Running

```sh
docker compose up -d --build
```

Health checks: `http://localhost:8080/actuator/health` and `http://localhost:8081/actuator/health`.

To run a service from the IDE instead, start only the infrastructure (`docker compose up -d postgres kafka`); the defaults in each `application.yml` point at `localhost`.
