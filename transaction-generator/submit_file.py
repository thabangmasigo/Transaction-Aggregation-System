#!/usr/bin/env python3
"""TEMPORARY: submit a generated file for ingestion, as a source system would.

Uploads the file to the local S3 emulator, then publishes a file event for it to the transaction-files topic. With
--wait, follows the file's progress in the ingestion worker's database until it reaches a final state, and downloads
its bad-transactions file, if it has one.

Standard library only; the docker compose stack must be running (`docker compose up -d`).

  python3 submit_file.py output/transactions_2026-10-01_2026-10-31.csv --wait
  python3 submit_file.py output/transactions.jsonl --source-system CORE_BANKING --business-date 2026-10-31
"""

import argparse
import json
import re
import subprocess
import sys
import time
import urllib.error
import urllib.request
import uuid
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
COMPOSE = ["docker", "compose", "-f", str(REPO_ROOT / "docker-compose.yml"), "exec", "-T", "kafka"]
KAFKA_BIN = "/opt/kafka/bin"
BOOTSTRAP = "localhost:9092"  # inside the kafka container
DONE = {"COMPLETED", "FAILED", "REJECTED", "CANCELLED"}


def parse_args(argv):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("file", type=Path, help="a .csv or .jsonl file written by generate_transactions.py")
    parser.add_argument("--s3", default="http://localhost:9000", help="S3 emulator endpoint (default: %(default)s)")
    parser.add_argument("--bucket", default="transaction-files", help="(default: %(default)s)")
    parser.add_argument("--key", help="object key (default: incoming/<file id>/<file name>)")
    parser.add_argument("--file-id", default=None, help="(default: a new UUID)")
    parser.add_argument("--source-system", help="sourceSystem for the file event")
    parser.add_argument("--business-date", help="businessDate for the file event (YYYY-MM-DD)")
    parser.add_argument("--wait", action="store_true", help="wait until the file is processed and fetch its bad file")
    parser.add_argument("--timeout", type=int, default=600, help="seconds to wait with --wait (default: %(default)s)")
    return parser.parse_args(argv)


def upload(endpoint, bucket, key, path):
    # Without a content type, urllib labels the body a form, which S3-compatible servers may try to parse.
    content_type = "text/csv" if path.suffix == ".csv" else "application/jsonl"
    request = urllib.request.Request(
        f"{endpoint}/{bucket}/{key}", data=path.read_bytes(), method="PUT", headers={"Content-Type": content_type}
    )
    with urllib.request.urlopen(request) as response:
        response.read()


def publish_file_event(file_id, event):
    line = f"{file_id}\t{json.dumps(event)}\n"
    subprocess.run(
        [
            *COMPOSE,
            f"{KAFKA_BIN}/kafka-console-producer.sh",
            "--bootstrap-server",
            BOOTSTRAP,
            "--topic",
            "transaction-files",
            "--property",
            "parse.key=true",
            "--property",
            "key.separator=\t",
        ],
        input=line,
        text=True,
        check=True,
    )


def latest_status(file_id):
    """The file's row in the ingestion worker's database, if it's there yet."""
    query = f"SELECT row_to_json(f) FROM file_ingestion.files f WHERE file_id = '{file_id}'"
    psql = ["psql", "-U", "transactions", "-d", "transactions", "-tAc", query]
    compose_exec = ["docker", "compose", "-f", str(REPO_ROOT / "docker-compose.yml"), "exec", "-T", "postgres"]
    # Not checked: a failed query (e.g. the schema isn't created yet) just means there's no status yet.
    result = subprocess.run([*compose_exec, *psql], capture_output=True, text=True, check=False)
    line = result.stdout.strip()
    return json.loads(line) if line else None


def download(endpoint, location, target):
    bucket, _, key = location.removeprefix("s3://").partition("/")
    with urllib.request.urlopen(f"{endpoint}/{bucket}/{key}") as response:
        target.write_bytes(response.read())


def main(argv=None):
    args = parse_args(argv)
    if not args.file.is_file():
        sys.exit(f"No such file: {args.file}")
    file_id = args.file_id or str(uuid.uuid4())
    if not re.fullmatch(r"[A-Za-z0-9._:-]{1,100}", file_id):
        sys.exit("--file-id may only contain letters, digits and . _ : - (at most 100)")
    key = args.key or f"incoming/{file_id}/{args.file.name}"
    try:
        upload(args.s3, args.bucket, key, args.file)
    except urllib.error.URLError as ex:
        sys.exit(f"Upload to {args.s3} failed ({ex}). Is the stack running?")
    event = {"fileId": file_id, "location": f"s3://{args.bucket}/{key}", "fileName": args.file.name}
    if args.source_system:
        event["sourceSystem"] = args.source_system
    if args.business_date:
        event["businessDate"] = args.business_date
    publish_file_event(file_id, event)
    print(f"Submitted {args.file.name} as file {file_id} (s3://{args.bucket}/{key})", file=sys.stderr)
    if not args.wait:
        return

    deadline = time.monotonic() + args.timeout
    state = None
    while time.monotonic() < deadline:
        status = latest_status(file_id)
        if status and status["state"] != state:
            state = status["state"]
            print(f"  {state}", file=sys.stderr)
        elif status and state == "PROCESSING":
            print(f"  ... {status['checkpoint_record']} records sent", file=sys.stderr)
        if state in DONE:
            break
        time.sleep(2)
    else:
        sys.exit(f"File {file_id} not done after {args.timeout}s (last state: {state})")

    hidden = ("event", "columns")
    print(json.dumps({k: v for k, v in status.items() if k not in hidden and v is not None}, indent=2))
    if status.get("bad_file"):
        target = args.file.with_name(f"{args.file.stem}.{file_id[:8]}.bad{args.file.suffix}")
        download(args.s3, status["bad_file"], target)
        print(f"Bad transactions file: {target}", file=sys.stderr)


if __name__ == "__main__":
    main()
