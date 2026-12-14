#!/usr/bin/env python3
"""Independent static and contract verification for Milestone P3 channel clients."""

from __future__ import annotations

import json
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parents[2]

REQUIRED_DESIGN_SAMPLES = {
    "environment.simulated": ("Simulation · No real funds", "محاكاة · لا تُستخدم أموال حقيقية"),
    "account.available": ("Available balance", "الرصيد المتاح"),
    "payment.pending": ("Awaiting approval", "بانتظار الموافقة"),
    "payment.review": ("Review transfer", "مراجعة التحويل"),
    "payment.unknown": ("Checking transfer status", "جارٍ التحقق من حالة التحويل"),
    "payment.selfApproval": (
        "Another authorized person must approve this payment.",
        "يجب أن يعتمد هذه الدفعة شخص آخر مخوّل بذلك.",
    ),
}


def fail(msg: str) -> None:
    print(f"P3_STATIC_CHECK_FAIL: {msg}", file=sys.stderr)
    sys.exit(1)


def main() -> None:
    catalog_path = ROOT / "clients/web/apps/src/p3catalog.json"
    if not catalog_path.is_file():
        fail(f"Missing catalog {catalog_path}")
    catalog = json.loads(catalog_path.read_text(encoding="utf-8"))
    en = catalog.get("locales", {}).get("en", {})
    ar = catalog.get("locales", {}).get("ar", {})
    if not en or not ar:
        fail("Catalog locales.en or locales.ar missing")

    missing_ar = [k for k in en if not str(ar.get(k, "")).strip()]
    missing_en = [k for k in ar if not str(en.get(k, "")).strip()]
    if missing_ar or missing_en:
        fail(f"Locale parity failure: missing_ar={missing_ar} missing_en={missing_en}")

    for k, (exp_en, exp_ar) in REQUIRED_DESIGN_SAMPLES.items():
        if en.get(k) != exp_en or ar.get(k) != exp_ar:
            fail(f"DESIGN_SYSTEM sample mismatch for {k}: got ({en.get(k)!r}, {ar.get(k)!r})")

    if "2" not in en.get("receipt.eg10Body", "") or "15" not in en.get("receipt.eg10Body", ""):
        fail("English EG10 disclosure missing 2 / 15 working day windows")
    if "١٥" not in ar.get("receipt.eg10Body", "") or "يومي" not in ar.get("receipt.eg10Body", ""):
        fail("Arabic EG10 disclosure missing ٢ / ١٥ working day windows")

    # Verify design token alignment between design/tokens.json and Flutter tokens.dart
    tokens_json = json.loads((ROOT / "design/tokens.json").read_text(encoding="utf-8"))
    tokens_dart = (ROOT / "clients/mobile/lib/tokens.dart").read_text(encoding="utf-8")
    expected_colors = [
        tokens_json["color"]["surface"]["canvas"].lstrip("#").upper(),
        tokens_json["color"]["brand"]["primary"].lstrip("#").upper(),
        tokens_json["color"]["simulation"]["bg"].lstrip("#").upper(),
        tokens_json["color"]["simulation"]["border"].lstrip("#").upper(),
    ]
    for hex_val in expected_colors:
        if hex_val not in tokens_dart.upper():
            fail(f"Flutter tokens.dart missing aligned token color 0xFF{hex_val}")
    if "touchTargetMinPx = 44.0" not in tokens_dart or "largeScaleMultiplier = 1.3" not in tokens_dart:
        fail("Flutter tokens.dart missing touchTargetMinPx or largeScaleMultiplier alignment")

    # Verify Flutter i18n required copy
    mobile_i18n = (ROOT / "clients/mobile/lib/i18n.dart").read_text(encoding="utf-8")
    for k, (exp_en, exp_ar) in REQUIRED_DESIGN_SAMPLES.items():
        if exp_en not in mobile_i18n or exp_ar not in mobile_i18n:
            fail(f"Flutter i18n.dart missing required copy for {k}")

    # Verify native & Tauri structure
    required_files = [
        "clients/mobile/pubspec.yaml",
        "clients/mobile/lib/main.dart",
        "clients/mobile/lib/money.dart",
        "clients/mobile/lib/api_client.dart",
        "clients/mobile/lib/screens/personal_screen.dart",
        "clients/mobile/lib/screens/corporate_approval_screen.dart",
        "clients/mobile/test/mobile_journeys_test.dart",
        "clients/desktop/native-shell/Cargo.toml",
        "clients/desktop/native-shell/src/main.rs",
        "clients/desktop/native-shell/src/lib.rs",
        "clients/desktop/package-desktop.sh",
        "clients/desktop/src-tauri/Cargo.toml",
        "clients/desktop/src-tauri/build.rs",
        "clients/desktop/src-tauri/src/main.rs",
        "clients/desktop/src-tauri/tauri.conf.json",
        "clients/desktop/src-tauri/capabilities/default.json",
    ]
    for rel in required_files:
        if not (ROOT / rel).is_file():
            fail(f"Missing required P3 artifact: {rel}")

    tauri_conf = json.loads((ROOT / "clients/desktop/src-tauri/tauri.conf.json").read_text(encoding="utf-8"))
    if tauri_conf.get("build", {}).get("frontendDist") != "../dist":
        fail("Tauri tauri.conf.json frontendDist must point to ../dist")

    # Verify honest UNPROVISIONED_ON_HOST declarations
    desktop_status = (ROOT / "clients/desktop/PACKAGING_STATUS.md").read_text(encoding="utf-8")
    mobile_status = (ROOT / "clients/mobile/PACKAGING_STATUS.md").read_text(encoding="utf-8")
    if "tauri-webkit2gtk-linux" not in desktop_status or "UNPROVISIONED_ON_HOST" not in desktop_status:
        fail("clients/desktop/PACKAGING_STATUS.md must honestly mark tauri-webkit2gtk-linux as UNPROVISIONED_ON_HOST")
    for target in ("flutter-android", "flutter-ios"):
        if target not in mobile_status or "UNPROVISIONED_ON_HOST" not in mobile_status:
            fail(f"clients/mobile/PACKAGING_STATUS.md must honestly mark {target} as UNPROVISIONED_ON_HOST")

    # Security & simulation hygiene scan on client sources (no external CDNs, no token storage)
    source_globs = [
        *(ROOT / "clients/web/apps/src").rglob("*"),
        *(ROOT / "clients/desktop/src").rglob("*"),
        *(ROOT / "clients/kiosk/src").rglob("*"),
        *(ROOT / "clients/mobile/web-preview/src").rglob("*"),
        *(ROOT / "clients/mobile/lib").rglob("*.dart"),
    ]
    for path in source_globs:
        if not path.is_file() or path.suffix in {".png", ".pdf"}:
            continue
        text = path.read_text(encoding="utf-8")
        if re.search(r"https?://(?!127\.0\.0\.1|localhost)", text):
            fail(f"Unexpected external URL in client source {path.relative_to(ROOT)}")
        if "localStorage.setItem" in text or "sessionStorage.setItem" in text:
            fail(f"Storage token persistence pattern forbidden in {path.relative_to(ROOT)}")

    print(
        f"P3_STATIC_CHECK_OK catalogKeys={len(en)} samples={len(REQUIRED_DESIGN_SAMPLES)} sourceFilesChecked={len(source_globs)}"
    )


if __name__ == "__main__":
    main()
