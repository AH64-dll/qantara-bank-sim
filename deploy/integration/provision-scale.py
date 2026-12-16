#!/usr/bin/env python3
"""Provision configurable scaled synthetic Keycloak OIDC users for R1 load & multi-user tests.

Creates active household customer accounts and teller accounts in Keycloak `bank-sim`
without mutating existing I2 baseline personas, and writes 0600 credentials JSON.
Only targets loopback or approved test-environment Keycloak endpoints.
"""
from __future__ import annotations

import argparse
from concurrent.futures import ThreadPoolExecutor, as_completed
import json
import os
from pathlib import Path
import secrets
import sys
import threading
import urllib.error
import urllib.parse
import urllib.request

ROOT_DIR = Path(__file__).resolve().parent.parent.parent
sys.path.insert(0, str(ROOT_DIR / "identity"))
from configure_pqc_realm import ensure_eddsa_signing  # noqa: E402


def parse_issuer(issuer: str) -> tuple[str, str]:
    parsed = urllib.parse.urlparse(issuer)
    if parsed.scheme not in {"http", "https"}:
        sys.exit(f"Unsupported issuer scheme: {issuer}")
    parts = parsed.path.strip("/").split("/")
    if len(parts) != 2 or parts[0] != "realms" or not parts[1]:
        sys.exit(f"Unexpected realm issuer path: {issuer}")
    return f"{parsed.scheme}://{parsed.netloc}", parts[1]


def read_admin_password(env_file: Path) -> str:
    for line in env_file.read_text(encoding="utf-8").splitlines():
        for key in ("LOCAL_ID_PASSWORD=", "BANK_ID_PASSWORD="):
            if line.startswith(key):
                return line.split("=", 1)[1].strip()
    sys.exit(f"Admin password not found in {env_file}")


def http_json(
    url: str,
    *,
    method: str = "GET",
    headers: dict[str, str] | None = None,
    data: bytes | None = None,
) -> tuple[int, str]:
    req = urllib.request.Request(url, data=data, method=method, headers=headers or {})
    try:
        with urllib.request.urlopen(req, timeout=20) as resp:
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


def ensure_user(base_url: str, realm: str, token_box: list[str], lock: threading.Lock, username: str, first: str, last: str) -> dict:
    password = secrets.token_urlsafe(24)
    q = urllib.parse.quote(username, safe="")
    for attempt in range(3):
        with lock:
            token = token_box[0]
        headers = {"Authorization": f"Bearer {token}", "Content-Type": "application/json"}
        status, payload = http_json(f"{base_url}/admin/realms/{realm}/users?username={q}&exact=true", headers=headers)
        if status == 401 and attempt < 2:
            continue
        if status != 200:
            raise RuntimeError(f"Failed querying {username}: HTTP {status}")
        users = json.loads(payload)
        if not users:
            body = {
                "username": username,
                "enabled": True,
                "emailVerified": True,
                "firstName": first,
                "lastName": last,
                "email": f"{username}@synthetic.invalid",
                "credentials": [{"type": "password", "value": password, "temporary": False}],
            }
            st2, _ = http_json(
                f"{base_url}/admin/realms/{realm}/users",
                method="POST",
                headers=headers,
                data=json.dumps(body).encode("utf-8"),
            )
            if st2 not in (201, 204):
                raise RuntimeError(f"Failed creating {username}: HTTP {st2}")
            st3, p3 = http_json(f"{base_url}/admin/realms/{realm}/users?username={q}&exact=true", headers=headers)
            if st3 != 200:
                raise RuntimeError(f"Failed reloading {username}: HTTP {st3}")
            user_id = json.loads(p3)[0]["id"]
        else:
            user_id = users[0]["id"]
            st2, _ = http_json(
                f"{base_url}/admin/realms/{realm}/users/{user_id}/reset-password",
                method="PUT",
                headers=headers,
                data=json.dumps({"type": "password", "value": password, "temporary": False}).encode("utf-8"),
            )
            if st2 not in (200, 204):
                raise RuntimeError(f"Failed rotating password for {username}: HTTP {st2}")
        return {"username": username, "subject": user_id, "password": password}
    raise RuntimeError(f"Exhausted retries provisioning {username}")


def main() -> None:
    parser = argparse.ArgumentParser(description="Provision scaled synthetic OIDC users in Keycloak.")
    parser.add_argument("--issuer", default=os.environ.get("BANK_ISSUER", ""))
    parser.add_argument("--env-file", required=True)
    parser.add_argument("--run-prefix", required=True)
    parser.add_argument("--keycloak-customers", type=int, default=90)
    parser.add_argument("--keycloak-tellers", type=int, default=10)
    parser.add_argument("--workers", type=int, default=8)
    parser.add_argument("--out-file", required=True)
    args = parser.parse_args()

    if not args.issuer:
        sys.exit("--issuer or BANK_ISSUER is required")
    if args.keycloak_customers < 1 or args.keycloak_tellers < 1:
        sys.exit("Need at least 1 customer and 1 teller")

    base_url, realm = parse_issuer(args.issuer)
    admin_password = read_admin_password(Path(args.env_file))
    tok = get_admin_token(base_url, admin_password)
    ensure_eddsa_signing(base_url, realm, tok)
    token_box = [tok]
    lock = threading.Lock()

    specs: list[tuple[str, int, str, str, str]] = []
    for i in range(args.keycloak_customers):
        specs.append(("customer", i, f"r1-{args.run_prefix}-cust-{i:05d}", "Cust", f"S{i:05d}"))
    for i in range(args.keycloak_tellers):
        specs.append(("teller", i, f"r1-{args.run_prefix}-tell-{i:04d}", "Teller", f"S{i:04d}"))

    customers: list[dict | None] = [None] * args.keycloak_customers
    tellers: list[dict | None] = [None] * args.keycloak_tellers

    with ThreadPoolExecutor(max_workers=max(1, min(16, args.workers))) as pool:
        futs = {
            pool.submit(ensure_user, base_url, realm, token_box, lock, uname, first, last): (kind, idx)
            for kind, idx, uname, first, last in specs
        }
        for fut in as_completed(futs):
            kind, idx = futs[fut]
            rec = fut.result()
            rec["index"] = idx
            if kind == "customer":
                customers[idx] = rec
            else:
                tellers[idx] = rec

    out_path = Path(args.out_file)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    fd = os.open(out_path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as fh:
        json.dump({"runPrefix": args.run_prefix, "customers": customers, "tellers": tellers}, fh)

    print(
        f"Provisioned {len(customers)} active customers + {len(tellers)} active tellers "
        f"for prefix {args.run_prefix} in {realm}"
    )


if __name__ == "__main__":
    main()
