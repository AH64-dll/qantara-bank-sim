#!/usr/bin/env python3
"""Validate a ReportingAndQuarterYearCloseRestartTest report.json.

Usage: check_close.py <report.json>

Exits 0 only when the report satisfies every check below; any deviation
exits nonzero (fail closed). Standard library only.
"""

import json
import sys
import uuid

KINDS = ("QUARTER_CLOSE", "YEAR_CLOSE")

# Keys emitted per kind in ReportingAndQuarterYearCloseRestartTest
# (resumeAndAssertParity): run, controlRun, state, journalCount,
# equityPiastres, incomePiastres, preSnapshot, postSnapshot.
REQUIRED_KEYS = (
    "run",
    "controlRun",
    "state",
    "journalCount",
    "equityPiastres",
    "incomePiastres",
    "preSnapshot",
    "postSnapshot",
)
UUID_KEYS = ("run", "controlRun", "preSnapshot", "postSnapshot")

EXPECTED = {
    "QUARTER_CLOSE": {
        "equityPiastres": "90000",
        "incomePiastres": "10000",
        "journalCount": 0,
    },
    "YEAR_CLOSE": {
        "equityPiastres": "90000",
        "incomePiastres": "0",
        "journalCount": 2,
    },
}


class CheckError(Exception):
    pass


def parse_uuid(value, kind, key):
    if type(value) is not str:
        raise CheckError(f"{kind}.{key}: must be a UUID string")
    try:
        return uuid.UUID(value)
    except ValueError:
        raise CheckError(f"{kind}.{key}: must be a UUID string") from None


def validate(data):
    if type(data) is not dict:
        raise CheckError("top level: must be a JSON object")
    for kind in KINDS:
        if kind not in data:
            raise CheckError(f"missing {kind}")

    run_ids = []
    snapshot_ids = []
    all_ids = []

    for kind in KINDS:
        entry = data[kind]
        if type(entry) is not dict:
            raise CheckError(f"{kind}: must be a JSON object")
        for key in REQUIRED_KEYS:
            if key not in entry:
                raise CheckError(f"{kind}: missing {key}")

        parsed = {}
        for key in UUID_KEYS:
            parsed[key] = parse_uuid(entry[key], kind, key)
        run_ids.extend((parsed["run"], parsed["controlRun"]))
        snapshot_ids.extend((parsed["preSnapshot"], parsed["postSnapshot"]))
        all_ids.extend(parsed[key] for key in UUID_KEYS)

        if entry["state"] != "COMPLETED":
            raise CheckError(f"{kind}.state: must be COMPLETED")

        expected = EXPECTED[kind]
        for key in ("equityPiastres", "incomePiastres"):
            value = entry[key]
            if type(value) is not str or value != expected[key]:
                raise CheckError(
                    f"{kind}.{key}: must be exact decimal string {expected[key]!r}"
                )

        journal_count = entry["journalCount"]
        # type(...) is int rejects bool (a subclass of int) and floats/strings.
        if type(journal_count) is not int or journal_count != expected["journalCount"]:
            raise CheckError(
                f"{kind}.journalCount: must be integer {expected['journalCount']}"
            )

    if len(set(run_ids)) != len(run_ids):
        raise CheckError("run/controlRun UUIDs must be distinct across all entries")
    if len(set(snapshot_ids)) != len(snapshot_ids):
        raise CheckError("preSnapshot/postSnapshot UUIDs must be distinct across all entries")
    if len(set(all_ids)) != len(all_ids):
        raise CheckError("all UUIDs must be distinct across all entries")


def main(argv):
    if len(argv) != 2:
        print(f"usage: {argv[0] if argv else 'check_close.py'} <report.json>", file=sys.stderr)
        return 2
    try:
        with open(argv[1], "r", encoding="utf-8") as handle:
            data = json.load(handle)
    except OSError as exc:
        print(f"error: cannot read {argv[1]}: {exc}", file=sys.stderr)
        return 1
    except (json.JSONDecodeError, UnicodeDecodeError) as exc:
        print(f"error: invalid JSON in {argv[1]}: {exc}", file=sys.stderr)
        return 1

    try:
        validate(data)
    except CheckError as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 1

    print("ok: QUARTER_CLOSE and YEAR_CLOSE close report verified")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
