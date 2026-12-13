#!/usr/bin/env python3
"""Independent design, catalog, control, and fixture arithmetic verification for F5.

Kept separate from TypeScript production code per AGENTS.md.
"""

from __future__ import annotations

import json
import os
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parents[2]
DESIGN = ROOT / "design"
CONTRACTS = ROOT / "contracts"

REQUIRED_SAMPLE_COPY = {
    "environment.simulated": (
        "Simulation · No real funds",
        "محاكاة · لا تُستخدم أموال حقيقية",
    ),
    "account.available": ("Available balance", "الرصيد المتاح"),
    "payment.pending": ("Awaiting approval", "بانتظار الموافقة"),
    "payment.review": ("Review transfer", "مراجعة التحويل"),
    "payment.unknown": ("Checking transfer status", "جارٍ التحقق من حالة التحويل"),
    "payment.selfApproval": (
        "Another authorized person must approve this payment.",
        "يجب أن يعتمد هذه الدفعة شخص آخر مخوّل بذلك.",
    ),
}

REQUIRED_ICONS = {
    "simulation-flask",
    "clock",
    "check-circle",
    "arrows-sync",
    "shield-check",
    "x-octagon",
    "undo-arrow",
    "wifi-alert",
    "arrow-forward",
    "arrow-back",
    "lock-shield",
    "printer",
}


def load_json(path: pathlib.Path) -> dict:
    if not path.is_file():
        raise AssertionError(f"Missing required design asset: {path}")
    return json.loads(path.read_text(encoding="utf-8"))


def main() -> int:
    tokens = load_json(DESIGN / "tokens.json")
    catalog_v1 = load_json(DESIGN / "i18n" / "catalog.v1.json")
    catalog_v0 = load_json(DESIGN / "i18n" / "catalog.v0.json")
    fixtures = load_json(DESIGN / "fixtures" / "f5-fixtures.json")
    openapi = load_json(CONTRACTS / "openapi.json")
    manifest = load_json(CONTRACTS / "examples" / "manifest.json")

    # 1. Verify tokens structure, brand distinction (EG01), and icon meanings
    assert tokens["policy"] == manifest["policy"] == "ORG-1"
    assert tokens["chart"] == manifest["chart"] == "EGP-1"
    assert tokens["touchTargetMinPx"] >= 44
    assert REQUIRED_ICONS.issubset(set(tokens["iconMeanings"].keys()))
    assert tokens["iconMeanings"]["arrow-forward"]["mirrorInRtl"] is True
    assert tokens["iconMeanings"]["check-circle"]["mirrorInRtl"] is False
    for status_key in (
        "pendingApproval",
        "posted",
        "pendingSettlement",
        "settled",
        "rejected",
        "reversed",
        "unknown",
    ):
        assert status_key in tokens["color"]["status"], f"Missing status token {status_key}"
        assert "icon" in tokens["color"]["status"][status_key]

    # 2. Verify catalog v1 parity, non-empty translations, exact required copy, EG01 & EG10
    en = catalog_v1["locales"]["en"]
    ar = catalog_v1["locales"]["ar"]
    assert set(en.keys()) == set(ar.keys()), "EN and AR translation keys differ"
    assert len(en) >= 100, f"Expected rich bilingual catalog, got {len(en)} keys"
    for key, val in en.items():
        assert isinstance(val, str) and val.strip(), f"Empty EN translation for {key}"
    for key, val in ar.items():
        assert isinstance(val, str) and val.strip(), f"Empty AR translation for {key}"

    for key, (exp_en, exp_ar) in REQUIRED_SAMPLE_COPY.items():
        assert en[key] == exp_en, f"EN mismatch for {key}: {en[key]!r} != {exp_en!r}"
        assert ar[key] == exp_ar, f"AR mismatch for {key}: {ar[key]!r} != {exp_ar!r}"
        assert catalog_v0["locales"]["en"][key] == exp_en
        assert catalog_v0["locales"]["ar"][key] == exp_ar

    assert catalog_v1["humanReviewRequired"] is True
    assert "EG01" in en["environment.printHeader"] and "EG01" in ar["environment.printHeader"]
    assert "EG10" in en["receipt.eg10Title"] and "EG10" in ar["receipt.eg10Title"]
    assert "15" in en["receipt.eg10Body"] and "١٥" in ar["receipt.eg10Body"]

    # 3. Independent arithmetic check on Milestone 2 & F5 fixtures (no production TS code)
    m2 = {k: int(v) for k, v in fixtures["milestone2BalancesPiastres"].items()}
    assert m2["openingCapital"] == int(manifest["fundingPiastres"]) == 500_000
    assert m2["branchADeposit"] - m2["payrollAmount"] == m2["companyClosing"] == 700_000
    assert m2["payrollAmount"] - m2["branchBWithdrawal"] == m2["employeeClosing"] == 250_000
    assert m2["branchBOpeningCash"] - m2["branchBWithdrawal"] == m2["branchBClosingCash"] == 450_000
    assert m2["branchAClosingCash"] + m2["branchBClosingCash"] == m2["totalClosingCash"] == 1_450_000
    assert m2["companyClosing"] + m2["employeeClosing"] == m2["totalDeposits"] == 950_000
    assert m2["totalClosingCash"] == m2["totalDeposits"] + m2["openingCapital"]
    assert m2["shortageCountBranchB"] - m2["branchBClosingCash"] == m2["shortageDelta"] == -5_000

    # 4. Verify F5 payroll fixture against F0 OpenAPI Money pattern
    money_pattern = re.compile(openapi["components"]["schemas"]["Money"]["properties"]["piastres"]["pattern"])
    payroll_amount = fixtures["payrollContractFixture"]["amount"]
    assert payroll_amount["currency"] == "EGP"
    assert money_pattern.match(payroll_amount["piastres"])
    assert payroll_amount["piastres"] == "300000"

    valid_samples = {s["input"]: s["expectedPiastres"] for s in fixtures["moneyNormalizationSamples"]["valid"]}
    assert valid_samples["1,234.50"] == "123450"
    assert valid_samples["١٬٢٣٤٫٥٠"] == "123450"

    # 5. Verify device matrix & control documentation exist
    matrix_text = (DESIGN / "DEVICE_MATRIX.md").read_text(encoding="utf-8")
    for required_token in ("EG01", "EG10", "390", "1440", "1024", "A4", "PENDING_HUMAN_REVIEW"):
        assert required_token in matrix_text, f"Missing {required_token} in design/DEVICE_MATRIX.md"

    summary = {
        "check": "acceptance/F5/check_design.py",
        "status": "PASS",
        "catalogVersion": catalog_v1["catalogVersion"],
        "translationKeysCount": len(en),
        "policy": tokens["policy"],
        "chart": tokens["chart"],
        "scenario": fixtures["scenario"],
        "independentMilestone2Check": {
            "totalClosingCashPiastres": m2["totalClosingCash"],
            "totalDepositsPlusCapitalPiastres": m2["totalDeposits"] + m2["openingCapital"],
            "shortageDeltaPiastres": m2["shortageDelta"],
        },
    }

    evidence_dir = os.environ.get("EVIDENCE")
    if evidence_dir:
        out_path = pathlib.Path(evidence_dir) / "design-check.json"
        out_path.write_text(json.dumps(summary, indent=2), encoding="utf-8")

    print(
        f"PASS: F5 design check ({len(en)} bilingual keys, EG01/EG10 verified, independent Milestone 2 arithmetic balanced)."
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
