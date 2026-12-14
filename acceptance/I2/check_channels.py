#!/usr/bin/env python3
"""Validate run-specific channel evidence against channels.json.

Usage: check_channels.py <channels.json> <evidence.json>

Exits 0 only when the evidence satisfies every check below; any deviation
exits nonzero (fail closed). Standard library only. Read-only: this script
never writes; it reads the two JSON inputs and stats the artifacts.

channels.json is a JSON array of objects keyed by the CHANNELS.md table
headers; this checker uses each row's "Application" value (exact channel
name) and ignores other keys. For example acceptance/fixtures/channels.json.

evidence.json is a run-specific JSON array with exactly one record per
source channel, matched by exact (case-sensitive) "Application" name in
any order. Every record has this shape:

    {
      "Application": "Public bank website",
      "en": {"status": "PASS", "artifact": "public-bank-website/en.txt"},
      "ar": {"status": "PASS", "artifact": "public-bank-website/ar.txt"}
    }

- "Application": channel name exactly as in channels.json. Duplicate,
  missing and unknown channels are rejected.
- "en" and "ar": independent per-locale results. Each is required, must be
  an object, and its "status" must be exactly "PASS". An English PASS does
  not substitute for an Arabic PASS or vice versa.
- "artifact" (per locale): a nonempty relative path to the evidence file
  for that locale. It is resolved against the directory containing
  evidence.json and must remain inside that directory after resolving
  ".." components and symlinks; absolute paths are rejected even when they
  point inside. The resolved artifact must exist as a regular file and be
  nonempty.

Additional keys are ignored.
"""

import json
import sys
from pathlib import Path, PurePosixPath, PureWindowsPath

LOCALES = ("en", "ar")


class CheckError(Exception):
    pass


def no_duplicate_keys(pairs):
    obj = {}
    for key, value in pairs:
        if key in obj:
            raise CheckError(f"duplicate JSON key {key!r}")
        obj[key] = value
    return obj


def load_json(path):
    try:
        with open(path, "r", encoding="utf-8") as handle:
            return json.load(handle, object_pairs_hook=no_duplicate_keys)
    except CheckError as exc:
        raise CheckError(f"{path}: {exc}") from None
    except OSError as exc:
        raise CheckError(f"cannot read {path}: {exc}") from None
    except (json.JSONDecodeError, UnicodeDecodeError) as exc:
        raise CheckError(f"invalid JSON in {path}: {exc}") from None


def source_names(channels):
    if type(channels) is not list:
        raise CheckError("channels: top level must be a JSON array")
    if not channels:
        raise CheckError("channels: must be a nonempty array")
    names = []
    seen = set()
    for index, row in enumerate(channels):
        label = f"channels[{index}]"
        if type(row) is not dict:
            raise CheckError(f"{label}: must be a JSON object")
        if "Application" not in row:
            raise CheckError(f"{label}: missing Application")
        name = row["Application"]
        if type(name) is not str or not name.strip():
            raise CheckError(f"{label}.Application: must be a nonempty string")
        if name in seen:
            raise CheckError(f"channels: duplicate Application {name!r}")
        seen.add(name)
        names.append(name)
    return names


def check_artifact(evidence_dir, raw, label):
    # Reject absolute paths (POSIX or Windows form) outright; the artifact
    # must be a nonempty relative path inside the evidence directory.
    if (
        PurePosixPath(raw).is_absolute()
        or PureWindowsPath(raw).is_absolute()
        or PureWindowsPath(raw).drive
        or PureWindowsPath(raw).root
    ):
        raise CheckError(f"{label}: artifact must be a relative path, got {raw!r}")
    try:
        candidate = (evidence_dir / raw).resolve()
        if candidate == evidence_dir or not candidate.is_relative_to(evidence_dir):
            raise CheckError(
                f"{label}: artifact {raw!r} escapes the evidence directory"
            )
        if not candidate.is_file():
            raise CheckError(f"{label}: artifact {raw!r} does not exist as a file")
        if candidate.stat().st_size <= 0:
            raise CheckError(f"{label}: artifact {raw!r} is empty")
    except CheckError:
        raise
    except (OSError, ValueError) as exc:
        raise CheckError(f"{label}: artifact {raw!r} cannot be checked: {exc}") from None


def validate_locale(record, name, locale, evidence_dir):
    label = f"evidence[{name!r}].{locale}"
    if locale not in record:
        raise CheckError(f"{label}: missing {locale}")
    entry = record[locale]
    if type(entry) is not dict:
        raise CheckError(f"{label}: must be a JSON object")
    if entry.get("status") != "PASS":
        raise CheckError(f"{label}.status: must be exactly 'PASS'")
    if "artifact" not in entry:
        raise CheckError(f"{label}: missing artifact")
    artifact = entry["artifact"]
    if type(artifact) is not str or not artifact.strip():
        raise CheckError(f"{label}.artifact: must be a nonempty string")
    check_artifact(evidence_dir, artifact, label)


def validate(channels, evidence, evidence_dir):
    expected = source_names(channels)
    expected_set = set(expected)

    if type(evidence) is not list:
        raise CheckError("evidence: top level must be a JSON array")

    records = {}
    for index, record in enumerate(evidence):
        label = f"evidence[{index}]"
        if type(record) is not dict:
            raise CheckError(f"{label}: must be a JSON object")
        if "Application" not in record:
            raise CheckError(f"{label}: missing Application")
        name = record["Application"]
        if type(name) is not str or not name.strip():
            raise CheckError(f"{label}.Application: must be a nonempty string")
        if name in records:
            raise CheckError(f"evidence: duplicate record for channel {name!r}")
        records[name] = record

    missing = [name for name in expected if name not in records]
    if missing:
        raise CheckError(f"evidence: missing record(s) for channel(s) {missing}")
    unknown = [name for name in records if name not in expected_set]
    if unknown:
        raise CheckError(f"evidence: unknown channel record(s) {unknown}")

    for name in expected:
        record = records[name]
        for locale in LOCALES:
            validate_locale(record, name, locale, evidence_dir)

    return len(expected)


def main(argv):
    if len(argv) != 3:
        print(
            f"usage: {argv[0] if argv else 'check_channels.py'} "
            "<channels.json> <evidence.json>",
            file=sys.stderr,
        )
        return 2
    channels_path, evidence_path = argv[1], argv[2]
    try:
        channels = load_json(channels_path)
        evidence = load_json(evidence_path)
        evidence_dir = Path(evidence_path).resolve().parent
        count = validate(channels, evidence, evidence_dir)
    except CheckError as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 1

    print(f"ok: channel evidence verified for {count} channel(s), en+ar PASS")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
