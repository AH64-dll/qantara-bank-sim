# F4 Acceptance Suite (`acceptance/F4`)

Executable verification suite invoked by `./verify F4` from the repository root.

## Independence Boundary

- `acceptance/F4/verify_f4.py` executes the compiled `bankgen` CLI as a black box and independently verifies outputs using pure Python integer arithmetic.
- It reads Muse's `acceptance/fixtures/payroll.json` directly and never imports production Go calculation code.
- `simulation/generator/` never imports or reads `acceptance/fixtures/` or `acceptance/F4/`.
- `contracts/examples/manifest.json` and `contracts/examples/opening.json` are consumed verbatim without modification.

## Covered Checks (TICKETS.md F4, EG02, EG08)

1. **Unmodified F0 manifest & opening validation**: confirms `openingSha256` match, `format=bank.run.v1`, `engine=1.0.0`, `policy=ORG-1`, `chart=EGP-1`, and EG02 miniature-capital flag.
2. **Deterministic twice from one seed**: runs `bankgen generate` twice, compares raw NDJSON byte-for-byte (`diff -u` + SHA-256), verifies canonical ordering `(businessInstant, priority, actorId, actorSequence, eventId)`, verifies OpenAPI identifier compliance, and verifies maker-checker distinct principals.
3. **Independent payroll fixture match**: replays all posted ledger legs from `run1.ndjson` in Python integer piastres and asserts exact equality with `acceptance/fixtures/payroll.json` (`events`, `nonPostingEvents`, `closing`, `cashCountShortageAtBranchB`, and balance-sheet / GL identities).
4. **Idempotent single capital allocation & EG02**: confirms capital is allocated once in the 2-branch fixture, remains allocated once (`500000` piastres) across 5 branches and 3 days, passes 5,000,000,000 EGP (`500000000000` piastres) for `institutional-capital-v1`, and rejects below-minimum institutional runs.
5. **Recovery via checkpoint & resume**: pauses at ordinals 1, 3, 4, 6 and multi-hop `0 -> 2 -> 5 -> 7`, resumes to completion, and confirms concatenated NDJSON bytes, `streamDigest`, and `chainDigest` match the uninterrupted run without re-allocating capital. Also rejects tampered and mismatched checkpoints.
6. **Adversarial rejections (43 cases)**: rejects impossible role counts, unbalanced opening data (including per-book cross-book imbalance and fractional money), funding mismatches, strict limit violations, and policy/version mismatches.
7. **EG08 adverse stress scenario**: confirms deterministic generation and checkpoint/resume digest continuity for `adverse-stress-v1`.

## Usage

```sh
./verify F4
```

Evidence logs, NDJSON streams, checkpoints, checksums, and `report.json` are recorded under `evidence/F4/<UTC-timestamp>-<pid>/`.
