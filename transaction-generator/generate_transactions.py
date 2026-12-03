#!/usr/bin/env python3
"""Generate synthetic banking transactions to a file.

Volumes follow "The Journey/MVP Assumptions.md":
  - a fraction of the client base (default 30%) is active on a given day
  - active clients make 1-5 transactions on a normal day
  - on payday active clients make 10-20 transactions

The output deliberately contains the problems the aggregation pipeline must handle
(duplicates, late arrivals, malformed records, reversals). Every injected anomaly is
listed in a companion .anomalies.csv file, and a .summary.json file holds the totals
of the clean records so later pipeline output can be reconciled against them.

Standard library only. Run with --help for options.
"""

import argparse
import csv
import datetime as dt
import heapq
import json
import math
import random
import sys
import time
import uuid
from collections import Counter, defaultdict, deque
from decimal import Decimal
from pathlib import Path

SAST = dt.timezone(dt.timedelta(hours=2), "SAST")

FIELDS = [
    "transaction_id",
    "source_system",
    "source_reference",
    "customer_id",
    "account_number",
    "account_type",
    "transaction_type",
    "direction",
    "amount",
    "currency",
    "transaction_timestamp",
    "channel",
    "merchant_name",
    "merchant_category_code",
    "merchant_city",
    "description",
    "related_transaction_id",
]

ACCOUNT_TYPES = ["CHEQUE", "SAVINGS", "CREDIT_CARD"]

CITIES = [
    "Johannesburg",
    "Cape Town",
    "Durban",
    "Pretoria",
    "Gqeberha",
    "Bloemfontein",
    "East London",
    "Polokwane",
    "Mbombela",
    "Kimberley",
]

# Fictional merchants grouped by ISO 18245 merchant category code.
MERCHANTS = {
    "5411": ["Fresh Basket Market", "Harvest Corner Grocer", "Kwela Supermarket", "Daily Pantry"],
    "5541": ["Highway Fuel Stop", "Sunrise Petroleum", "Karoo Fuel & Go"],
    "5812": ["Braai Brothers Grill", "Table Mountain Bistro", "Spice Route Kitchen", "Kota King"],
    "5651": ["Urban Thread Clothing", "Jozi Denim Co", "Coastline Apparel"],
    "5912": ["Wellness Pharmacy", "CarePlus Chemist"],
    "5732": ["Circuit City Electronics", "Byte Bazaar"],
    "4121": ["Metro Ride", "Swift Cabs"],
    "5999": ["Shopwise Online", "Marketplace Direct"],
}
MCC_WEIGHTS = {"5411": 35, "5541": 15, "5812": 15, "5651": 8, "5912": 7, "5732": 4, "4121": 8, "5999": 8}

FOREIGN_CURRENCIES = ["USD", "EUR", "GBP"]

# transaction_type: (direction, weight, source_system, channels, median amount ZAR, spread)
TRANSACTION_TYPES = {
    "CARD_PURCHASE": ("DEBIT", 45, "CARD_SWITCH", ["POS", "ONLINE"], 250, 0.9),
    "ATM_WITHDRAWAL": ("DEBIT", 7, "ATM_NETWORK", ["ATM"], None, None),
    "EFT_PAYMENT": ("DEBIT", 10, "PAYMENTS_HUB", ["INTERNET_BANKING", "MOBILE_APP"], 1200, 1.0),
    "DEBIT_ORDER": ("DEBIT", 7, "PAYMENTS_HUB", ["DEBIT_ORDER"], 600, 0.8),
    "PREPAID_PURCHASE": ("DEBIT", 9, "DIGITAL_CHANNELS", ["MOBILE_APP", "USSD"], 80, 0.7),
    "EFT_RECEIVED": ("CREDIT", 6, "PAYMENTS_HUB", ["EFT"], 900, 1.1),
    "CASH_DEPOSIT": ("CREDIT", 3, "CORE_BANKING", ["BRANCH", "ATM"], 700, 0.9),
    "INTERNAL_TRANSFER": ("DEBIT", 6, "CORE_BANKING", ["MOBILE_APP", "INTERNET_BANKING"], 1000, 1.0),
    "FEE": ("DEBIT", 4, "CORE_BANKING", ["SYSTEM"], 15, 0.6),
}
TYPE_NAMES = list(TRANSACTION_TYPES)
TYPE_WEIGHTS = [TRANSACTION_TYPES[t][1] for t in TYPE_NAMES]

SOURCE_PREFIX = {
    "CARD_SWITCH": "CS",
    "ATM_NETWORK": "ATM",
    "PAYMENTS_HUB": "PH",
    "DIGITAL_CHANNELS": "DC",
    "CORE_BANKING": "CB",
}

# Relative activity per hour of day (SAST).
HOUR_WEIGHTS = [1, 1, 1, 1, 1, 2, 4, 7, 9, 9, 9, 10, 12, 11, 9, 9, 10, 12, 12, 10, 8, 6, 4, 2]

MALFORMATIONS = [
    "missing_transaction_id",
    "missing_account_number",
    "invalid_amount",
    "negative_amount",
    "invalid_currency",
    "invalid_timestamp",
    "unknown_transaction_type",
]


def parse_range(value):
    lo, _, hi = value.partition("-")
    lo, hi = int(lo), int(hi or lo)
    if lo < 0 or hi < lo:
        raise argparse.ArgumentTypeError(f"invalid range: {value}")
    return lo, hi


def parse_args(argv):
    today = dt.date.today()
    default_start = (today.replace(day=1) - dt.timedelta(days=1)).replace(day=1)
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument(
        "--customers", type=int, default=1_000, help="client base size (default: 1000; MVP assumption is 1000000)"
    )
    p.add_argument(
        "--start",
        type=dt.date.fromisoformat,
        default=default_start,
        help="first day, YYYY-MM-DD (default: first day of last month)",
    )
    p.add_argument("--days", type=int, default=31, help="number of days to generate (default: 31)")
    p.add_argument(
        "--active-ratio", type=float, default=0.30, help="fraction of clients active per normal day (default: 0.30)"
    )
    p.add_argument(
        "--daily-txns",
        type=parse_range,
        default=(1, 5),
        help="transactions per active client on a normal day (default: 1-5)",
    )
    p.add_argument(
        "--payday-active-ratio", type=float, default=0.30, help="fraction of clients active on payday (default: 0.30)"
    )
    p.add_argument(
        "--payday-txns",
        type=parse_range,
        default=(10, 20),
        help="transactions per active client on payday (default: 10-20)",
    )
    p.add_argument(
        "--payday",
        type=int,
        default=25,
        help="payday day of month, moved to the Friday before when on a weekend (default: 25)",
    )
    p.add_argument(
        "--duplicate-rate",
        type=float,
        default=0.01,
        help="fraction of records re-sent as exact duplicates (default: 0.01)",
    )
    p.add_argument(
        "--late-rate",
        type=float,
        default=0.02,
        help="fraction of records delivered 1..--max-late-days later (default: 0.02)",
    )
    p.add_argument("--max-late-days", type=int, default=3, help="maximum delivery delay for late records (default: 3)")
    p.add_argument("--malformed-rate", type=float, default=0.005, help="fraction of records corrupted (default: 0.005)")
    p.add_argument(
        "--reversal-rate",
        type=float,
        default=0.01,
        help="fraction of slots used to reverse an earlier card purchase (default: 0.01)",
    )
    p.add_argument(
        "--foreign-rate",
        type=float,
        default=0.03,
        help="fraction of online card purchases in a foreign currency (default: 0.03)",
    )
    p.add_argument("--format", choices=["csv", "jsonl"], default="csv", help="output format (default: csv)")
    p.add_argument(
        "--output-dir",
        type=Path,
        default=Path(__file__).resolve().parent / "output",
        help="output directory (default: ./output next to this script)",
    )
    p.add_argument("--name", help="output file base name (default: transactions_<start>_<end>)")
    p.add_argument(
        "--seed", type=int, default=42, help="random seed, same seed and options give the same output (default: 42)"
    )
    args = p.parse_args(argv)
    if args.customers < 1 or args.days < 1:
        p.error("--customers and --days must be positive")
    return args


def payday_for(year, month, day_of_month):
    last = (dt.date(year + month // 12, month % 12 + 1, 1) - dt.timedelta(days=1)).day
    d = dt.date(year, month, min(day_of_month, last))
    while d.weekday() >= 5:
        d -= dt.timedelta(days=1)
    return d


def money(value):
    return Decimal(f"{max(value, 0.01):.2f}")


class Generator:
    def __init__(self, args):
        self.args = args
        self.rng = random.Random(args.seed)
        # Accounts per client: everyone has a cheque account, some also savings and a credit card.
        self.account_counts = self.rng.choices([1, 2, 3], weights=[50, 30, 20], k=args.customers)
        self.salaried = [self.rng.random() < 0.7 for _ in range(args.customers)]
        self.source_seq = Counter()
        self.recent_purchases = deque(maxlen=20_000)
        self.mccs = list(MCC_WEIGHTS)
        self.mcc_weights = list(MCC_WEIGHTS.values())

    def new_id(self):
        return str(uuid.UUID(int=self.rng.getrandbits(128), version=4))

    def source_reference(self, source):
        self.source_seq[source] += 1
        return f"{SOURCE_PREFIX[source]}{self.source_seq[source]:012d}"

    def timestamp(self, day, hours=None):
        hour = self.rng.choices(range(24), weights=HOUR_WEIGHTS)[0] if hours is None else self.rng.choice(hours)
        return dt.datetime(
            day.year,
            day.month,
            day.day,
            hour,
            self.rng.randrange(60),
            self.rng.randrange(60),
            self.rng.randrange(1000) * 1000,
            tzinfo=SAST,
        )

    def base(self, customer, account_index, ttype, direction, source, channel, amount, currency, ts, description):
        return {
            "transaction_id": self.new_id(),
            "source_system": source,
            "source_reference": self.source_reference(source),
            "customer_id": f"CUST{customer + 1:08d}",
            "account_number": f"{1_000_000_000 + customer * 10 + account_index}",
            "account_type": ACCOUNT_TYPES[account_index],
            "transaction_type": ttype,
            "direction": direction,
            "amount": amount,
            "currency": currency,
            "transaction_timestamp": ts,
            "channel": channel,
            "merchant_name": "",
            "merchant_category_code": "",
            "merchant_city": "",
            "description": description,
            "related_transaction_id": "",
        }

    def salary(self, customer, day):
        amount = money(self.rng.lognormvariate(math.log(18_000), 0.6))
        return [
            self.base(
                customer,
                0,
                "SALARY",
                "CREDIT",
                "PAYMENTS_HUB",
                "EFT",
                amount,
                "ZAR",
                self.timestamp(day, hours=[0, 1, 2, 3, 4, 5]),
                "SALARY PAYMENT",
            )
        ]

    def reversal(self, day):
        original = self.rng.choice(self.recent_purchases)
        ts = self.timestamp(day)
        rec = dict(original)
        rec.update(
            {
                "transaction_id": self.new_id(),
                "source_reference": self.source_reference(original["source_system"]),
                "transaction_type": "REVERSAL",
                "direction": "CREDIT",
                "transaction_timestamp": ts,
                "description": f"REVERSAL {original['description']}",
                "related_transaction_id": original["transaction_id"],
            }
        )
        return [rec]

    def transaction(self, customer, day):
        rng = self.rng
        if self.recent_purchases and rng.random() < self.args.reversal_rate:
            return self.reversal(day)

        accounts = self.account_counts[customer]
        ttype = rng.choices(TYPE_NAMES, weights=TYPE_WEIGHTS)[0]
        if ttype == "INTERNAL_TRANSFER" and accounts == 1:
            ttype = "CARD_PURCHASE"
        direction, _, source, channels, median, spread = TRANSACTION_TYPES[ttype]
        channel = rng.choice(channels)
        ts = self.timestamp(day)
        currency = "ZAR"

        if ttype == "ATM_WITHDRAWAL":
            amount = money(rng.choice([100, 200, 300, 500, 800, 1000, 1500, 2000, 3000]))
        else:
            amount = money(rng.lognormvariate(math.log(median), spread))

        if ttype == "CARD_PURCHASE":
            account = rng.choice([0, 2]) if accounts == 3 else 0
            mcc = rng.choices(self.mccs, weights=self.mcc_weights)[0]
            merchant = rng.choice(MERCHANTS[mcc])
            city = rng.choice(CITIES)
            if channel == "ONLINE" and rng.random() < self.args.foreign_rate:
                currency = rng.choice(FOREIGN_CURRENCIES)
                amount = money(float(amount) / 18)
                city = ""
            rec = self.base(
                customer,
                account,
                ttype,
                direction,
                source,
                channel,
                amount,
                currency,
                ts,
                f"{merchant} {city}".strip().upper(),
            )
            rec.update({"merchant_name": merchant, "merchant_category_code": mcc, "merchant_city": city})
            self.today_purchases.append(rec)
            return [rec]

        if ttype == "INTERNAL_TRANSFER":
            src, dst = rng.sample(range(accounts), 2)
            debit = self.base(
                customer,
                src,
                ttype,
                "DEBIT",
                source,
                channel,
                amount,
                currency,
                ts,
                f"TRANSFER TO {ACCOUNT_TYPES[dst]}",
            )
            credit = self.base(
                customer,
                dst,
                ttype,
                "CREDIT",
                source,
                channel,
                amount,
                currency,
                ts,
                f"TRANSFER FROM {ACCOUNT_TYPES[src]}",
            )
            credit["related_transaction_id"] = debit["transaction_id"]
            return [debit, credit]

        descriptions = {
            "ATM_WITHDRAWAL": f"ATM WITHDRAWAL {rng.choice(CITIES).upper()}",
            "EFT_PAYMENT": f"PAYMENT REF {rng.randrange(10**6):06d}",
            "DEBIT_ORDER": rng.choice(
                ["INSURANCE PREMIUM", "GYM MEMBERSHIP", "VEHICLE FINANCE", "CELL CONTRACT", "STREAMING SUB"]
            ),
            "PREPAID_PURCHASE": rng.choice(["PREPAID AIRTIME", "PREPAID DATA", "PREPAID ELECTRICITY"]),
            "EFT_RECEIVED": f"EFT FROM {rng.randrange(10**6):06d}",
            "CASH_DEPOSIT": "CASH DEPOSIT",
            "FEE": rng.choice(["MONTHLY ACCOUNT FEE", "ATM FEE", "NOTIFICATION FEE", "CASH DEPOSIT FEE"]),
        }
        return [self.base(customer, 0, ttype, direction, source, channel, amount, currency, ts, descriptions[ttype])]

    def day(self, day, payday):
        args, rng = self.args, self.rng
        ratio, (lo, hi) = (
            (args.payday_active_ratio, args.payday_txns) if payday else (args.active_ratio, args.daily_txns)
        )
        active_count = min(args.customers, max(0, round(args.customers * ratio * rng.uniform(0.95, 1.05))))
        self.today_purchases = []
        records = []
        for customer in rng.sample(range(args.customers), active_count):
            if payday and self.salaried[customer]:
                records.extend(self.salary(customer, day))
            for _ in range(rng.randint(lo, hi)):
                records.extend(self.transaction(customer, day))
        # Purchases become reversible from the next day on, so a reversal is always later than its original.
        self.recent_purchases.extend(self.today_purchases)
        records.sort(key=lambda r: r["transaction_timestamp"])
        return records


class Output:
    def __init__(self, args, base_path):
        self.format = args.format
        self.path = base_path.with_suffix(f".{args.format}")
        self.file = self.path.open("w", newline="", encoding="utf-8")
        if self.format == "csv":
            self.writer = csv.DictWriter(self.file, fieldnames=FIELDS)
            self.writer.writeheader()
        self.records_written = 0

    def write(self, rec):
        row = {
            k: (
                v.isoformat(timespec="milliseconds")
                if isinstance(v, dt.datetime)
                else str(v)
                if isinstance(v, Decimal)
                else v
            )
            for k, v in rec.items()
        }
        if self.format == "csv":
            self.writer.writerow(row)
        else:
            # Amounts stay strings in JSON to avoid floating-point money.
            self.file.write(json.dumps({k: (v if v != "" else None) for k, v in row.items()}) + "\n")
        self.records_written += 1
        return self.records_written

    def close(self):
        self.file.close()


def corrupt(rng, rec):
    kind = rng.choice(MALFORMATIONS)
    bad = dict(rec)
    if kind == "missing_transaction_id":
        bad["transaction_id"] = ""
    elif kind == "missing_account_number":
        bad["account_number"] = ""
    elif kind == "invalid_amount":
        bad["amount"] = rng.choice(["", "abc", "12,50", "NaN", "1.2.3"])
    elif kind == "negative_amount":
        bad["amount"] = f"-{rec['amount']}"
    elif kind == "invalid_currency":
        bad["currency"] = rng.choice(["", "ZZZ", "RAND", "Z4R"])
    elif kind == "invalid_timestamp":
        bad["transaction_timestamp"] = rng.choice(["", "2026-02-30T25:61:00+02:00", "yesterday", "31/12/2026 10:00"])
    elif kind == "unknown_transaction_type":
        bad["transaction_type"] = rng.choice(["MYSTERY", "", "PURCHASE?"])
    return kind, bad


def main(argv=None):
    args = parse_args(argv)
    end = args.start + dt.timedelta(days=args.days - 1)
    args.output_dir.mkdir(parents=True, exist_ok=True)
    base_path = args.output_dir / (args.name or f"transactions_{args.start}_{end}")

    gen = Generator(args)
    rng = gen.rng
    out = Output(args, base_path)
    anomalies_path = base_path.with_name(base_path.name + ".anomalies.csv")
    anomalies_file = anomalies_path.open("w", newline="", encoding="utf-8")
    anomalies = csv.writer(anomalies_file)
    anomalies.writerow(["record_number", "transaction_id", "anomaly", "detail"])

    anomaly_counts = Counter()
    totals = defaultdict(lambda: {"count": 0, "amount": Decimal("0")})
    per_day = Counter()
    per_type = Counter()
    late_heap = []  # (delivery day ordinal, tie-breaker, days late, record)
    paydays = []
    started = time.monotonic()

    def deliver(plan):
        """Writes one delivery window. plan items are (position, kind, record, late_by_days)."""
        # Duplicates are re-sent a little after the record they copy; malformed records are never re-sent.
        resends = []
        for position, _kind, rec, _late_by in plan:
            if rng.random() < args.duplicate_rate:
                resends.append((position + rng.uniform(1, 500), "duplicate", rec, 0))
        plan.extend(resends)
        plan.sort(key=lambda item: item[0])
        corrupted = set()
        for _, kind, rec, late_by in plan:
            if kind == "duplicate":
                if rec["transaction_id"] in corrupted:
                    continue
                n = out.write(rec)
                anomalies.writerow([n, rec["transaction_id"], "duplicate", "exact resend"])
                anomaly_counts["duplicate"] += 1
                continue
            if rng.random() < args.malformed_rate:
                malformation, bad = corrupt(rng, rec)
                corrupted.add(rec["transaction_id"])
                n = out.write(bad)
                anomalies.writerow([n, rec["transaction_id"], "malformed", malformation])
                anomaly_counts[f"malformed:{malformation}"] += 1
                continue
            n = out.write(rec)
            if late_by:
                anomalies.writerow([n, rec["transaction_id"], "late_arrival", f"{late_by} day(s) late"])
                anomaly_counts["late_arrival"] += 1
            key = f"{rec['currency']}:{rec['direction']}"
            totals[key]["count"] += 1
            totals[key]["amount"] += rec["amount"]
            per_day[rec["transaction_timestamp"].date().isoformat()] += 1
            per_type[rec["transaction_type"]] += 1

    def due_late(plan, until_ordinal, window):
        while late_heap and late_heap[0][0] <= until_ordinal:
            _, _, delay, rec = heapq.heappop(late_heap)
            plan.append((rng.uniform(0, window), "late", rec, delay))

    tie = 0
    for offset in range(args.days):
        day = args.start + dt.timedelta(days=offset)
        payday = day == payday_for(day.year, day.month, args.payday)
        if payday:
            paydays.append(day.isoformat())
        plan = []
        records = gen.day(day, payday)
        for i, rec in enumerate(records):
            if args.late_rate and rng.random() < args.late_rate:
                delay = rng.randint(1, max(1, args.max_late_days))
                tie += 1
                heapq.heappush(late_heap, (day.toordinal() + delay, tie, delay, rec))
            else:
                plan.append((i, "on_time", rec, 0))
        # Late records due today are scattered through today's stream.
        due_late(plan, day.toordinal(), len(records))
        deliver(plan)
        print(f"{day} {'payday ' if payday else ''}records so far: {out.records_written:,}", file=sys.stderr)

    # Records still in flight after the last day are delivered at the end.
    plan = []
    due_late(plan, math.inf, len(late_heap))
    deliver(plan)

    out.close()
    anomalies_file.close()

    summary = {
        "data_file": out.path.name,
        "anomalies_file": anomalies_path.name,
        "records_written": out.records_written,
        "clean_unique_records": sum(t["count"] for t in totals.values()),
        "period": {"start": args.start.isoformat(), "end": end.isoformat(), "paydays": paydays},
        "parameters": {k: (str(v) if isinstance(v, dt.date | Path) else v) for k, v in vars(args).items()},
        "anomalies": dict(sorted(anomaly_counts.items())),
        "clean_totals_by_currency_and_direction": {
            k: {"count": v["count"], "amount": str(v["amount"])} for k, v in sorted(totals.items())
        },
        "clean_records_by_transaction_type": dict(per_type.most_common()),
        "clean_records_by_transaction_date": dict(sorted(per_day.items())),
        "generation_seconds": round(time.monotonic() - started, 2),
    }
    summary_path = base_path.with_name(base_path.name + ".summary.json")
    summary_path.write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")

    print(f"\nWrote {out.records_written:,} records to {out.path}", file=sys.stderr)
    print(f"Anomalies: {anomalies_path}", file=sys.stderr)
    print(f"Summary:   {summary_path}", file=sys.stderr)


if __name__ == "__main__":
    main()
