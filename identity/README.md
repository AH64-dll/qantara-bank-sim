# Identity configuration (`bank-sim`, policy `ORG-1`)

This directory owns the synthetic OIDC client definitions and local Keycloak provisioning helper for ticket **F3** (controls `EG03`, `EG05`, `EG07`, `EG09`).

## Trust model

- **Keycloak (`bank-sim` realm)** authenticates synthetic principals and mints short-lived **EdDSA (`Ed25519`, `OKP`)** access tokens via scoped clients (`clients.json`) and `configure_pqc_realm.py` with bilingual English/Arabic display metadata (`en` / `ar`). Legacy `RS256` is disabled by default (`BANK_ALLOW_LEGACY_RSA_JWT=false`).
- **Banking core (`core/access/`, package `bank.access`)** verifies EdDSA (`Ed25519`) / ECDSA (`ES256`, `ES384`) signatures with strict JWK `kty`/`crv`/`alg` pinning against `${BANK_ISSUER}/.well-known/openid-configuration` and `jwks_uri`, checks `iss`, `exp`, `nbf`, `typ=Bearer`, and allowed `azp` client IDs, then resolves `(run, sub)` against PostgreSQL `organization.actor` and `organization.person`.
- **No cached authorization**: `OidcTokenVerifier` caches only JWKS public keys and short-lived session metadata. Every authorization, mandate, and approval check re-evaluates live PostgreSQL `organization.actor`, `organization.person`, `organization.role_grant` (including the entire `delegated_from` ancestor chain), and `organization.mandate` rows. Revoking a grant or actor immediately revokes access for already-issued tokens and cached sessions.
- **Loopback & synthetic only**: `provision-local.py` refuses non-loopback issuers, generates random per-run passwords into a mode `0600` ephemeral file, and never prints credentials or tokens to logs.
