#!/usr/bin/env python3
"""Independent R1 financial & acknowledged-effects reconciler (zero shared production code).

Independently queries PostgreSQL via psql inside an existing container OR over TCP loopback
using the pinned PostgreSQL client container, and verifies:
1. Double-entry balance per (book, currency), per (journal, book), and 1120/2120 cross-book reciprocals: 0 unbalanced/drift.
2. Independent account position rebuild from ledger.line == accounts.position.booked: 0 drift.
3. GL 3010 paid-in capital equals 500,000,000,000 piastres (5B EGP) once (never multiplied).
4. Cash unit balances match rebuilt ledger GL 1010/1020/1030 balances: 0 drift.
5. Every acknowledged mutation in acked-effects.ndjson committed once with zero duplicates/losses.
6. Optional post-backup instruction IDs survived PITR WAL replay, and optional sealed period snapshots.
"""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys

PG_IMAGE = "docker.io/library/postgres@sha256:bb377b7239d2774ac8cc76f481596ce96c5a6b5e9d141f6d0a0ee371a6e7c0f2"


def read_password(env_file: Path) -> str:
    for line in env_file.read_text(encoding="utf-8").splitlines():
        for k in ("BANK_DB_PASSWORD=", "LOCAL_DB_PASSWORD="):
            if line.startswith(k):
                return line.split("=", 1)[1].strip()
    sys.exit(f"Password not found in {env_file}")


def detect_container_cli() -> str:
    if shutil.which("docker"):
        docker_ok = subprocess.run(
            ["docker", "compose", "version"],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        ).returncode == 0
        if docker_ok:
            return "docker"
    if shutil.which("podman"):
        return "podman"
    return "docker"


def run_psql(args: argparse.Namespace, password: str, sql: str) -> str:
    cli = detect_container_cli()
    if args.psql_container:
        cmd = [
            cli, "exec", "-i", args.psql_container,
            "psql", "-X", "-v", "ON_ERROR_STOP=1", "-qAt", "-U", args.db_user, "-d", args.db_name,
        ]
        res = subprocess.run(cmd, input=sql, text=True, capture_output=True)
    else:
        env = dict(os.environ, PGPASSWORD=password)
        cmd = [
            cli, "run", "--rm", "-i", "--network=host", "-e", "PGPASSWORD",
            PG_IMAGE,
            "psql", "-X", "-v", "ON_ERROR_STOP=1", "-qAt",
            "-h", args.db_host, "-p", str(args.db_port), "-U", args.db_user, "-d", args.db_name,
        ]
        res = subprocess.run(cmd, input=sql, text=True, capture_output=True, env=env)
    if res.returncode != 0:
        sys.exit(f"psql query failed ({res.returncode}): {res.stderr}")
    return res.stdout.strip()


def main() -> None:
    parser = argparse.ArgumentParser(description="Independent R1 ledger and effects reconciliation.")
    parser.add_argument("--run-id", required=True)
    parser.add_argument("--psql-container", default="")
    parser.add_argument("--db-host", default="127.0.0.1")
    parser.add_argument("--db-port", type=int, default=5432)
    parser.add_argument("--db-name", default="bank")
    parser.add_argument("--db-user", default="bank_owner")
    parser.add_argument("--env-file", default="")
    parser.add_argument("--effects-file", default="")
    parser.add_argument("--expect-instruction", action="append", default=[])
    parser.add_argument("--expect-sealed-periods", type=int, default=0)
    parser.add_argument("--out-json", default="")
    args = parser.parse_args()

    password = read_password(Path(args.env_file)) if args.env_file else ""
    run_id = args.run_id

    sql = f"""
SELECT json_build_object(
  'unbalancedBuckets', (
    SELECT COUNT(*) FROM (
      SELECT l.book, j.currency
      FROM ledger.line l
      JOIN ledger.journal j ON j.run = l.run AND j.id = l.journal
      WHERE l.run = '{run_id}'
      GROUP BY l.book, j.currency
      HAVING SUM(CASE WHEN l.side = 'D' THEN l.amount::numeric ELSE 0 END)
          <> SUM(CASE WHEN l.side = 'C' THEN l.amount::numeric ELSE 0 END)
    ) b
  ),
  'unbalancedJournals', (
    SELECT COUNT(*) FROM (
      SELECT l.journal, l.book
      FROM ledger.line l
      WHERE l.run = '{run_id}'
      GROUP BY l.journal, l.book
      HAVING SUM(CASE WHEN l.side = 'D' THEN l.amount::numeric ELSE 0 END)
          <> SUM(CASE WHEN l.side = 'C' THEN l.amount::numeric ELSE 0 END)
    ) jb
  ),
  'reciprocalNetDrift', (
    SELECT COALESCE(SUM(CASE
      WHEN g.code = '1120' THEN (CASE WHEN l.side = 'D' THEN l.amount::numeric ELSE -l.amount::numeric END)
      WHEN g.code = '2120' THEN (CASE WHEN l.side = 'C' THEN -l.amount::numeric ELSE l.amount::numeric END)
      ELSE 0 END), 0)
    FROM ledger.line l
    JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
    WHERE l.run = '{run_id}' AND g.code IN ('1120', '2120')
  ),
  'positionDriftCount', (
    WITH rebuilt AS (
      SELECT l.account,
             COALESCE(SUM(CASE
               WHEN g.code IN ('2010', '2020') THEN (CASE WHEN l.side = 'C' THEN l.amount ELSE -l.amount END)
               ELSE 0 END), 0) AS ledger_booked
      FROM ledger.line l
      JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
      WHERE l.run = '{run_id}' AND l.account IS NOT NULL
      GROUP BY l.account
    )
    SELECT COUNT(*)
    FROM accounts.position p
    LEFT JOIN rebuilt r ON r.account = p.account
    WHERE p.run = '{run_id}'
      AND p.booked <> COALESCE(r.ledger_booked, 0)
  ),
  'negativePositions', (
    SELECT COUNT(*)
    FROM accounts.position
    WHERE run = '{run_id}' AND (booked < 0 OR reserved < 0 OR (booked - reserved) < 0)
  ),
  'cashUnitDriftCount', (
    WITH rebuilt_cash AS (
      SELECT l.cash_unit,
             COALESCE(SUM(CASE
               WHEN l.side = 'D' THEN l.amount ELSE -l.amount END), 0) AS ledger_bal
      FROM ledger.line l
      JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
      WHERE l.run = '{run_id}' AND l.cash_unit IS NOT NULL AND g.code IN ('1010', '1020', '1030')
      GROUP BY l.cash_unit
    )
    SELECT COUNT(*)
    FROM payments.cash_unit u
    LEFT JOIN rebuilt_cash r ON r.cash_unit = u.id
    WHERE u.run = '{run_id}'
      AND u.balance <> COALESCE(r.ledger_bal, 0)
  ),
  'gl3010Capital', (
    SELECT COALESCE(SUM(CASE WHEN l.side = 'C' THEN l.amount ELSE -l.amount END), 0)
    FROM ledger.line l
    JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
    WHERE l.run = '{run_id}' AND g.code = '3010'
  ),
  'accountsCount', (SELECT COUNT(*) FROM accounts.account WHERE run = '{run_id}'),
  'journalsCount', (SELECT COUNT(*) FROM ledger.journal WHERE run = '{run_id}'),
  'sealedSnapshots', (
    SELECT COUNT(*) FROM reporting.close_snapshot
    WHERE run = '{run_id}' AND signature ~ '^[A-Za-z0-9_-]{{85}}[AQgw]$'
  ),
  'sealedPeriods', (SELECT COUNT(*) FROM ledger.period WHERE run = '{run_id}' AND state = 'SEALED')
)::text;
"""
    raw_summary = run_psql(args, password, sql)
    summary = json.loads(raw_summary)

    assert summary["unbalancedBuckets"] == 0, f"Unbalanced (book, currency) buckets: {summary['unbalancedBuckets']}"
    assert summary["unbalancedJournals"] == 0, f"Unbalanced (journal, book) rows: {summary['unbalancedJournals']}"
    assert int(summary["reciprocalNetDrift"]) == 0, f"Cross-book 1120/2120 reciprocal drift: {summary['reciprocalNetDrift']}"
    assert summary["positionDriftCount"] == 0, f"Position rebuild drift: {summary['positionDriftCount']}"
    assert summary["negativePositions"] == 0, f"Negative available positions: {summary['negativePositions']}"
    assert summary["cashUnitDriftCount"] == 0, f"Cash unit drift: {summary['cashUnitDriftCount']}"
    assert int(summary["gl3010Capital"]) == 500_000_000_000, f"GL 3010 capital mismatch: {summary['gl3010Capital']}"
    if args.expect_sealed_periods > 0:
        assert summary["sealedPeriods"] == args.expect_sealed_periods, summary
        assert summary["sealedSnapshots"] == args.expect_sealed_periods, summary

    # Verify post-backup or explicit expected instructions survived WAL replay
    missing_explicit: list[str] = []
    if args.expect_instruction:
        ids_csv = ",".join(f"'{i}'" for i in args.expect_instruction)
        found_raw = run_psql(
            args, password,
            f"SELECT id::text FROM payments.instruction WHERE run = '{run_id}' AND id IN ({ids_csv});"
        )
        found_set = set(found_raw.splitlines()) if found_raw else set()
        missing_explicit = [i for i in args.expect_instruction if i not in found_set]
        assert not missing_explicit, f"Expected instructions missing after recovery: {missing_explicit}"

    # Verify all acknowledged effects from acked-effects.ndjson exist once with zero duplicates
    acked_checked = 0
    acked_missing = 0
    acked_duplicates = 0
    if args.effects_file and Path(args.effects_file).exists():
        records = [
            json.loads(line)
            for line in Path(args.effects_file).read_text(encoding="utf-8").splitlines()
            if line.strip()
        ]
        inst_ids = sorted({r["instructionId"] for r in records if r.get("instructionId")})
        op_ids = sorted({r["operationID"] if "operationID" in r else r.get("operationId", "") for r in records if r.get("operationId") or r.get("operationID")})
        auth_ids = sorted({r["authId"] for r in records if r.get("authId")})

        if inst_ids:
            found_inst_raw = run_psql(
                args, password,
                f"SELECT id::text || ':' || state FROM payments.instruction WHERE run = '{run_id}';"
            )
            db_insts: dict[str, str] = {}
            for row in (found_inst_raw.splitlines() if found_inst_raw else []):
                k, v = row.split(":", 1)
                db_insts[k] = v
            for iid in inst_ids:
                acked_checked += 1
                if iid not in db_insts:
                    acked_missing += 1

        if auth_ids:
            found_auth_raw = run_psql(
                args, password,
                f"SELECT id::text FROM payments.card_authorization WHERE run = '{run_id}';"
            )
            db_auths = set(found_auth_raw.splitlines() if found_auth_raw else [])
            for aid in auth_ids:
                acked_checked += 1
                if aid not in db_auths:
                    acked_missing += 1

        if op_ids:
            found_op_raw = run_psql(
                args, password,
                f"SELECT id::text FROM payments.card_operation WHERE run = '{run_id}';"
            )
            db_ops = set(found_op_raw.splitlines() if found_op_raw else [])
            for oid in op_ids:
                acked_checked += 1
                if oid not in db_ops:
                    acked_missing += 1

        # Verify zero duplicate business journals for any idempotent request_key
        dup_sql = f"""
        SELECT COUNT(*) FROM (
            SELECT client_instruction_id, initiating_party, kind
            FROM payments.instruction
            WHERE run = '{run_id}'
            GROUP BY client_instruction_id, initiating_party, kind
            HAVING COUNT(*) > 1
        ) d;
        """
        acked_duplicates = int(run_psql(args, password, dup_sql))
        assert acked_missing == 0, f"Missing acknowledged effects: {acked_missing}"
        assert acked_duplicates == 0, f"Duplicate instructions detected: {acked_duplicates}"

    report = {
        **summary,
        "runId": run_id,
        "ackedEffectsChecked": acked_checked,
        "ackedEffectsMissing": acked_missing,
        "ackedDuplicates": acked_duplicates,
        "explicitInstructionsVerified": len(args.expect_instruction),
        "reconciled": True,
    }
    if args.out_json:
        Path(args.out_json).write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")

    print(
        f"RECONCILE_R1_OK run={run_id} accounts={summary['accountsCount']} "
        f"journals={summary['journalsCount']} gl3010={summary['gl3010Capital']} "
        f"ackedChecked={acked_checked} missing=0 duplicates=0 drift=0"
    )


if __name__ == "__main__":
    main()
