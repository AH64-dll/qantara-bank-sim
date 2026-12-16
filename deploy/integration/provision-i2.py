#!/usr/bin/env python3
"""Provision scoped OIDC clients and per-run synthetic I2 institutional personas in loopback Keycloak.

Only targets loopback endpoints (127.0.0.1 / localhost). Never prints passwords or tokens.
Writes 0600 credentials JSON keyed by persona name.
"""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import secrets
import sys
import urllib.error
import urllib.parse
import urllib.request

ROOT_DIR = Path(__file__).resolve().parent.parent.parent
sys.path.insert(0, str(ROOT_DIR / "identity"))
from configure_pqc_realm import ensure_eddsa_signing  # noqa: E402


I2_PERSONAS = [
    ("tellerA", "teller-a", "Tariq", "TellerA"),
    ("tellerB", "teller-b", "Salma", "TellerB"),
    ("branchMgrB", "branch-mgr-b", "Omnia", "BranchMgrB"),
    ("staffOps", "staff-ops", "Youssef", "StaffOps"),
    ("corpPrep", "corp-prep", "Mona", "CorpPrep"),
    ("corpSign", "corp-sign", "Hossam", "CorpSign"),
    ("hh01", "hh-01", "Karim", "HouseholdOne"),
    ("hh02", "hh-02", "Nadia", "HouseholdTwo"),
    ("merch01", "merch-01", "Adel", "MerchantOne"),
    ("treasuryDealer", "treasury-dealer", "Hani", "TreasuryDealer"),
    ("treasuryReviewer", "treasury-reviewer", "Rania", "TreasuryReviewer"),
    ("riskAnalyst", "risk-analyst", "Tamer", "RiskAnalyst"),
    ("headOfRisk", "head-of-risk", "Laila", "HeadOfRisk"),
    ("complianceOfficer", "compliance-officer", "Dina", "ComplianceOfficer"),
    ("amlOfficer", "aml-officer", "Khaled", "AmlOfficer"),
    ("privacyOfficer", "privacy-officer", "Mariam", "PrivacyOfficer"),
    ("financeMaker", "finance-maker", "Samir", "FinanceMaker"),
    ("financeController", "finance-controller", "Heba", "FinanceController"),
    ("internalAuditor", "internal-auditor", "Sherif", "InternalAuditor"),
    ("extAud1", "ext-aud-1", "DrAmr", "ExternalAuditor1"),
    ("extAud2", "ext-aud-2", "DrNour", "ExternalAuditor2"),
    ("shareholder1", "shareholder-1", "Fawzy", "ShareholderOne"),
    ("ceoExec", "ceo-exec", "Maged", "ChiefExecutive"),
    ("supervisor", "supervisor", "CBE", "SimSupervisor"),
    ("simController", "sim-controller", "Ziad", "SimController"),
    ("techOps", "tech-ops", "Ramy", "TechOps"),
    ("nedChair", "ned-chair", "NedChair", "BoardChair"),
]


def assert_loopback(issuer: str) -> tuple[str, str]:
    parsed = urllib.parse.urlparse(issuer)
    if parsed.scheme != "http" or parsed.hostname not in {"127.0.0.1", "localhost"}:
        sys.exit(f"Refusing non-loopback issuer: {issuer}")
    parts = parsed.path.strip("/").split("/")
    if len(parts) != 2 or parts[0] != "realms" or not parts[1]:
        sys.exit(f"Unexpected realm issuer path: {issuer}")
    return f"{parsed.scheme}://{parsed.netloc}", parts[1]


def read_admin_password(env_file: Path) -> str:
    for line in env_file.read_text(encoding="utf-8").splitlines():
        if line.startswith(("LOCAL_ID_PASSWORD=", "BANK_ID_PASSWORD=")):
            return line.split("=", 1)[1].strip()
    sys.exit(f"LOCAL_ID_PASSWORD or BANK_ID_PASSWORD not found in {env_file}")


def http_json(
    url: str,
    *,
    method: str = "GET",
    headers: dict[str, str] | None = None,
    data: bytes | None = None,
) -> tuple[int, str]:
    req = urllib.request.Request(url, data=data, method=method, headers=headers or {})
    try:
        with urllib.request.urlopen(req, timeout=15) as resp:
            return resp.status, resp.read().decode("utf-8")
    except urllib.error.HTTPError as err:
        return err.code, err.read().decode("utf-8", errors="replace")


def get_admin_token(base_url: str, password: str) -> str:
    body = urllib.parse.urlencode(
        {
            "client_id": "admin-cli",
            "grant_type": "password",
            "username": "local-admin",
            "password": password,
        }
    ).encode("utf-8")
    status, payload = http_json(
        f"{base_url}/realms/master/protocol/openid-connect/token",
        method="POST",
        headers={"Content-Type": "application/x-www-form-urlencoded"},
        data=body,
    )
    if status != 200:
        sys.exit(f"Failed to obtain Keycloak admin token (HTTP {status})")
    return json.loads(payload)["access_token"]


def ensure_client(base_url: str, realm: str, token: str, client_def: dict) -> None:
    headers = {"Authorization": f"Bearer {token}", "Content-Type": "application/json"}
    cid = urllib.parse.quote(client_def["clientId"], safe="")
    status, payload = http_json(f"{base_url}/admin/realms/{realm}/clients?clientId={cid}", headers=headers)
    if status != 200:
        sys.exit(f"Failed to query client {client_def['clientId']} (HTTP {status})")
    if json.loads(payload):
        return
    status, _ = http_json(
        f"{base_url}/admin/realms/{realm}/clients",
        method="POST",
        headers=headers,
        data=json.dumps(client_def).encode("utf-8"),
    )
    if status not in (201, 204):
        sys.exit(f"Failed to create client {client_def['clientId']} (HTTP {status})")


def ensure_user(base_url: str, realm: str, token: str, username: str, first: str, last: str) -> dict:
    headers = {"Authorization": f"Bearer {token}", "Content-Type": "application/json"}
    q = urllib.parse.quote(username, safe="")
    status, payload = http_json(
        f"{base_url}/admin/realms/{realm}/users?username={q}&exact=true", headers=headers
    )
    if status != 200:
        sys.exit(f"Failed to query synthetic user {username} (HTTP {status})")
    users = json.loads(payload)
    password = secrets.token_urlsafe(24)
    if not users:
        user_body = {
            "username": username,
            "enabled": True,
            "emailVerified": True,
            "firstName": first,
            "lastName": last,
            "email": f"{username}@synthetic.invalid",
            "credentials": [{"type": "password", "value": password, "temporary": False}],
        }
        status, _ = http_json(
            f"{base_url}/admin/realms/{realm}/users",
            method="POST",
            headers=headers,
            data=json.dumps(user_body).encode("utf-8"),
        )
        if status not in (201, 204):
            sys.exit(f"Failed to create synthetic user {username} (HTTP {status})")
        status, payload = http_json(
            f"{base_url}/admin/realms/{realm}/users?username={q}&exact=true", headers=headers
        )
        users = json.loads(payload)
        user_id = users[0]["id"]
    else:
        user_id = users[0]["id"]
        reset_body = {"type": "password", "value": password, "temporary": False}
        status, _ = http_json(
            f"{base_url}/admin/realms/{realm}/users/{user_id}/reset-password",
            method="PUT",
            headers=headers,
            data=json.dumps(reset_body).encode("utf-8"),
        )
        if status not in (200, 204):
            sys.exit(f"Failed to rotate password for {username} (HTTP {status})")
    return {"username": username, "subject": user_id, "password": password}


def main() -> None:
    parser = argparse.ArgumentParser(description="Provision I2 institutional Keycloak clients and per-run users.")
    parser.add_argument("--issuer", default=os.environ.get("BANK_ISSUER", ""))
    parser.add_argument("--env-file", required=True)
    parser.add_argument("--clients-file", default="identity/clients.json")
    parser.add_argument("--run-prefix", required=True)
    parser.add_argument("--out-file", required=True)
    args = parser.parse_args()

    if not args.issuer:
        sys.exit("BANK_ISSUER or --issuer is required")
    base_url, realm = assert_loopback(args.issuer)
    admin_password = read_admin_password(Path(args.env_file))
    token = get_admin_token(base_url, admin_password)

    spec = json.loads(Path(args.clients_file).read_text(encoding="utf-8"))
    for client_def in spec["clients"]:
        ensure_client(base_url, realm, token, client_def)

    ensure_eddsa_signing(base_url, realm, token)

    users = {}
    for role_key, suffix, first, last in I2_PERSONAS:
        username = f"i2-{args.run_prefix}-{suffix}"
        users[role_key] = ensure_user(base_url, realm, token, username, first, last)

    out_path = Path(args.out_file)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    fd = os.open(out_path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as fh:
        json.dump(users, fh)

    print(f"Provisioned {len(users)} I2 institutional users for prefix {args.run_prefix} in {realm}")


if __name__ == "__main__":
    main()
