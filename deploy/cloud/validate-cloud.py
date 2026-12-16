#!/usr/bin/env python3
"""Offline structural & policy validator for deploy/cloud (Kustomize + Terraform + profile.example.json)."""
from __future__ import annotations

from pathlib import Path
import subprocess
import sys

ROOT = Path(__file__).resolve().parent.parent.parent


def main() -> None:
    cloud = ROOT / "deploy" / "cloud"
    res = subprocess.run(
        ["python3", str(ROOT / "deploy/config/validate_profile.py"), str(cloud / "profile.example.json")],
        text=True, capture_output=True,
    )
    if res.returncode != 0:
        sys.exit(f"Cloud profile validation failed: {res.stderr}")

    cm = (cloud / "k8s/configmap.yaml").read_text(encoding="utf-8")
    dep = (cloud / "k8s/bank-server-deployment.yaml").read_text(encoding="utf-8")
    loadgen = (cloud / "k8s/loadgen-job.yaml").read_text(encoding="utf-8")
    netpol = (cloud / "k8s/networkpolicy.yaml").read_text(encoding="utf-8")
    sec = (cloud / "k8s/secret.template.yaml").read_text(encoding="utf-8")
    tf_main = (cloud / "terraform/main.tf").read_text(encoding="utf-8")
    tf_vars = (cloud / "terraform/variables.tf").read_text(encoding="utf-8")

    assert 'PAYMENT_ADAPTER: "simulated"' in cm
    assert 'MESSAGE_ADAPTER: "simulated"' in cm
    assert 'BANK_WRITER_FENCING: "true"' in cm
    assert 'BANK_ALLOW_LEGACY_RSA_JWT: "false"' in cm
    assert 'BANK_BIND_HOST: "127.0.0.1"' in cm
    assert 'BANK_TLS_MIN_VERSION: "TLSv1.3"' in cm
    assert 'BANK_TLS_KEM_GROUPS: "X25519MLKEM768,X25519"' in cm
    assert 'BANK_TLS_CERT_ALG: "Ed25519"' in cm
    assert "qantara-tlsgateway" in dep and "containerPort: 8443" in dep
    assert "readOnlyRootFilesystem: true" in dep and "port: 80" not in dep
    assert "https://qantara-bank-server.qantara-bank-sim.svc" in loadgen
    assert "http://qantara-bank-server" not in loadgen
    assert "replicas: 1" in dep and "type: Recreate" in dep
    assert "runAsNonRoot: true" in dep and "path: /readyz" in dep and "path: /health" in dep
    assert "Egress" in netpol and "qantara-bank-sim" in netpol
    assert "__INJECT_FROM_SECRET_MANAGER__" in sec and "admin123" not in sec.lower()
    assert 'var.payment_adapter == "simulated"' in tf_main
    assert "public_internet_exposure" in tf_vars and "budget_usd_max" in tf_vars and "expires_utc" in tf_vars

    for p in cloud.rglob("*.yaml"):
        if "\t" in p.read_text(encoding="utf-8"):
            sys.exit(f"Forbidden tab indentation in {p}")

    print("CLOUD_BLUEPRINT_VALIDATE_OK k8s=6 terraform=3 status=UNPROVISIONED_ON_HOST")


if __name__ == "__main__":
    main()
