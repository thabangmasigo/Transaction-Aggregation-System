#!/usr/bin/env python3
"""TEMPORARY: publish a generated transactions file to Kafka, one event per record.

Stands in for the source systems until real producers exist. Each record is published unchanged as a JSON object
with the source's snake_case fields (CSV values stay text, empty stays empty), keyed by customer_id so a
customer's transactions stay in order on one partition. The ingestion worker does the transformation.

Standard library only: records are piped to kafka-console-producer.sh inside the docker compose `kafka` service.
The topic is owned and created by the ingestion worker, so start it first (`docker compose up -d`).

  python3 publish_to_kafka.py output/transactions_2026-10-01_2026-10-31.csv
  python3 publish_to_kafka.py output/transactions.jsonl --limit 100
  python3 publish_to_kafka.py output/transactions.csv --dry-run | head
"""

import argparse
import csv
import json
import subprocess
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
KAFKA_BIN = "/opt/kafka/bin"
BOOTSTRAP = "localhost:9092"  # inside the kafka container
SEPARATOR = "\t"  # json.dumps escapes tabs, so a raw tab can only be the key separator


def parse_args(argv):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("file", type=Path, help="a .csv or .jsonl file written by generate_transactions.py")
    parser.add_argument("--topic", default="transaction-events", help="topic to publish to (default: %(default)s)")
    parser.add_argument("--limit", type=int, help="publish only the first N records")
    parser.add_argument(
        "--service", default="kafka", help="docker compose service running Kafka (default: %(default)s)"
    )
    parser.add_argument("--dry-run", action="store_true", help="print key<TAB>value lines instead of publishing")
    return parser.parse_args(argv)


def events(path):
    """Yields (key, value) per record, in file order."""
    with path.open(newline="", encoding="utf-8") as file:
        if path.suffix == ".csv":
            for row in csv.DictReader(file):
                yield row.get("customer_id") or "", json.dumps(row, ensure_ascii=False)
        elif path.suffix == ".jsonl":
            for raw in file:
                line = raw.strip()
                if not line:
                    continue
                try:
                    record = json.loads(line)
                except json.JSONDecodeError:
                    # Sent as is (the worker reports it as unreadable); only a raw tab would break the framing.
                    yield "", line.replace(SEPARATOR, " ")
                    continue
                key = record.get("customer_id") if isinstance(record, dict) else None
                yield key or "", json.dumps(record, ensure_ascii=False)
        else:
            sys.exit(f"Unsupported file type {path.suffix}: expected .csv or .jsonl")


def compose(*args, check=True, **kwargs):
    command = ["docker", "compose", "-f", str(REPO_ROOT / "docker-compose.yml"), "exec", "-T", *args]
    return subprocess.run(command, check=check, **kwargs)


def main(argv=None):
    args = parse_args(argv)
    if not args.file.is_file():
        sys.exit(f"No such file: {args.file}")
    if args.dry_run:
        for count, (key, value) in enumerate(events(args.file), 1):
            print(f"{key}{SEPARATOR}{value}")
            if args.limit and count >= args.limit:
                break
        return

    topics = compose(
        args.service,
        f"{KAFKA_BIN}/kafka-topics.sh",
        "--bootstrap-server",
        BOOTSTRAP,
        "--list",
        check=True,
        capture_output=True,
        text=True,
    ).stdout.split()
    if args.topic not in topics:
        sys.exit(
            f"Topic {args.topic} doesn't exist. It's created by the ingestion worker on startup: "
            "start it with `docker compose up -d` and try again."
        )

    producer = subprocess.Popen(
        [
            "docker",
            "compose",
            "-f",
            str(REPO_ROOT / "docker-compose.yml"),
            "exec",
            "-T",
            args.service,
            f"{KAFKA_BIN}/kafka-console-producer.sh",
            "--bootstrap-server",
            BOOTSTRAP,
            "--topic",
            args.topic,
            "--property",
            "parse.key=true",
            "--property",
            f"key.separator={SEPARATOR}",
            "--producer-property",
            "acks=all",
            "--producer-property",
            "linger.ms=20",
        ],
        stdin=subprocess.PIPE,
        text=True,
        encoding="utf-8",
    )
    count = 0
    try:
        for key, value in events(args.file):
            producer.stdin.write(f"{key}{SEPARATOR}{value}\n")
            count += 1
            if args.limit and count >= args.limit:
                break
        producer.stdin.close()
    except BrokenPipeError:
        pass  # the producer exited early; its exit code and output say why
    if producer.wait() != 0:
        sys.exit(f"kafka-console-producer exited with {producer.returncode}")
    print(f"Published {count} records from {args.file.name} to {args.topic}", file=sys.stderr)


if __name__ == "__main__":
    main()
