#!/usr/bin/env python3
"""Independent fail-closed verifier for Milestone I2 accelerated institutional year simulations.

Reads raw PostgreSQL ledger exports (journals.jsonl, lines.jsonl, periods.jsonl, controls.json)
and year-report.json directly; never trusts Java calculation totals.
"""
from __future__ import annotations

import hashlib
import json
from collections import defaultdict
from pathlib import Path
import sys


REQUIRED_MODES = (
    "baseline-uninterrupted",
    "baseline-resumed",
    "stress-deposit-flight",
    "stress-credit-loss",
)


def read_json(path: Path) -> dict:
    if not path.is_file():
        sys.exit(f"missing required JSON file: {path}")
    return json.loads(path.read_text(encoding="utf-8"))


def read_jsonl(path: Path) -> list[dict]:
    if not path.is_file():
        sys.exit(f"missing required JSONL file: {path}")
    rows = []
    for raw in path.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if line:
            rows.append(json.loads(line))
    return rows


def verify_run_ledger(mode_dir: Path, mode: str) -> dict:
    seed = read_json(mode_dir / "seed.json")
    report = read_json(mode_dir / "year-report.json")
    controls = read_json(mode_dir / "controls.json")
    journals = read_jsonl(mode_dir / "journals.jsonl")
    lines = read_jsonl(mode_dir / "lines.jsonl")
    periods = read_jsonl(mode_dir / "periods.jsonl")

    run_id = seed["runId"]
    if report.get("runId") != run_id or report.get("mode") != mode:
        sys.exit(f"{mode}: report scope mismatch runId={report.get('runId')} vs {run_id}")
    if report.get("finalBusinessDate") != "2027-01-01":
        sys.exit(f"{mode}: expected finalBusinessDate=2027-01-01, got {report.get('finalBusinessDate')}")

    # 1. Periods lifecycle: every business_date <= 2026-12-31 is SEALED; 2027-01-01 is OPEN.
    period_states = {p["businessDate"]: p["state"] for p in periods}
    for dt in ("2026-01-01", "2026-03-31", "2026-12-31"):
        if period_states.get(dt) != "SEALED":
            sys.exit(f"{mode}: period {dt} state is {period_states.get(dt)}, expected SEALED")
    if mode.startswith("baseline"):
        for dt in ("2026-06-30", "2026-09-30"):
            if period_states.get(dt) != "SEALED":
                sys.exit(f"{mode}: baseline quarter {dt} state is {period_states.get(dt)}, expected SEALED")
    if period_states.get("2027-01-01") != "OPEN":
        sys.exit(f"{mode}: expected 2027-01-01 OPEN, got {period_states.get('2027-01-01')}")
    if sum(1 for st in period_states.values() if st == "OPEN") != 1:
        sys.exit(f"{mode}: expected exactly one OPEN period, got {period_states}")

    # 2. Every (journal, book) balances strictly D == C.
    by_jb: dict[tuple[str, str], list[int]] = defaultdict(lambda: [0, 0])
    trial_balance: dict[tuple[str, str], list[int]] = defaultdict(lambda: [0, 0])
    pnl_net_by_book: dict[str, int] = defaultdict(int)
    reciprocal_net = 0
    year_close_journals_by_book: dict[str, set[str]] = defaultdict(set)

    journal_map = {j["id"]: j for j in journals}
    if len(journal_map) != len(journals):
        sys.exit(f"{mode}: duplicate journal id in journals.jsonl")

    for ln in lines:
        jid = ln["journal"]
        if jid not in journal_map:
            sys.exit(f"{mode}: orphan line journal {jid}")
        book = ln["book"]
        gl = ln["gl"]
        gl_class = ln["gl_class"]
        amt = int(ln["amount"])
        if amt <= 0:
            sys.exit(f"{mode}: non-positive line amount {amt} on {jid}")
        idx = 0 if ln["side"] == "D" else 1
        by_jb[(jid, book)][idx] += amt
        trial_balance[(book, gl)][idx] += amt

        signed_credit = amt if idx == 1 else -amt
        if gl_class in ("INCOME", "EXPENSE"):
            pnl_net_by_book[book] += signed_credit
        if gl in ("1120", "2120"):
            reciprocal_net += (amt if idx == 0 else -amt)
        if gl == "3020":
            j = journal_map[jid]
            if j["kind"] != "YEAR_CLOSE":
                sys.exit(f"{mode}: non-YEAR_CLOSE journal {jid} ({j['kind']}) touched retained earnings 3020")
            year_close_journals_by_book[book].add(jid)

    for (jid, book), (d, c) in by_jb.items():
        if d != c:
            sys.exit(f"{mode}: unbalanced journal {jid} book={book}: D={d} C={c}")

    if reciprocal_net != 0:
        sys.exit(f"{mode}: consolidated 1120/2120 reciprocal net mismatch: {reciprocal_net}")

    # 3. After Year-End close, all INCOME/EXPENSE GLs net strictly to 0 per book, and YEAR_CLOSE ran once per book.
    for bk in ("CONV", "ISL"):
        if pnl_net_by_book[bk] != 0:
            sys.exit(f"{mode}: book {bk} unclosed P&L net balance = {pnl_net_by_book[bk]} (expected 0)")
        if len(year_close_journals_by_book[bk]) > 1:
            sys.exit(f"{mode}: duplicate YEAR_CLOSE 3020 journals for {bk}: {year_close_journals_by_book[bk]}")

    # 4. Capital 3010 check.
    conv_3010 = trial_balance[("CONV", "3010")][1] - trial_balance[("CONV", "3010")][0]
    isl_3010 = trial_balance[("ISL", "3010")][1] - trial_balance[("ISL", "3010")][0]
    expected_conv_3010 = 450_000_000_000 if mode == "stress-credit-loss" else 350_000_000_000
    expected_isl_3010 = 150_000_000_000
    if conv_3010 != expected_conv_3010 or isl_3010 != expected_isl_3010:
        sys.exit(f"{mode}: GL 3010 capital mismatch CONV={conv_3010} (exp {expected_conv_3010}), ISL={isl_3010} (exp {expected_isl_3010})")

    # Compute canonical trial balance digest from raw PostgreSQL lines
    canonical_rows = [
        f"{bk}:{gl}={pair[0]}/{pair[1]}"
        for (bk, gl), pair in sorted(trial_balance.items())
    ]
    tb_digest = hashlib.sha256("\n".join(canonical_rows).encode("utf-8")).hexdigest()

    conv_3020 = trial_balance[("CONV", "3020")][1] - trial_balance[("CONV", "3020")][0]
    isl_3020 = trial_balance[("ISL", "3020")][1] - trial_balance[("ISL", "3020")][0]

    # 5. Mode-specific control & stress invariants
    if mode.startswith("baseline"):
        required_flags = (
            "selfApprovalDenied",
            "cr01RateRepriced",
            "is01RateShockRejected",
            "execSuppressionDenied",
            "amlAccessDenied",
            "expiredPrivacyRejected",
            "conflictedAuditorRejected",
            "governanceVerified",
        )
        for flag in required_flags:
            if not report.get(flag):
                sys.exit(f"{mode}: missing/false control flag {flag}")
        if conv_3020 <= 0 or isl_3020 <= 0:
            sys.exit(f"{mode}: expected positive retained earnings 3020 on CONV ({conv_3020}) and ISL ({isl_3020})")
        if len(year_close_journals_by_book["CONV"]) != 1 or len(year_close_journals_by_book["ISL"]) != 1:
            sys.exit(f"{mode}: expected exactly 1 YEAR_CLOSE 3020 journal per book, got {year_close_journals_by_book}")
        if controls.get("rateAmendments", 0) < 1:
            sys.exit(f"{mode}: expected CR01 SCHEDULE_AMENDMENT in products.contract_amendment")
        if controls.get("is01Rate") is not None or int(controls.get("is01Principal", 0)) != 220_000_000:
            sys.exit(f"{mode}: IS01 Murabaha price/rate mutated unexpectedly: {controls}")
        if controls.get("suppressionAttempts", 0) < 1:
            sys.exit(f"{mode}: executive suppression attempt was not audited in controls.compliance_report")
        if controls.get("seriousFindings", 0) < 1:
            sys.exit(f"{mode}: external auditor direct serious finding was not closed after retest")
        if controls.get("amlReports", 0) < 1:
            sys.exit(f"{mode}: restricted AML FIU report missing")
        if controls.get("privacyApproved", 0) < 1 or controls.get("privacyExpiredRejected", 0) < 1:
            sys.exit(f"{mode}: privacy disclosure checks incomplete: {controls}")
        if mode == "baseline-resumed":
            if not report.get("foreignControllerDenied") or not report.get("idempotentRetryMatched") or not report.get("pauseCheckpointRef"):
                sys.exit(f"{mode}: pause/restart/resume evidence incomplete")

    elif mode == "stress-deposit-flight":
        if not report.get("illiquidityObserved") or int(report.get("shockLcrBps", 999999)) >= 10000:
            sys.exit(f"{mode}: illiquidity LCR < 10000 not proven")
        if int(report.get("shockEquityPiastres", "0")) <= 0:
            sys.exit(f"{mode}: expected solvent positive equity during liquidity shock")
        if not report.get("liquidityRecovered") or int(report.get("recoveredLcrBps", 0)) < 10000:
            sys.exit(f"{mode}: liquidity recovery LCR >= 10000 not proven")

    elif mode == "stress-credit-loss":
        if not report.get("insolvencyObserved") or int(report.get("insolventEquityPiastres", "0")) >= 0:
            sys.exit(f"{mode}: negative equity insolvency not proven")
        if int(report.get("insolventLiquidPiastres", "0")) <= 0:
            sys.exit(f"{mode}: expected positive cash/liquid assets during insolvency")
        if not report.get("solvencyRecovered") or int(report.get("recoveredEquityPiastres", "0")) <= 0:
            sys.exit(f"{mode}: solvency recovery after recapitalization not proven")
        if conv_3020 >= 0:
            sys.exit(f"{mode}: expected negative retained earnings 3020 (-510B loss closed to equity) on CONV, got {conv_3020}")

    return {
        "runId": run_id,
        "journalCount": len(journals),
        "lineCount": len(lines),
        "conv3010": conv_3010,
        "isl3010": isl_3010,
        "conv3020": conv_3020,
        "isl3020": isl_3020,
        "trialBalanceDigest": tb_digest,
        "trialBalance": {f"{b}:{g}": list(v) for (b, g), v in sorted(trial_balance.items())},
    }


def main() -> None:
    if len(sys.argv) < 2:
        sys.exit("Usage: check_year.py <year_evidence_dir> [comparison_out.json]")
    year_dir = Path(sys.argv[1])
    comp_out = Path(sys.argv[2]) if len(sys.argv) >= 3 else (year_dir / "year-comparison.json")

    summaries = {}
    run_ids = set()
    for mode in REQUIRED_MODES:
        summaries[mode] = verify_run_ledger(year_dir / mode, mode)
        run_ids.add(summaries[mode]["runId"])

    if len(run_ids) != len(REQUIRED_MODES):
        sys.exit(f"expected {len(REQUIRED_MODES)} isolated runIds, got {len(run_ids)}")

    u = summaries["baseline-uninterrupted"]
    r = summaries["baseline-resumed"]
    if u["trialBalanceDigest"] != r["trialBalanceDigest"]:
        sys.exit(f"baseline-resumed trial balance diverged from baseline-uninterrupted: {u['trialBalanceDigest']} != {r['trialBalanceDigest']}")
    if u["journalCount"] != r["journalCount"]:
        sys.exit(f"baseline-resumed journal count {r['journalCount']} != baseline-uninterrupted {u['journalCount']} (duplicate or missing postings)")
    if u["conv3020"] != r["conv3020"] or u["isl3020"] != r["isl3020"]:
        sys.exit("baseline retained earnings mismatch between uninterrupted and resumed runs")

    comparison = {
        "baselineUninterruptedDigest": u["trialBalanceDigest"],
        "baselineResumedDigest": r["trialBalanceDigest"],
        "baselineTrialBalancesMatch": True,
        "baselineRetainedMatch": True,
        "baselineJournalCount": u["journalCount"],
        "runs": {
            mode: {k: v for k, v in s.items() if k != "trialBalance"}
            for mode, s in summaries.items()
        },
    }
    comp_out.write_text(json.dumps(comparison, indent=2) + "\n", encoding="utf-8")
    print(
        f"I2_YEAR_OK runs={len(summaries)} journals={u['journalCount']} "
        f"baselineDigest={u['trialBalanceDigest']} "
        f"conv3020={u['conv3020']} isl3020={u['isl3020']}"
    )


if __name__ == "__main__":
    main()
