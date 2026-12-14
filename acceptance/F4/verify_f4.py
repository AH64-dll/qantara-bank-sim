#!/usr/bin/env python3
"""Independent black-box acceptance verifier for ticket F4.

Verifies simulation/generator exclusively via the compiled bankgen CLI binary
and independent Python integer arithmetic against:
  - contracts/examples/manifest.json (unmodified F0 manifest)
  - contracts/examples/opening.json  (unmodified F0 opening fixture)
  - acceptance/fixtures/payroll.json (Muse's independent QA expectations)

No production Go calculation code is imported or reused here.
"""

from __future__ import annotations

import copy
import hashlib
import json
import os
import re
import subprocess
import sys
import tempfile
from pathlib import Path

OPENAPI_ID_RE = re.compile(r"^[A-Za-z0-9._:-]{1,128}$")
ROOT = Path(__file__).resolve().parents[2]
MANIFEST_PATH = ROOT / "contracts" / "examples" / "manifest.json"
OPENING_PATH = ROOT / "contracts" / "examples" / "opening.json"
PAYROLL_FIXTURE_PATH = ROOT / "acceptance" / "fixtures" / "payroll.json"


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def run_cli(bin_path: str, args: list[str], expect_ok: bool = True) -> subprocess.CompletedProcess[str]:
    proc = subprocess.run(
        [bin_path, *args],
        cwd=str(ROOT),
        capture_output=True,
        text=True,
        check=False,
    )
    if expect_ok and proc.returncode != 0:
        raise AssertionError(
            f"CLI unexpectedly failed (rc={proc.returncode}): {args}\nstdout={proc.stdout}\nstderr={proc.stderr}"
        )
    if not expect_ok and proc.returncode == 0:
        raise AssertionError(
            f"CLI unexpectedly succeeded when rejection was required: {args}\nstdout={proc.stdout}"
        )
    return proc


def load_ndjson(path: Path) -> list[dict]:
    lines = [line for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]
    return [json.loads(line) for line in lines]


def write_case_files(tmp_dir: Path, name: str, manifest_obj: dict, opening_raw: bytes) -> tuple[Path, Path]:
    case_dir = tmp_dir / name
    case_dir.mkdir(parents=True, exist_ok=True)
    m_path = case_dir / "manifest.json"
    o_path = case_dir / "opening.json"
    m_path.write_text(json.dumps(manifest_obj, indent=2) + "\n", encoding="utf-8")
    o_path.write_bytes(opening_raw)
    return m_path, o_path


def verify_independent_payroll_fixture(commands: list[dict], payroll_fixture: dict) -> dict:
    """Independently replay double-entry ledger legs from the generated stream
    using pure Python integer arithmetic and compare against Muse's payroll.json."""
    posting_cmds = [c for c in commands if c.get("postsLedger") is True]
    expected_events = payroll_fixture["events"]
    if len(posting_cmds) != len(expected_events):
        raise AssertionError(
            f"Expected {len(expected_events)} posting commands, got {len(posting_cmds)}"
        )

    # Check step-by-step posting alignment against acceptance/fixtures/payroll.json.
    step_to_fixture_name = {
        "opening": "opening",
        "deposit": "deposit",
        "approve": "approvedPayroll",
        "withdraw": "withdrawal",
    }
    for idx, (cmd, exp) in enumerate(zip(posting_cmds, expected_events, strict=True), start=1):
        actual_name = step_to_fixture_name.get(cmd["step"])
        if actual_name != exp["name"]:
            raise AssertionError(f"Event {idx}: expected {exp['name']}, got {cmd['step']} ({actual_name})")
        if exp["sequence"] != idx:
            raise AssertionError(f"Fixture sequence mismatch at {idx}")
        legs = cmd.get("ledgerLegs") or []
        if len(legs) != 1:
            raise AssertionError(f"Event {idx} ({cmd['step']}): expected 1 double-entry leg, got {len(legs)}")
        leg = legs[0]
        if leg["debitGl"] != exp["debit"]["gl"] or leg["creditGl"] != exp["credit"]["gl"]:
            raise AssertionError(
                f"Event {idx} GL mismatch: actual=({leg['debitGl']},{leg['creditGl']}) "
                f"expected=({exp['debit']['gl']},{exp['credit']['gl']})"
            )
        if leg["piastres"] != exp["amountPiastres"] or cmd["amountPiastres"] != exp["amountPiastres"]:
            raise AssertionError(
                f"Event {idx} amount mismatch: actual={leg['piastres']} expected={exp['amountPiastres']}"
            )

    # Verify non-posting events (submission, rejectedSelfApproval) post exactly 0 piastres.
    non_post_map = {c["step"]: c for c in commands if c["step"] in ("submit", "denySelf")}
    if len(non_post_map) != 2:
        raise AssertionError("Missing submit or denySelf command in stream")
    for step_name in ("submit", "denySelf"):
        c = non_post_map[step_name]
        if c.get("postsLedger") is not False:
            raise AssertionError(f"{step_name} must not post to ledger")
        if c.get("ledgerLegs"):
            raise AssertionError(f"{step_name} must have zero ledger legs")
    if non_post_map["denySelf"]["expectedHttpStatus"] != 403:
        raise AssertionError("denySelf must expect HTTP 403 SELF_APPROVAL")
    for np_exp in payroll_fixture["nonPostingEvents"]:
        if np_exp["postedAmountPiastres"] != "0":
            raise AssertionError(f"Unexpected non-zero nonPostingEvent in fixture: {np_exp}")

    # Independent integer-piastres ledger rebuild from generated ledgerLegs.
    balances = {
        "company": 0,
        "employee": 0,
        "cashA": 0,
        "cashB": 0,
        "capital": 0,
    }
    gross_debits = 0
    gross_credits = 0
    gl_debits: dict[str, int] = {}
    gl_credits: dict[str, int] = {}

    for cmd in posting_cmds:
        for leg in cmd["ledgerLegs"]:
            amt = int(leg["piastres"])
            if amt <= 0 or str(amt) != leg["piastres"]:
                raise AssertionError(f"Invalid piastres string in leg: {leg['piastres']}")
            gross_debits += amt
            gross_credits += amt
            gl_debits[leg["debitGl"]] = gl_debits.get(leg["debitGl"], 0) + amt
            gl_credits[leg["creditGl"]] = gl_credits.get(leg["creditGl"], 0) + amt

            # Assets (1020 cash): debit increases, credit decreases.
            if leg["debitGl"] == "1020" and leg["debitAccount"] == "branch-cash-A":
                balances["cashA"] += amt
            elif leg["debitGl"] == "1020" and leg["debitAccount"] == "branch-cash-B":
                balances["cashB"] += amt
            if leg["creditGl"] == "1020" and leg["creditAccount"] == "branch-cash-A":
                balances["cashA"] -= amt
            elif leg["creditGl"] == "1020" and leg["creditAccount"] == "branch-cash-B":
                balances["cashB"] -= amt

            # Liabilities (2010 deposits) & Equity (3010 capital): credit increases, debit decreases.
            if leg["creditGl"] == "2010" and leg["creditAccount"] == "company-a":
                balances["company"] += amt
            elif leg["creditGl"] == "2010" and leg["creditAccount"] == "employee-b":
                balances["employee"] += amt
            if leg["debitGl"] == "2010" and leg["debitAccount"] == "company-a":
                balances["company"] -= amt
            elif leg["debitGl"] == "2010" and leg["debitAccount"] == "employee-b":
                balances["employee"] -= amt

            if leg["creditGl"] == "3010":
                balances["capital"] += amt
            if leg["debitGl"] == "3010":
                balances["capital"] -= amt

    total_cash = balances["cashA"] + balances["cashB"]
    actual_closing = {
        "company": str(balances["company"]),
        "employee": str(balances["employee"]),
        "cashA": str(balances["cashA"]),
        "cashB": str(balances["cashB"]),
        "capital": str(balances["capital"]),
        "totalCash": str(total_cash),
        "grossDebits": str(gross_debits),
        "grossCredits": str(gross_credits),
    }

    expected_closing = payroll_fixture["closing"]
    if actual_closing != expected_closing:
        raise AssertionError(
            f"Independent ledger rebuild mismatch!\nactual:   {actual_closing}\nexpected: {expected_closing}"
        )

    # Fundamental accounting identity: Assets == Liabilities + Capital.
    if total_cash != balances["company"] + balances["employee"] + balances["capital"]:
        raise AssertionError("Balance sheet identity violated: totalCash != company + employee + capital")
    if gross_debits != gross_credits:
        raise AssertionError("Trial balance violated: grossDebits != grossCredits")

    # Cross-check CHART.md GL totals (1020 debit net 1,450,000; 2010 credit net 950,000; 3010 credit net 500,000).
    net_1020 = gl_debits.get("1020", 0) - gl_credits.get("1020", 0)
    net_2010 = gl_credits.get("2010", 0) - gl_debits.get("2010", 0)
    net_3010 = gl_credits.get("3010", 0) - gl_debits.get("3010", 0)
    if (net_1020, net_2010, net_3010) != (1450000, 950000, 500000):
        raise AssertionError(f"GL net balances mismatch: 1020={net_1020}, 2010={net_2010}, 3010={net_3010}")

    return actual_closing


def main() -> int:
    if len(sys.argv) != 3:
        print("Usage: verify_f4.py <bankgen-bin> <evidence-dir>", file=sys.stderr)
        return 2

    bin_path = sys.argv[1]
    evidence_dir = Path(sys.argv[2])
    evidence_dir.mkdir(parents=True, exist_ok=True)

    manifest_raw = MANIFEST_PATH.read_bytes()
    opening_raw = OPENING_PATH.read_bytes()
    payroll_fixture = json.loads(PAYROLL_FIXTURE_PATH.read_text(encoding="utf-8"))
    base_manifest = json.loads(manifest_raw.decode("utf-8"))

    checks_passed: list[dict] = []

    def record(name: str, details: dict) -> None:
        checks_passed.append({"check": name, "status": "PASS", "details": details})
        print(f"[PASS] {name}")

    # ------------------------------------------------------------------
    # 1. Validate unmodified F0 manifest and opening fixture
    # ------------------------------------------------------------------
    actual_opening_sha = sha256_bytes(opening_raw)
    if actual_opening_sha != base_manifest["openingSha256"]:
        raise AssertionError("F0 manifest openingSha256 does not match contracts/examples/opening.json")
    val_proc = run_cli(bin_path, ["validate", "-manifest", str(MANIFEST_PATH), "-opening", str(OPENING_PATH)])
    val_report = json.loads(val_proc.stdout)
    assert val_report["valid"] is True
    assert val_report["format"] == "bank.run.v1"
    assert val_report["policy"] == "ORG-1"
    assert val_report["chart"] == "EGP-1"
    assert val_report["capitalAssessment"]["controlId"] == "EG02"
    assert val_report["capitalAssessment"]["belowInstitutionalMinimum"] is True
    record("f0_manifest_validate", {
        "runId": val_report["runId"],
        "manifestSha256": val_report["manifestSha256"],
        "openingSha256": actual_opening_sha,
        "eg02BelowInstitutionalMinimum": True,
    })

    # ------------------------------------------------------------------
    # 2. Generate identical ordered inputs twice from one seed
    # ------------------------------------------------------------------
    run1_ndjson = evidence_dir / "run1.ndjson"
    run2_ndjson = evidence_dir / "run2.ndjson"
    run1_sum_path = evidence_dir / "run1-summary.json"
    run2_sum_path = evidence_dir / "run2-summary.json"

    run_cli(bin_path, [
        "generate", "-manifest", str(MANIFEST_PATH), "-opening", str(OPENING_PATH),
        "-out", str(run1_ndjson), "-summary", str(run1_sum_path),
    ])
    run_cli(bin_path, [
        "generate", "-manifest", str(MANIFEST_PATH), "-opening", str(OPENING_PATH),
        "-out", str(run2_ndjson), "-summary", str(run2_sum_path),
    ])

    raw1 = run1_ndjson.read_bytes()
    raw2 = run2_ndjson.read_bytes()
    if raw1 != raw2:
        raise AssertionError("Two runs from identical seed produced differing NDJSON output")

    sum1 = json.loads(run1_sum_path.read_text(encoding="utf-8"))
    sum2 = json.loads(run2_sum_path.read_text(encoding="utf-8"))
    raw_sha = sha256_bytes(raw1)
    assert sum1["streamDigest"] == sum2["streamDigest"] == raw_sha
    assert sum1["chainDigest"] == sum2["chainDigest"]

    cmds1 = load_ndjson(run1_ndjson)
    assert len(cmds1) == 7
    # Verify canonical ordering and OpenAPI identifier compliance.
    sort_keys = []
    for idx, c in enumerate(cmds1, start=1):
        assert c["ordinal"] == idx
        for field in ("runId", "eventId", "actorId", "principalId", "idempotencyKey"):
            assert OPENAPI_ID_RE.match(c[field]), f"Invalid OpenAPI ID in {field}: {c[field]}"
        if c.get("clientInstructionId"):
            assert OPENAPI_ID_RE.match(c["clientInstructionId"])
        sort_keys.append((c["businessInstant"], c["priority"], c["actorId"], c["actorSequence"], c["eventId"]))
    assert sort_keys == sorted(sort_keys), "Commands are not in canonical deterministic order"
    # Distinct preparer vs signatory principals.
    assert cmds1[2]["principalId"] == cmds1[3]["principalId"]
    assert cmds1[2]["principalId"] != cmds1[4]["principalId"]
    record("deterministic_twice_same_seed", {
        "commandCount": len(cmds1),
        "streamDigest": raw_sha,
        "chainDigest": sum1["chainDigest"],
        "byteIdentical": True,
    })

    # ------------------------------------------------------------------
    # 3. Independent verification against Muse's acceptance/fixtures/payroll.json
    # ------------------------------------------------------------------
    rebuilt_closing = verify_independent_payroll_fixture(cmds1, payroll_fixture)
    record("independent_payroll_fixture_match", {
        "fixture": str(PAYROLL_FIXTURE_PATH.relative_to(ROOT)),
        "fixtureSha256": sha256_bytes(PAYROLL_FIXTURE_PATH.read_bytes()),
        "rebuiltClosing": rebuilt_closing,
        "expectedClosing": payroll_fixture["closing"],
    })

    # Also verify Branch B cash count shortage step matches payroll.json cashCountShortageAtBranchB.
    with tempfile.TemporaryDirectory(prefix="f4-accept-") as tmp_str:
        tmp_dir = Path(tmp_str)

        shortage_m = copy.deepcopy(base_manifest)
        shortage_m["timeline"] = [
            "opening", "deposit", "submit", "denySelf", "approve", "withdraw", "cashShortage", "close"
        ]
        sm_path, so_path = write_case_files(tmp_dir, "cash-shortage", shortage_m, opening_raw)
        shortage_out = tmp_dir / "cash-shortage" / "stream.ndjson"
        run_cli(bin_path, ["generate", "-manifest", str(sm_path), "-opening", str(so_path), "-out", str(shortage_out)])
        shortage_cmds = load_ndjson(shortage_out)
        short_cmd = [c for c in shortage_cmds if c["step"] == "cashShortage"][0]
        assert short_cmd["postsLedger"] is False
        exp_short = payroll_fixture["cashCountShortageAtBranchB"]
        assert short_cmd["payload"]["bookCashPiastres"] == exp_short["bookCashBPiastres"]
        assert short_cmd["payload"]["countedCashPiastres"] == exp_short["countedCashBPiastres"]
        assert short_cmd["payload"]["shortagePiastres"] == exp_short["shortagePiastres"]
        assert short_cmd["payload"]["preserveOriginalLedger"] is True
        record("independent_cash_shortage_fixture_match", {
            "shortagePiastres": exp_short["shortagePiastres"],
            "postsLedger": False,
        })

        # ------------------------------------------------------------------
        # 4. Capital allocated strictly once (multi-branch, multi-day, EG02)
        # ------------------------------------------------------------------
        assert sum1["capitalAllocationCount"] == 1
        assert sum1["capitalPiastres"] == "500000"
        assert sum(1 for c in cmds1 if c["operation"] == "BOOTSTRAP_OPENING") == 1

        multi_m = copy.deepcopy(base_manifest)
        multi_m["branches"] = ["A", "B", "C", "D", "E"]
        multi_m["actors"] = {"preparers": 1, "signatories": 1, "employees": 1, "tellers": 5}
        multi_m["stopAfterDays"] = 3
        multi_m["maxCommands"] = 100
        mm_path, mo_path = write_case_files(tmp_dir, "multi-branch-day", multi_m, opening_raw)
        multi_out = tmp_dir / "multi-branch-day" / "stream.ndjson"
        multi_sum_path = tmp_dir / "multi-branch-day" / "summary.json"
        run_cli(bin_path, [
            "generate", "-manifest", str(mm_path), "-opening", str(mo_path),
            "-out", str(multi_out), "-summary", str(multi_sum_path),
        ])
        multi_sum = json.loads(multi_sum_path.read_text(encoding="utf-8"))
        multi_cmds = load_ndjson(multi_out)
        assert multi_sum["capitalAllocationCount"] == 1
        assert multi_sum["capitalPiastres"] == "500000"
        assert sum(1 for c in multi_cmds if c["operation"] == "BOOTSTRAP_OPENING") == 1

        # EG02: 5 billion EGP institutional capital passes; below-minimum institutional fails.
        inst_opening = json.dumps([{
            "book": "CONV", "currency": "EGP", "branch": "B",
            "debit": "1100", "credit": "3010", "piastres": "500000000000",
        }]).encode("utf-8")
        inst_m = copy.deepcopy(base_manifest)
        inst_m["scenario"] = "institutional-capital-v1"
        inst_m["openingSha256"] = sha256_bytes(inst_opening)
        inst_m["fundingPiastres"] = "500000000000"
        inst_m["timeline"] = ["opening", "close"]
        im_path, io_path = write_case_files(tmp_dir, "eg02-pass", inst_m, inst_opening)
        inst_sum_path = tmp_dir / "eg02-pass" / "summary.json"
        run_cli(bin_path, [
            "generate", "-manifest", str(im_path), "-opening", str(io_path),
            "-out", str(tmp_dir / "eg02-pass" / "stream.ndjson"), "-summary", str(inst_sum_path),
        ])
        inst_sum = json.loads(inst_sum_path.read_text(encoding="utf-8"))
        assert inst_sum["capitalAssessment"]["belowInstitutionalMinimum"] is False
        assert inst_sum["capitalAllocationCount"] == 1

        inst_low_m = copy.deepcopy(base_manifest)
        inst_low_m["scenario"] = "institutional-capital-v1"
        inst_low_m["timeline"] = ["opening", "close"]
        low_opening = opening_raw.replace(b"1020", b"1100")
        inst_low_m["openingSha256"] = sha256_bytes(low_opening)
        ilm_path, ilo_path = write_case_files(tmp_dir, "eg02-reject-below-min", inst_low_m, low_opening)
        run_cli(bin_path, ["validate", "-manifest", str(ilm_path), "-opening", str(ilo_path)], expect_ok=False)

        record("capital_allocated_once_and_eg02", {
            "f0OpeningCount": 1,
            "multiBranch5Day3OpeningCount": 1,
            "multiBranch5Day3CapitalPiastres": "500000",
            "eg02Institutional5BPass": True,
            "eg02BelowMinimumInstitutionalRejected": True,
        })

        # ------------------------------------------------------------------
        # 5. Recovery: checkpoint & resume across multiple ordinals + multi-hop
        # ------------------------------------------------------------------
        for stop_ord in (1, 3, 4, 6):
            prefix_path = evidence_dir / f"prefix-ord{stop_ord}.ndjson"
            suffix_path = evidence_dir / f"suffix-ord{stop_ord}.ndjson"
            cp_path = evidence_dir / f"checkpoint-ord{stop_ord}.json"
            res_sum_path = evidence_dir / f"resume-ord{stop_ord}-summary.json"

            run_cli(bin_path, [
                "generate", "-manifest", str(MANIFEST_PATH), "-opening", str(OPENING_PATH),
                "-stop-at-ordinal", str(stop_ord),
                "-out", str(prefix_path), "-checkpoint-out", str(cp_path),
            ])
            run_cli(bin_path, [
                "resume", "-manifest", str(MANIFEST_PATH), "-opening", str(OPENING_PATH),
                "-checkpoint", str(cp_path),
                "-out", str(suffix_path), "-summary", str(res_sum_path),
            ])
            combined_bytes = prefix_path.read_bytes() + suffix_path.read_bytes()
            if combined_bytes != raw1:
                raise AssertionError(f"Resume from ordinal {stop_ord} did not reproduce uninterrupted stream")
            res_sum = json.loads(res_sum_path.read_text(encoding="utf-8"))
            assert res_sum["streamDigest"] == raw_sha
            assert res_sum["chainDigest"] == sum1["chainDigest"]
            assert res_sum["capitalAllocationCount"] == 1
            suffix_cmds = load_ndjson(suffix_path)
            assert all(c["operation"] != "BOOTSTRAP_OPENING" for c in suffix_cmds)

        # Multi-hop: 0 -> 2 -> 5 -> 7
        h1_out, h1_cp = tmp_dir / "h1.ndjson", tmp_dir / "h1.cp.json"
        h2_out, h2_cp = tmp_dir / "h2.ndjson", tmp_dir / "h2.cp.json"
        h3_out, h3_sum = tmp_dir / "h3.ndjson", tmp_dir / "h3.sum.json"
        run_cli(bin_path, [
            "generate", "-manifest", str(MANIFEST_PATH), "-opening", str(OPENING_PATH),
            "-stop-at-ordinal", "2", "-out", str(h1_out), "-checkpoint-out", str(h1_cp),
        ])
        run_cli(bin_path, [
            "resume", "-manifest", str(MANIFEST_PATH), "-opening", str(OPENING_PATH),
            "-checkpoint", str(h1_cp), "-stop-at-ordinal", "5", "-out", str(h2_out), "-checkpoint-out", str(h2_cp),
        ])
        run_cli(bin_path, [
            "resume", "-manifest", str(MANIFEST_PATH), "-opening", str(OPENING_PATH),
            "-checkpoint", str(h2_cp), "-out", str(h3_out), "-summary", str(h3_sum),
        ])
        assert h1_out.read_bytes() + h2_out.read_bytes() + h3_out.read_bytes() == raw1
        assert json.loads(h3_sum.read_text(encoding="utf-8"))["streamDigest"] == raw_sha

        # Adversarial checkpoints: tampered digest and mismatched seed must fail.
        tampered_cp = json.loads((evidence_dir / "checkpoint-ord3.json").read_text(encoding="utf-8"))
        tampered_cp["ordinal"] = 4
        tampered_cp_path = tmp_dir / "tampered.cp.json"
        tampered_cp_path.write_text(json.dumps(tampered_cp), encoding="utf-8")
        run_cli(bin_path, [
            "resume", "-manifest", str(MANIFEST_PATH), "-opening", str(OPENING_PATH),
            "-checkpoint", str(tampered_cp_path),
        ], expect_ok=False)

        original = (evidence_dir / "checkpoint-ord3.json").read_text(encoding="utf-8")
        extra_word = json.loads(original)
        next(iter(extra_word["rngStates"].values()))["s"].append(0)
        for variant in (original.replace('"ordinal"', '"Ordinal"', 1),
                        '{"ordinal":1,' + original[1:],
                        json.dumps(extra_word)):
            if variant == original:
                raise AssertionError("checkpoint mutation did not apply")
            tampered_cp_path.write_text(variant, encoding="utf-8")
            run_cli(bin_path, [
                "resume", "-manifest", str(MANIFEST_PATH), "-opening", str(OPENING_PATH),
                "-checkpoint", str(tampered_cp_path),
            ], expect_ok=False)

        diff_seed_m = copy.deepcopy(base_manifest)
        diff_seed_m["seed"] = 99
        ds_path, do_path = write_case_files(tmp_dir, "diff-seed", diff_seed_m, opening_raw)
        run_cli(bin_path, [
            "resume", "-manifest", str(ds_path), "-opening", str(do_path),
            "-checkpoint", str(evidence_dir / "checkpoint-ord3.json"),
        ], expect_ok=False)

        record("checkpoint_resume_digest_continuity", {
            "testedOrdinals": [1, 3, 4, 6],
            "multiHop": "0->2->5->7",
            "tamperedCheckpointRejected": True,
            "ambiguousCheckpointRejections": 3,
            "mismatchedSeedCheckpointRejected": True,
            "streamDigest": raw_sha,
        })

        # ------------------------------------------------------------------
        # 6. Adversarial checks: roles, unbalanced opening, funding, limits, versions
        # ------------------------------------------------------------------
        adversarial_cases: list[tuple[str, dict, bytes]] = []

        def add_manifest_case(name: str, mutator) -> None:
            m = copy.deepcopy(base_manifest)
            mutator(m)
            adversarial_cases.append((name, m, opening_raw))

        def add_opening_case(name: str, opening_obj, manifest_mutator=None) -> None:
            raw = json.dumps(opening_obj).encode("utf-8")
            m = copy.deepcopy(base_manifest)
            m["openingSha256"] = sha256_bytes(raw)
            if manifest_mutator:
                manifest_mutator(m)
            adversarial_cases.append((name, m, raw))

        # Impossible role counts
        add_manifest_case("role-negative-tellers", lambda m: m["actors"].update({"tellers": -1}))
        add_manifest_case("role-zero-preparers", lambda m: m["actors"].update({"preparers": 0}))
        add_manifest_case("role-zero-signatories", lambda m: m["actors"].update({"signatories": 0}))
        add_manifest_case("role-zero-employees", lambda m: m["actors"].update({"employees": 0}))
        add_manifest_case("role-fewer-tellers-than-branches", lambda m: m["actors"].update({"tellers": 1}))
        add_manifest_case("role-zero-all-actors", lambda m: m["actors"].update({"preparers": 0, "signatories": 0, "employees": 0, "tellers": 0}))
        add_manifest_case("role-empty-branches", lambda m: m.update({"branches": []}))
        add_manifest_case("role-single-branch-payroll", lambda m: m.update({"branches": ["A"]}))
        add_manifest_case("role-single-auditor-eg05", lambda m: m["actors"].update({"externalAuditors": 1}))

        # Unbalanced opening & funding mismatches
        add_manifest_case("opening-wrong-sha256", lambda m: m.update({"openingSha256": "0" * 64}))
        add_opening_case("opening-empty", [])
        add_opening_case("opening-missing-credit", [{"book": "CONV", "currency": "EGP", "branch": "B", "debit": "1020", "credit": "", "piastres": "500000"}])
        add_opening_case("opening-missing-debit", [{"book": "CONV", "currency": "EGP", "branch": "B", "debit": "", "credit": "3010", "piastres": "500000"}])
        add_opening_case("opening-same-gl", [{"book": "CONV", "currency": "EGP", "branch": "B", "debit": "1020", "credit": "1020", "piastres": "500000"}])
        add_opening_case("opening-unequal-debit-credit", [{"book": "CONV", "currency": "EGP", "branch": "B", "debit": "1020", "credit": "3010", "debitPiastres": "500000", "creditPiastres": "499999"}])
        add_opening_case("opening-line-unbalanced", [
            {"book": "CONV", "currency": "EGP", "branch": "B", "side": "DEBIT", "account": "1020", "piastres": "500000"},
            {"book": "CONV", "currency": "EGP", "branch": "B", "side": "CREDIT", "account": "3010", "piastres": "450000"},
        ])
        add_opening_case("opening-cross-book-unbalanced", [
            {"book": "CONV", "currency": "EGP", "branch": "B", "side": "DEBIT", "account": "1020", "piastres": "500000"},
            {"book": "ISL", "currency": "EGP", "branch": "B", "side": "CREDIT", "account": "3010", "piastres": "500000"},
        ], lambda m: m.update({"books": ["CONV", "ISL"]}))
        add_opening_case("opening-fractional-money", [{"book": "CONV", "currency": "EGP", "branch": "B", "debit": "1020", "credit": "3010", "piastres": "500000.50"}])
        add_opening_case("opening-zero-money", [{"book": "CONV", "currency": "EGP", "branch": "B", "debit": "1020", "credit": "3010", "piastres": "0"}])
        add_opening_case("opening-usd-currency", [{"book": "CONV", "currency": "USD", "branch": "B", "debit": "1020", "credit": "3010", "piastres": "500000"}])
        add_opening_case("opening-funding-mismatch", [{"book": "CONV", "currency": "EGP", "branch": "B", "debit": "1020", "credit": "3010", "piastres": "600000"}])
        add_manifest_case("overflow-actors", lambda m: m["actors"].update({"customers":2**63-1}))
        add_manifest_case("missing-opening-step", lambda m: m.update({"timeline":["deposit", "close"]}))
        add_opening_case("unlisted-opening-debit", [{"book": "CONV", "currency": "EGP", "branch": "B", "debit":"9999", "credit":"3010", "piastres":"500000"}])
        add_manifest_case("duplicate-approval", lambda m: m.update(timeline=["opening", "submit", "approve", "approve", "close"]))
        add_manifest_case("duplicate-deposit", lambda m: m.update(timeline=["opening", "deposit", "deposit", "close"]))
        add_manifest_case("invalid-year-zero", lambda m: m.update(startDate="0000-01-01"))
        add_manifest_case("invalid-year-rollover", lambda m: m.update(startDate="9999-12-31", stopAfterDays=2))
        add_manifest_case("opening-duplicate-step", lambda m: m.update({"timeline": ["opening", "opening", "close"]}))

        # Strict limits
        add_manifest_case("limit-zero-maxCommands", lambda m: m.update({"maxCommands": 0}))
        add_manifest_case("limit-maxCommands-below-timeline", lambda m: m.update({"maxCommands": 3}))
        add_manifest_case("limit-maxCommands-above-ceiling", lambda m: m.update({"maxCommands": 2_000_000}))
        add_manifest_case("limit-zero-stopAfterDays", lambda m: m.update({"stopAfterDays": 0}))
        add_manifest_case("limit-zero-timeMultiplier", lambda m: m.update({"timeMultiplier": 0}))

        # Policy & version checks
        add_manifest_case("version-wrong-format", lambda m: m.update({"format": "bank.run.v2"}))
        add_manifest_case("version-wrong-engine", lambda m: m.update({"engine": "2.0.0"}))
        add_manifest_case("policy-wrong-org", lambda m: m.update({"policy": "ORG-2"}))
        add_manifest_case("policy-wrong-chart", lambda m: m.update({"chart": "USD-1"}))
        add_manifest_case("policy-unknown-scenario", lambda m: m.update({"scenario": "unapproved-v1"}))
        add_manifest_case("policy-wrong-calendar", lambda m: m.update({"calendar": "UTC"}))
        add_manifest_case("policy-unknown-mode", lambda m: m.update({"mode": "live"}))
        add_manifest_case("policy-invalid-date", lambda m: m.update({"startDate": "2026-02-29"}))
        add_manifest_case("policy-unknown-field", lambda m: m.update({"extraUnknownField": 123}))

        add_manifest_case("seed-case-alias", lambda m: m.update(Seed=73))
        add_manifest_case("actor-case-alias", lambda m: m["actors"].update(Tellers=2))
        add_manifest_case("actor-null", lambda m: m["actors"].update(customers=None))
        for name, prefix in [("duplicate", b'"piastres":"1",'), ("case-alias", b'"Piastres":"500000",')]:
            raw = opening_raw.replace(b'{', b'{' + prefix, 1)
            adversarial_cases.append(("opening-" + name, dict(base_manifest, openingSha256=sha256_bytes(raw)), raw))

        for case_name, m_obj, o_raw in adversarial_cases:
            cm_path, co_path = write_case_files(tmp_dir, case_name, m_obj, o_raw)
            run_cli(bin_path, ["validate", "-manifest", str(cm_path), "-opening", str(co_path)], expect_ok=False)

        record("adversarial_rejections", {
            "totalRejectedCases": len(adversarial_cases),
            "caseNames": [name for name, _, _ in adversarial_cases],
        })

        # ------------------------------------------------------------------
        # 7. EG08 adverse stress scenario determinism & checkpoint resume
        # ------------------------------------------------------------------
        stress_m = copy.deepcopy(base_manifest)
        stress_m["scenario"] = "adverse-stress-v1"
        stress_m["timeline"] = [
            "opening", "deposit", "depositFlight", "creditLoss",
            "fundingDisruption", "supervisoryReview", "close",
        ]
        st_m_path, st_o_path = write_case_files(tmp_dir, "eg08-stress", stress_m, opening_raw)
        st_run1 = tmp_dir / "eg08-stress" / "run1.ndjson"
        st_run2 = tmp_dir / "eg08-stress" / "run2.ndjson"
        st_sum1 = tmp_dir / "eg08-stress" / "sum1.json"
        st_prefix = tmp_dir / "eg08-stress" / "prefix.ndjson"
        st_cp = tmp_dir / "eg08-stress" / "cp.json"
        st_suffix = tmp_dir / "eg08-stress" / "suffix.ndjson"
        st_rsum = tmp_dir / "eg08-stress" / "rsum.json"

        run_cli(bin_path, ["generate", "-manifest", str(st_m_path), "-opening", str(st_o_path), "-out", str(st_run1), "-summary", str(st_sum1)])
        run_cli(bin_path, ["generate", "-manifest", str(st_m_path), "-opening", str(st_o_path), "-out", str(st_run2)])
        assert st_run1.read_bytes() == st_run2.read_bytes()

        run_cli(bin_path, [
            "generate", "-manifest", str(st_m_path), "-opening", str(st_o_path),
            "-stop-at-ordinal", "4", "-out", str(st_prefix), "-checkpoint-out", str(st_cp),
        ])
        run_cli(bin_path, [
            "resume", "-manifest", str(st_m_path), "-opening", str(st_o_path),
            "-checkpoint", str(st_cp), "-out", str(st_suffix), "-summary", str(st_rsum),
        ])
        assert st_prefix.read_bytes() + st_suffix.read_bytes() == st_run1.read_bytes()
        st_s1 = json.loads(st_sum1.read_text(encoding="utf-8"))
        st_rs = json.loads(st_rsum.read_text(encoding="utf-8"))
        assert st_s1["streamDigest"] == st_rs["streamDigest"]
        assert st_s1["capitalAllocationCount"] == 1
        record("eg08_adverse_stress_determinism_and_resume", {
            "controlId": "EG08",
            "streamDigest": st_s1["streamDigest"],
            "capitalAllocationCount": 1,
        })

    report = {
        "ticket": "F4",
        "status": "PASS",
        "controls": ["EG02", "EG08"],
        "disclaimer": "Synthetic EGP simulation verification only; does not establish live banking or regulatory authority.",
        "inputs": {
            "manifestPath": str(MANIFEST_PATH.relative_to(ROOT)),
            "manifestSha256": sha256_bytes(manifest_raw),
            "openingPath": str(OPENING_PATH.relative_to(ROOT)),
            "openingSha256": actual_opening_sha,
            "payrollFixturePath": str(PAYROLL_FIXTURE_PATH.relative_to(ROOT)),
            "payrollFixtureSha256": sha256_bytes(PAYROLL_FIXTURE_PATH.read_bytes()),
        },
        "skippedChecks": [],
        "checks": checks_passed,
    }
    (evidence_dir / "report.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print(f"F4 independent acceptance passed ({len(checks_passed)} check groups, {len(adversarial_cases)} adversarial rejections).")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
