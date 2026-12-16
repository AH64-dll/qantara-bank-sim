# Simulation security and governance design

These are proposed engineering controls for a synthetic deployment. [EGYPT.md](EGYPT.md) tracks Egyptian applicability, evidence and unresolved review. No compliance certification is implied.

## Authorization matrix

| Principal | Allowed example | Required denial |
| --- | --- | --- |
| Customer or company preparer | Read owned accounts and submit authorized instructions | Another customer's statement or approval of own payroll |
| Company signatory | Approve a permitted immutable revision | Stale mandate, exceeded limit or same person under a second login |
| Teller and supervisor | Operate assigned till or review a discrepancy | Approving one's own adjustment |
| Finance and treasury | Prepare close or propose funding | Editing posted balances or pledging collateral twice |
| Risk, compliance and audit | Independently inspect assigned evidence | Suppressing findings through management roles |
| Supervisor and external auditor | Read specifically released evidence | Creating payments or broad access to unrelated cases |
| Simulation operator | Schedule synthetic shocks | Direct ledger edits or impersonating a signatory |
| Platform administrator | Manage deployment health | Implicit authority to approve money movements |

## Controls to implement and test

1. Use Keycloak with scoped clients, short-lived sessions and stronger authentication for privileged operations. Keep browser credentials in protected sessions and native tokens in platform secure storage. Clear kiosk sessions and cached receipts after timeout. Recheck grants and mandates at execution.
2. Default to denied access. Resolve actor to person, run, entity, branch, book, purpose and delegated limits. Separate submission and approval. Test revoked roles, expired grants, cross-run IDs and simultaneous approvals. Cover APIs, streams, exports and support tools.
3. Use encrypted transport (TLS 1.3 with hybrid post-quantum key exchange `X25519MLKEM768` and `Ed25519` identity certificates, zero RSA in JWT signing or transport certificates — crypto-agile `EdDSA` / `ES256` / `ES384` OIDC tokens only) and encrypted persistent stores and backups. Separate environment secrets, rotate credentials and record service identities. Restrict database writes by module ownership. Export audit evidence to separately controlled storage.
4. Log person or service ID, action, resource reference, policy version, decision, correlation ID and time. Keep denial evidence even after a business rollback. Exclude tokens, full identifiers, raw case content and sensitive form fields from telemetry. Test log redaction and restricted evidence access.
5. Use synthetic data and private test endpoints by default. Isolate real participant metadata from fixtures. Require review of retention and handling before collecting participant information. Verify payment and notification adapters target only the simulation.
6. During an incident isolate the affected run, suspend unsafe mutations, preserve evidence, restore into isolation and reconcile before reopening. Record owner, timeline, affected operations and reviewer sign-off.

Identity owns access tests. Operations owns recovery drills. Independent QA maps evidence to EG01–EG12 with the relevant domain owners and records unresolved assumptions separately.

See [Role and delegation matrix](ORGANIZATION.md) for the detailed specification.
