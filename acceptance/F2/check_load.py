#!/usr/bin/env python3
"""Validate synthetic F2 EG06 load results (independent then shared)."""

import json
import sys

AMOUNT = 100
MODES = ("independent", "shared")
BOOKS = ("CONV", "ISL")


class Invalid(Exception):
    pass


def fail(message):
    raise Invalid(message)


def require_int(value, label):
    if type(value) is not int:  # reject bool and non-int
        fail(f"{label} must be an integer")
    return value


def percentile(sorted_values, pct):
    # Nearest-rank: rank = ceil(pct/100 * n), 1-based.
    rank = -(-pct * len(sorted_values) // 100)
    return sorted_values[max(rank, 1) - 1]


def validate_entry(entry, expected_mode, index):
    label = f"entry[{index}] ({expected_mode})"
    if not isinstance(entry, dict):
        fail(f"{label} must be an object")
    if entry.get("mode") != expected_mode:
        fail(f"{label}.mode must be {expected_mode!r}")

    workers = require_int(entry.get("workers"), f"{label}.workers")
    if workers % 2 or not 2 <= workers <= 32:
        fail(f"{label}.workers must be even and in 2..32")
    per_worker = require_int(entry.get("perWorker"), f"{label}.perWorker")
    if not 1 <= per_worker <= 1000:
        fail(f"{label}.perWorker must be in 1..1000")
    elapsed = require_int(entry.get("elapsedNanos"), f"{label}.elapsedNanos")
    if elapsed <= 0:
        fail(f"{label}.elapsedNanos must be positive")
    replays = require_int(entry.get("replays"), f"{label}.replays")
    expected_replays = workers * (per_worker // 10)
    if replays != expected_replays:
        fail(f"{label}.replays must be {expected_replays} (workers*floor(perWorker/10))")

    latency = entry.get("latencyNanos")
    if not isinstance(latency, list):
        fail(f"{label}.latencyNanos must be an array")
    expected_count = workers * per_worker
    if len(latency) != expected_count:
        fail(f"{label}.latencyNanos length must be {expected_count}")
    for i, value in enumerate(latency):
        if type(value) is not int or value <= 0:
            fail(f"{label}.latencyNanos[{i}] must be a positive integer")

    books = entry.get("books")
    if not isinstance(books, dict) or set(books) != set(BOOKS):
        fail(f"{label}.books must have exactly CONV and ISL keys")
    funding = (workers // 2) * per_worker * AMOUNT
    gross = 2 * funding
    for book_name in BOOKS:
        book = books[book_name]
        book_label = f"{label}.books.{book_name}"
        if not isinstance(book, dict):
            fail(f"{book_label} must be an object")
        for field, expected in (
            ("funding", funding),
            ("grossDebits", gross),
            ("grossCredits", gross),
        ):
            actual = book.get(field)
            if actual != str(expected):
                fail(f"{book_label}.{field} must be {expected}")

    return {
        "mode": expected_mode,
        "workers": workers,
        "perWorker": per_worker,
        "elapsedNanos": elapsed,
        "replays": replays,
        "latencyNanos": latency,
    }


def main(argv):
    if len(argv) != 2:
        print(f"usage: {argv[0]} RESULT.json", file=sys.stderr)
        return 2
    try:
        with open(argv[1], encoding="utf-8") as handle:
            data = json.load(handle)
    except (OSError, UnicodeDecodeError) as exc:
        print(f"error: cannot read {argv[1]}: {exc}", file=sys.stderr)
        return 1
    except json.JSONDecodeError as exc:
        print(f"error: invalid JSON: {exc}", file=sys.stderr)
        return 1

    try:
        if not isinstance(data, list) or len(data) != 2:
            fail("top level must be an array of two objects")
        entries = [validate_entry(e, m, i) for i, (e, m) in enumerate(zip(data, MODES))]
        if (entries[0]["workers"], entries[0]["perWorker"]) != (
            entries[1]["workers"],
            entries[1]["perWorker"],
        ):
            fail("workers and perWorker must be identical across modes")
    except Invalid as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 1

    for entry in entries:
        count = entry["workers"] * entry["perWorker"]
        cps = count * 1_000_000_000 / entry["elapsedNanos"]
        ordered = sorted(entry["latencyNanos"])
        print(
            f"{entry['mode']}: workers={entry['workers']} perWorker={entry['perWorker']} "
            f"transfers={count} replays={entry['replays']} "
            f"elapsedNanos={entry['elapsedNanos']} new_transfers_per_second={cps:.2f} "
            f"p50_ms={percentile(ordered, 50) / 1_000_000:.6f} "
            f"p95_ms={percentile(ordered, 95) / 1_000_000:.6f} "
            f"p99_ms={percentile(ordered, 99) / 1_000_000:.6f}"
        )
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
