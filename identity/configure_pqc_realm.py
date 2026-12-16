#!/usr/bin/env python3
"""Configure Keycloak realms for zero-RSA EdDSA (Ed25519) OIDC token signing.

Creates/verifies an active `eddsa-generated` Ed25519 key provider and sets
the realm defaultSignatureAlgorithm to `EdDSA` (never falling back to RS256).
"""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import sys
import urllib.error
import urllib.parse
import urllib.request


def _http_json(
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


def parse_issuer(issuer: str, *, require_loopback: bool = False) -> tuple[str, str]:
    parsed = urllib.parse.urlparse(issuer)
    if require_loopback and (parsed.scheme != "http" or parsed.hostname not in {"127.0.0.1", "localhost"}):
        sys.exit(f"Refusing non-loopback issuer: {issuer}")
    if parsed.scheme not in {"http", "https"}:
        sys.exit(f"Unsupported issuer scheme: {issuer}")
    parts = parsed.path.strip("/").split("/")
    if len(parts) != 2 or parts[0] != "realms" or not parts[1]:
        sys.exit(f"Unexpected realm issuer path: {issuer}")
    return f"{parsed.scheme}://{parsed.netloc}", parts[1]


def ensure_eddsa_signing(base_url: str, realm: str, admin_token: str) -> str:
    """Idempotently enable Ed25519 (EdDSA) signing as the default realm algorithm and return its kid."""
    headers = {"Authorization": f"Bearer {admin_token}", "Content-Type": "application/json"}

    st, realm_raw = _http_json(f"{base_url}/admin/realms/{realm}", headers=headers)
    if st != 200:
        raise RuntimeError(f"Failed loading realm {realm}: HTTP {st} {realm_raw}")
    realm_obj = json.loads(realm_raw)
    parent_id = realm_obj.get("id") or realm

    st, comps_raw = _http_json(
        f"{base_url}/admin/realms/{realm}/components?type=org.keycloak.keys.KeyProvider",
        headers=headers,
    )
    if st != 200:
        raise RuntimeError(f"Failed querying KeyProvider components: HTTP {st} {comps_raw}")
    comps = json.loads(comps_raw)

    has_ed25519 = any(
        c.get("providerId") == "eddsa-generated"
        and c.get("config", {}).get("active", ["true"])[0] == "true"
        and c.get("config", {}).get("enabled", ["true"])[0] == "true"
        and c.get("config", {}).get("eddsaEllipticCurveKey", ["Ed25519"])[0] == "Ed25519"
        for c in comps
    )

    if not has_ed25519:
        provider_body = {
            "name": "ed25519-generated",
            "providerId": "eddsa-generated",
            "providerType": "org.keycloak.keys.KeyProvider",
            "parentId": parent_id,
            "config": {
                "priority": ["200"],
                "enabled": ["true"],
                "active": ["true"],
                "eddsaEllipticCurveKey": ["Ed25519"],
            },
        }
        st_post, post_err = _http_json(
            f"{base_url}/admin/realms/{realm}/components",
            method="POST",
            headers=headers,
            data=json.dumps(provider_body).encode("utf-8"),
        )
        if st_post not in (201, 204):
            raise RuntimeError(f"Failed creating eddsa-generated KeyProvider: HTTP {st_post} {post_err}")

    if realm_obj.get("defaultSignatureAlgorithm") != "EdDSA":
        realm_obj["defaultSignatureAlgorithm"] = "EdDSA"
        st_put, put_err = _http_json(
            f"{base_url}/admin/realms/{realm}",
            method="PUT",
            headers=headers,
            data=json.dumps(realm_obj).encode("utf-8"),
        )
        if st_put not in (200, 204):
            raise RuntimeError(f"Failed setting defaultSignatureAlgorithm=EdDSA: HTTP {st_put} {put_err}")

    ensure_bank_audience_mappers(base_url, realm, admin_token)

    st_jwks, jwks_raw = _http_json(f"{base_url}/realms/{realm}/protocol/openid-connect/certs")
    if st_jwks != 200:
        raise RuntimeError(f"Failed querying JWKS: HTTP {st_jwks}")
    keys = json.loads(jwks_raw).get("keys", [])
    for k in keys:
        if k.get("kty") == "OKP" and k.get("crv") == "Ed25519" and k.get("alg") == "EdDSA" and k.get("use", "sig") == "sig":
            return str(k["kid"])
    raise RuntimeError(f"Ed25519 EdDSA signing key missing from JWKS after configuration: {keys}")


def ensure_bank_audience_mappers(base_url: str, realm: str, admin_token: str) -> None:
    """Ensure bank OIDC clients permit HTTPS callbacks and emit 'bank-api' inside `aud`."""
    target_clients = {"bank-web", "bank-ops", "bank-audit", "bank-kiosk", "bank-worker"}
    headers = {"Authorization": f"Bearer {admin_token}", "Content-Type": "application/json"}
    st, clients_raw = _http_json(f"{base_url}/admin/realms/{realm}/clients", headers=headers)
    if st != 200:
        raise RuntimeError(f"Failed listing clients in {realm}: HTTP {st} {clients_raw}")
    for c in json.loads(clients_raw):
        cid_str = c.get("clientId", "")
        if cid_str not in target_clients:
            continue
        uuid = c["id"]
        uris = c.get("redirectUris") or []
        if "http://127.0.0.1:*" in uris and "https://127.0.0.1:*" not in uris:
            updated_client = dict(c)
            updated_client["redirectUris"] = list(uris) + ["https://127.0.0.1:*"]
            st_u, u_err = _http_json(
                f"{base_url}/admin/realms/{realm}/clients/{uuid}",
                method="PUT",
                headers=headers,
                data=json.dumps(updated_client).encode("utf-8"),
            )
            if st_u not in (200, 204):
                raise RuntimeError(f"Failed adding HTTPS redirectUri to {cid_str}: HTTP {st_u} {u_err}")

        st_m, mappers_raw = _http_json(
            f"{base_url}/admin/realms/{realm}/clients/{uuid}/protocol-mappers/models",
            headers=headers,
        )
        if st_m != 200:
            raise RuntimeError(f"Failed listing mappers for {cid_str}: HTTP {st_m} {mappers_raw}")
        desired_config = {
            "included.custom.audience": "bank-api",
            "id.token.claim": "false",
            "access.token.claim": "true",
        }
        existing_mapper = next(
            (m for m in json.loads(mappers_raw) if m.get("name") == "bank-api-audience"),
            None,
        )
        if existing_mapper is not None:
            cur_cfg = existing_mapper.get("config") or {}
            if (
                existing_mapper.get("protocol") == "openid-connect"
                and existing_mapper.get("protocolMapper") == "oidc-audience-mapper"
                and cur_cfg.get("included.custom.audience") == "bank-api"
                and cur_cfg.get("access.token.claim") == "true"
            ):
                continue
            repaired = dict(existing_mapper)
            repaired["protocol"] = "openid-connect"
            repaired["protocolMapper"] = "oidc-audience-mapper"
            repaired_cfg = dict(cur_cfg)
            repaired_cfg.update(desired_config)
            repaired["config"] = repaired_cfg
            st_r, r_err = _http_json(
                f"{base_url}/admin/realms/{realm}/clients/{uuid}/protocol-mappers/models/{existing_mapper['id']}",
                method="PUT",
                headers=headers,
                data=json.dumps(repaired).encode("utf-8"),
            )
            if st_r not in (200, 204):
                raise RuntimeError(f"Failed repairing audience mapper for {cid_str}: HTTP {st_r} {r_err}")
            continue

        mapper = {
            "name": "bank-api-audience",
            "protocol": "openid-connect",
            "protocolMapper": "oidc-audience-mapper",
            "config": desired_config,
        }
        st_p, p_err = _http_json(
            f"{base_url}/admin/realms/{realm}/clients/{uuid}/protocol-mappers/models",
            method="POST",
            headers=headers,
            data=json.dumps(mapper).encode("utf-8"),
        )
        if st_p not in (201, 204):
            raise RuntimeError(f"Failed adding audience mapper to {cid_str}: HTTP {st_p} {p_err}")


def _read_admin_password(env_file: Path) -> str:
    for line in env_file.read_text(encoding="utf-8").splitlines():
        if line.startswith(("LOCAL_ID_PASSWORD=", "BANK_ID_PASSWORD=")):
            return line.split("=", 1)[1].strip()
    sys.exit(f"LOCAL_ID_PASSWORD or BANK_ID_PASSWORD not found in {env_file}")


def _get_admin_token(base_url: str, password: str) -> str:
    body = urllib.parse.urlencode(
        {
            "client_id": "admin-cli",
            "grant_type": "password",
            "username": "local-admin",
            "password": password,
        }
    ).encode("utf-8")
    st, payload = _http_json(
        f"{base_url}/realms/master/protocol/openid-connect/token",
        method="POST",
        headers={"Content-Type": "application/x-www-form-urlencoded"},
        data=body,
    )
    if st != 200:
        sys.exit(f"Failed to obtain Keycloak admin token (HTTP {st})")
    return json.loads(payload)["access_token"]


def main() -> None:
    parser = argparse.ArgumentParser(description="Configure loopback Keycloak realm for EdDSA (Ed25519) signing.")
    parser.add_argument("--issuer", default=os.environ.get("BANK_ISSUER", ""))
    parser.add_argument("--env-file", required=True)
    args = parser.parse_args()
    if not args.issuer:
        sys.exit("BANK_ISSUER or --issuer is required")
    base_url, realm = parse_issuer(args.issuer, require_loopback=True)
    pw = _read_admin_password(Path(args.env_file))
    tok = _get_admin_token(base_url, pw)
    kid = ensure_eddsa_signing(base_url, realm, tok)
    print(f"KEYCLOAK_EDDSA_READY realm={realm} alg=EdDSA crv=Ed25519 kid={kid}")


if __name__ == "__main__":
    main()
