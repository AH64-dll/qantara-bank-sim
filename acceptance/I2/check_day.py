#!/usr/bin/env python3
"""Validate a payroll-day report.json against acceptance/fixtures/payroll.json.

Usage: check_day.py <report.json> <payroll.json>

Exits 0 only when the report satisfies every check below; any deviation
exits nonzero (fail closed). Standard library only.
"""

import json
import sys
import uuid

EXPECTED_OUTCOMES = [
    "POSTED",
    "POSTED",
    "PENDING_APPROVAL",
    "REJECTED_SELF_APPROVAL",
    "POSTED",
    "POSTED",
    "CLOSED",
]

CLOSING_KEYS = (
    "company",
    "employee",
    "cashA",
    "cashB",
    "capital",
    "totalCash",
    "grossDebits",
    "grossCredits",
)


class CheckError(Exception):
    pass


def parse_uuid(value, label):
    if type(value) is not str:
        raise CheckError(f"{label}: must be a UUID string")
    try:
        return uuid.UUID(value)
    except ValueError:
        raise CheckError(f"{label}: must be a UUID string") from None


def canonical_piastres(value, label):
    # Canonical form is exactly str(int(value)): rejects leading zeros,
    # signs, whitespace, underscores, decimals and non-ASCII digits.
    if type(value) is not str:
        raise CheckError(f"{label}: must be a canonical piastres string")
    try:
        parsed = int(value)
    except ValueError:
        raise CheckError(f"{label}: must be a canonical piastres string") from None
    if str(parsed) != value:
        raise CheckError(f"{label}: must be a canonical piastres string")
    return parsed


def closing_amounts(closing, label):
    if type(closing) is not dict:
        raise CheckError(f"{label}: must be a JSON object")
    if set(closing) != set(CLOSING_KEYS):
        raise CheckError(f"{label}: keys must be exactly {sorted(CLOSING_KEYS)}")
    return {key: canonical_piastres(closing[key], f"{label}.{key}") for key in CLOSING_KEYS}


def check_arithmetic(amounts):
    if amounts["totalCash"] != amounts["cashA"] + amounts["cashB"]:
        raise CheckError("closing.totalCash: must equal cashA + cashB")
    if amounts["totalCash"] != amounts["company"] + amounts["employee"] + amounts["capital"]:
        raise CheckError("closing: balance sheet violated, totalCash != company + employee + capital")
    if amounts["grossDebits"] != amounts["grossCredits"]:
        raise CheckError("closing: grossDebits must equal grossCredits")


def validate(report, fixture):
    if type(report) is not dict:
        raise CheckError("report: top level must be a JSON object")
    if type(fixture) is not dict:
        raise CheckError("fixture: top level must be a JSON object")

    parse_uuid(report.get("runId"), "runId")

    ordinal = report.get("ordinal")
    # type(...) is int rejects bool (a subclass of int), floats and strings.
    if type(ordinal) is not int or ordinal != 7:
        raise CheckError("ordinal: must be integer 7")

    if report.get("state") != "COMPLETED":
        raise CheckError("state: must be COMPLETED")

    # `is True` rejects truthy stand-ins such as 1 or "true".
    if report.get("lostResponseRetried") is not True:
        raise CheckError("lostResponseRetried: must be true")

    journal_ids = report.get("journalIds")
    if type(journal_ids) is not list or len(journal_ids) != 4:
        raise CheckError("journalIds: must be an array of exactly 4 UUID strings")
    parsed_ids = [parse_uuid(value, f"journalIds[{index}]") for index, value in enumerate(journal_ids)]
    if len(set(parsed_ids)) != len(parsed_ids):
        raise CheckError("journalIds: must be distinct")

    if report.get("outcomes") != EXPECTED_OUTCOMES:
        raise CheckError(f"outcomes: must be exactly {EXPECTED_OUTCOMES}")

    fixture_closing = fixture.get("closing")
    closing_amounts(fixture_closing, "fixture.closing")
    closing = report.get("closing")
    amounts = closing_amounts(closing, "closing")
    check_arithmetic(amounts)
    if closing != fixture_closing:
        raise CheckError("closing: must exactly equal fixture closing")


def no_duplicate_keys(pairs):
    obj = {}
    for key, value in pairs:
        if key in obj:
            raise CheckError(f"duplicate JSON key {key!r}")
        obj[key] = value
    return obj


def load_json(path):
    with open(path, "r", encoding="utf-8") as handle:
        return json.load(handle, object_pairs_hook=no_duplicate_keys)


def main(argv):
    if len(argv) != 3:
        print(
            f"usage: {argv[0] if argv else 'check_day.py'} <report.json> <payroll.json>",
            file=sys.stderr,
        )
        return 2
    try:
        report = load_json(argv[1])
        fixture = load_json(argv[2])
    except CheckError as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 1
    except OSError as exc:
        print(f"error: cannot read input: {exc}", file=sys.stderr)
        return 1
    except (json.JSONDecodeError, UnicodeDecodeError) as exc:
        print(f"error: invalid JSON: {exc}", file=sys.stderr)
        return 1

    try:
        validate(report, fixture)
    except CheckError as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 1

    print("ok: payroll day report verified")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
