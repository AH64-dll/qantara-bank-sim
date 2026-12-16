#!/usr/bin/env python3
"""Validate Qantara deployment profiles fail-closed against profile.schema.json and EG01/EG07/DEPLOYMENT.md rules."""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import re
import sys

FORBIDDEN_SECRET_WORDS = (
    "password",
    "secret",
    "privatekey",
    "private_key",
    "apikey",
    "api_key",
    "token",
    "bearer",
    "credential",
    "admin123",
    "changeme",
)


FORBIDDEN_SECRET_PATTERNS = (
    re.compile(r"-----BEGIN [A-Z0-9 ]*(?:PRIVATE KEY|RSA|EC|OPENSSH)-----"),
    re.compile(r"[a-zA-Z][a-zA-Z0-9+.-]*://[^/\s:@]+:[^/\s@]+@"),
    re.compile(r"\beyJ[A-Za-z0-9_-]{10,}\.eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\b"),
    re.compile(r"\b(?:ghp_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|sk-[A-Za-z0-9]{20,}|AKIA[0-9A-Z]{16})\b"),
)


def check_no_secrets(obj: object, path: str = "$") -> list[str]:
    errs: list[str] = []
    if isinstance(obj, dict):
        for k, v in obj.items():
            kl = k.lower()
            if any(w in kl for w in FORBIDDEN_SECRET_WORDS):
                errs.append(f"{path}.{k}: secrets must never appear inside deployment profile configs")
            errs.extend(check_no_secrets(v, f"{path}.{k}"))
    elif isinstance(obj, list):
        for i, item in enumerate(obj):
            errs.extend(check_no_secrets(item, f"{path}[{i}]"))
    elif isinstance(obj, str):
        vl = obj.lower()
        if any(w in vl for w in ("admin123", "changeme", "real-bank", "instapay-prod", "swift-live", "password=", "bearer ")):
            errs.append(f"{path}: forbidden placeholder or real-payment reference detected")
        for pat in FORBIDDEN_SECRET_PATTERNS:
            if pat.search(obj):
                errs.append(f"{path}: embedded secret/credential material is forbidden in deployment profiles")
                break
    return errs


def validate_node(node: object, schema: dict, path: str = "$") -> list[str]:
    errs: list[str] = []
    if "const" in schema and node != schema["const"]:
        errs.append(f"{path}: expected const {schema['const']!r}, got {node!r}")
        return errs
    if "enum" in schema and node not in schema["enum"]:
        errs.append(f"{path}: value {node!r} not in allowed set {schema['enum']!r}")
        return errs
    t = schema.get("type")
    if t == "object":
        if not isinstance(node, dict):
            return [f"{path}: expected object"]
        for req in schema.get("required", []):
            if req not in node:
                errs.append(f"{path}: missing required key '{req}'")
        props = schema.get("properties", {})
        if schema.get("additionalProperties") is False:
            for k in node:
                if k not in props:
                    errs.append(f"{path}: unexpected key '{k}'")
        for k, subschema in props.items():
            if k in node:
                errs.extend(validate_node(node[k], subschema, f"{path}.{k}"))
    elif t == "string":
        if not isinstance(node, str):
            return [f"{path}: expected string"]
        if "minLength" in schema and len(node) < schema["minLength"]:
            errs.append(f"{path}: string length < {schema['minLength']}")
        if "pattern" in schema and not re.fullmatch(schema["pattern"], node):
            errs.append(f"{path}: '{node}' does not match /{schema['pattern']}/")
    elif t == "integer":
        if isinstance(node, bool) or not isinstance(node, int):
            return [f"{path}: expected integer"]
        if "minimum" in schema and node < schema["minimum"]:
            errs.append(f"{path}: {node} < minimum {schema['minimum']}")
        if "maximum" in schema and node > schema["maximum"]:
            errs.append(f"{path}: {node} > maximum {schema['maximum']}")
    elif t == "number":
        if isinstance(node, bool) or not isinstance(node, (int, float)):
            return [f"{path}: expected number"]
        if "minimum" in schema and node < schema["minimum"]:
            errs.append(f"{path}: {node} < minimum {schema['minimum']}")
    elif t == "boolean":
        if not isinstance(node, bool):
            return [f"{path}: expected boolean"]
    return errs


def main() -> None:
    parser = argparse.ArgumentParser(description="Validate a deployment profile JSON fail-closed.")
    parser.add_argument("profile_json")
    parser.add_argument("--schema", default=str(Path(__file__).resolve().with_name("profile.schema.json")))
    args = parser.parse_args()

    schema = json.loads(Path(args.schema).read_text(encoding="utf-8"))
    cfg = json.loads(Path(args.profile_json).read_text(encoding="utf-8"))

    errs = check_no_secrets(cfg) + validate_node(cfg, schema)
    if isinstance(cfg, dict) and isinstance(cfg.get("pool"), dict):
        if cfg["pool"].get("minIdle", 0) > cfg["pool"].get("maxSize", 0):
            errs.append("$.pool: minIdle cannot exceed maxSize")
    if isinstance(cfg, dict) and isinstance(cfg.get("governance"), dict):
        if cfg["governance"].get("publicAccessApproved") is not False:
            errs.append("$.governance.publicAccessApproved: must remain false pending legal review under EGYPT.md")

    if errs:
        for e in errs:
            print(f"PROFILE_INVALID: {e}", file=sys.stderr)
        sys.exit(2)

    canonical = json.dumps(cfg, sort_keys=True, separators=(",", ":")).encode("utf-8")
    fp = hashlib.sha256(canonical).hexdigest()
    print(json.dumps({
        "ok": True,
        "profile": cfg["profile"],
        "environmentLabel": cfg["environmentLabel"],
        "scaleProfile": cfg["scaleTarget"]["profileName"],
        "configFingerprintSha256": fp,
    }))


if __name__ == "__main__":
    main()
