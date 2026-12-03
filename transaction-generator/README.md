# Transaction Generator

Generates synthetic banking transactions to a file, so the data can be explored before the
aggregation pipeline is built. Python 3.11+, standard library only.

```sh
python3 generate_transactions.py                      # 1,000 clients, last month, CSV
python3 generate_transactions.py --format jsonl       # JSON Lines instead
python3 generate_transactions.py --customers 50000 --start 2026-10-01 --days 31
python3 generate_transactions.py --help               # all options
```

Output goes to `output/` (git-ignored). The same `--seed` and options always give the same output.

`publish_to_kafka.py` (temporary, until real source systems exist) publishes a generated `.csv` or `.jsonl` file to
the `transaction-events` topic of the docker compose Kafka, one JSON event per record keyed by `customer_id`. See
the [root README](../README.md#ingestion-worker).

`submit_file.py` (temporary, until real file events exist) uploads a generated file to the local S3 emulator and
sends its file event, so the worker ingests it as a file instead; `--wait` follows it to completion and fetches its
bad-transactions file. See the [root README](../README.md#files).

## Volumes

Defaults follow `The Journey/MVP Assumptions.md`:

| | Active clients | Transactions per active client |
|---|---|---|
| Normal day | 30% (`--active-ratio`) | 1-5 (`--daily-txns`) |
| Payday | 30% (`--payday-active-ratio`) | 10-20 (`--payday-txns`) |

Payday is the 25th (`--payday`), moved to the Friday before when it falls on a weekend. Salaried
clients who are active on payday also get a `SALARY` credit early that morning.

## Output files

Each run writes three files:

| File | Contents |
|---|---|
| `<name>.csv` / `<name>.jsonl` | The transactions, in delivery order (as a source would send them) |
| `<name>.anomalies.csv` | Every injected anomaly: record number in the data file, transaction id, kind, detail |
| `<name>.summary.json` | Parameters, anomaly counts, and totals of the clean unique records (by currency and direction, type, and date), for reconciling pipeline output |

### Record fields

| Field | Notes |
|---|---|
| `transaction_id` | UUID, unique per transaction (duplicates repeat it) |
| `source_system` | `CARD_SWITCH`, `ATM_NETWORK`, `PAYMENTS_HUB`, `DIGITAL_CHANNELS`, `CORE_BANKING` |
| `source_reference` | Per-source sequence number |
| `customer_id`, `account_number`, `account_type` | Clients have 1-3 accounts: `CHEQUE`, `SAVINGS`, `CREDIT_CARD` |
| `transaction_type` | `CARD_PURCHASE`, `ATM_WITHDRAWAL`, `EFT_PAYMENT`, `DEBIT_ORDER`, `PREPAID_PURCHASE`, `EFT_RECEIVED`, `CASH_DEPOSIT`, `INTERNAL_TRANSFER`, `FEE`, `SALARY`, `REVERSAL` |
| `direction` | `DEBIT` or `CREDIT`; `amount` is always positive |
| `amount` | Decimal with 2 places; a string in JSON so it is never a float |
| `currency` | Mostly `ZAR`; some online card purchases in `USD`, `EUR`, `GBP` |
| `transaction_timestamp` | ISO-8601 with SAST offset (`+02:00`) and milliseconds |
| `channel` | `POS`, `ONLINE`, `ATM`, `EFT`, `MOBILE_APP`, `INTERNET_BANKING`, `USSD`, `BRANCH`, `DEBIT_ORDER`, `SYSTEM` |
| `merchant_name`, `merchant_category_code`, `merchant_city` | Card purchases only; fictional merchants, ISO 18245 MCCs |
| `description` | Free text as it would appear on a statement |
| `related_transaction_id` | A `REVERSAL` points to the purchase it reverses; the credit leg of an `INTERNAL_TRANSFER` points to its debit leg |

## What the data contains on purpose

| Case | Option (default) | How it shows up |
|---|---|---|
| Duplicates | `--duplicate-rate` (1%) | Exact resend of a record shortly after the original |
| Late arrivals | `--late-rate` (2%), `--max-late-days` (3) | Record delivered 1-3 days after its timestamp, among later days' records |
| Malformed records | `--malformed-rate` (0.5%) | Missing id or account, unparseable or negative amount, bad currency or timestamp, unknown type |
| Reversals | `--reversal-rate` (1%) | `REVERSAL` credit of an earlier card purchase |
| Two-leg transfers | (always) | `INTERNAL_TRANSFER` debit and credit with the same amount and timestamp |
| Foreign currency | `--foreign-rate` (3% of online purchases) | Non-ZAR amounts |

Set any rate to `0` for clean data.
