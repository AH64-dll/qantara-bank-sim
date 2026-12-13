# Identity configuration (`bank-sim`, policy `ORG-1`)

This directory owns the synthetic OIDC client definitions and local Keycloak provisioning helper for ticket **F3** (controls `EG03`, `EG05`, `EG07`, `EG09`).

## Trust model

- **Keycloak (`bank-sim` realm)** authenticates synthetic principals and mints short-lived RS256 access tokens via scoped clients (`clients.json`) with bilingual English/Arabic display metadata (`en` / `ar`).
- **Banking core (`core/access/`, package `bank.access`)** verifies RS256 signatures against `${BANK_ISSUER}/.well-known/openid-configuration` and `jwks_uri`, checks `iss`, `exp`, `nbf`, and allowed `azp` client IDs, then resolves `(run, sub)` against PostgreSQL `organization.actor` and `organization.person`.
- **No cached authorization**: `OidcTokenVerifier` caches only JWKS public keys and short-lived session metadata. Every authorization, mandate, and approval check re-evaluates live PostgreSQL `organization.actor`, `organization.person`, `organization.role_grant` (including the entire `delegated_from` ancestor chain), and `organization.mandate` rows. Revoking a grant or actor immediately revokes access for already-issued tokens and cached sessions.
- **Loopback & synthetic only**: `provision-local.py` refuses non-loopback issuers, generates random per-run passwords into a mode `0600` ephemeral file, and never prints credentials or tokens to logs.
