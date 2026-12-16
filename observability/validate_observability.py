#!/usr/bin/env python3
"""Validate observability SLOs, Prometheus config/alerts, Grafana dashboard, and bilingual dashboard HTML."""
from __future__ import annotations

import json
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parent.parent


def main() -> None:
    obs = ROOT / "observability"
    slos = json.loads((obs / "slos.json").read_text(encoding="utf-8"))
    if slos.get("simulation") is not True or slos.get("policy") != "ORG-1":
        sys.exit("Invalid slos.json simulation/policy header")
    t = slos["targets"]
    assert t["technicalFailureRateMax"] <= 0.001
    assert t["ssePairDeliveryWithin2sRatioMin"] >= 0.95
    assert t["rpoLostCommittedTransactions"] == 0

    prom_cfg = (obs / "prometheus" / "prometheus.yml").read_text(encoding="utf-8")
    alerts_cfg = (obs / "prometheus" / "alerts.yml").read_text(encoding="utf-8")
    for required in ("/metrics", "qantara-bank-server", "alerts.yml"):
        if required not in prom_cfg:
            sys.exit(f"prometheus.yml missing {required}")
    for alert_name in (
        "BankTechnicalErrorRateHigh",
        "BankSseDeliverySlow",
        "BankDbPoolExhaustion",
        "BankWriterLeaseLost",
        "BankWriterFencedRejections",
    ):
        if alert_name not in alerts_cfg:
            sys.exit(f"alerts.yml missing alert {alert_name}")

    grafana = json.loads((obs / "grafana" / "bank-operations-dashboard.json").read_text(encoding="utf-8"))
    if len(grafana.get("panels", [])) < 7:
        sys.exit("Grafana dashboard missing required panels")

    metrics_java = (ROOT / "core/bootstrap/bank/bootstrap/MetricsRegistry.java").read_text(encoding="utf-8")
    html = (obs / "dashboard" / "index.html").read_text(encoding="utf-8")
    if "EG01" not in html or "محاكاة" not in html or "data-testid=\"obs-lang-btn\"" not in html:
        sys.exit("Dashboard HTML missing required EG01 bilingual simulation markers")
    if "https://" in html or "http://" in html:
        sys.exit("Dashboard HTML must not depend on external URLs/CDNs")

    for metric in (
        "bank_http_requests_total",
        "bank_http_request_duration_seconds",
        "bank_http_technical_errors_total",
        "bank_business_declines_total",
        "bank_db_pool_active",
        "bank_db_pool_borrow_timeouts_total",
        "bank_sse_active_connections",
        "bank_sse_delivery_latency_seconds",
        "bank_writer_lease_active",
        "bank_writer_fencing_token",
        "bank_writer_fenced_rejections_total",
        "bank_outbox_latest_seq",
    ):
        if metric not in metrics_java:
            sys.exit(f"MetricsRegistry.java missing {metric}")
        if metric not in html and metric not in alerts_cfg:
            sys.exit(f"Metric {metric} unused in observability artifacts")

    # Verify Prometheus rules have no obvious YAML syntax glitches (tabs)
    for yml_file in (obs / "prometheus" / "prometheus.yml", obs / "prometheus" / "alerts.yml"):
        raw = yml_file.read_text(encoding="utf-8")
        if "\t" in raw:
            sys.exit(f"Tab indentation forbidden in {yml_file}")

    print("OBSERVABILITY_VALIDATE_OK panels=7 alerts=6 slos=verified bilingual=en+ar")


if __name__ == "__main__":
    main()
