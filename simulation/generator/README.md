# F4 Deterministic Simulation Generator (`simulation/generator`)

Input manifests, opening balances and checkpoint files must use the exact JSON field names. Repeated names, explicit nulls, invalid UTF-8 and missing or extra checkpoint state words are rejected. Omit unused optional fields. Preserve the previous verified checkpoint when a resume fails.


Pure-Go (Go 1.26.4, module `bank`, stdlib + `bank/contracts/generated/go`) deterministic synthetic command generator implementing ticket **F4** per [SIMULATION.md](../../SIMULATION.md), [SCALE.md](../../SCALE.md), [API.md](../../API.md), [TICKETS.md](../../TICKETS.md), and [EGYPT.md](../../EGYPT.md).

All generated identities, accounts, amounts, and scenarios are **synthetic EGP only** (integer piastres strings). No external payment networks or real customer data are used, and passing simulation tests do not imply banking or regulatory authority.

## Capabilities

- **Policy & version validation (`validate.go`)**: Pins `format=bank.run.v1`, `engine=1.0.0`, `policy=ORG-1`, `chart=EGP-1`, `calendar=Africa/Cairo`, valid Gregorian `startDate`, supported `mode` (`manual|autonomous|hybrid`), and supported `scenario`. Rejects unknown JSON fields and trailing tokens.
- **Impossible role count rejection (`validate.go`, `actors.go`)**: Rejects negative/zero actor counts, missing preparers/signatories/employees for payroll steps, maker-checker separation breaches, under-staffed branches (`tellers < len(branches)`), duplicate/invalid branches or books, and single external auditor (`externalAuditors == 1`, EG05 requires 2 distinct auditors when configured).
- **Opening data balance & funding checks (`validate.go`, `money.go`)**: Verifies `openingSha256` against raw opening fixture bytes, rejects fractional/zero/negative/overflow piastres or non-EGP currency, balances debits and credits independently per `(book, currency, branch)` (supporting paired and line-mode entries so cross-book offsets are rejected), and aligns opening capital (`GL 3010`) with `fundingPiastres`.
- **Idempotent single capital allocation (`capital.go`)**: Allocates opening capital once per `(runId, openingSha256)` — never multiplied by branch count and never re-emitted across multi-day runs or checkpoint resumes. Conflicting re-allocation returns `ErrCapitalConflict`.
- **Strict limits (`validate.go`, `types.go`)**: Enforces positive `maxCommands`, `stopAfterDays`, `timeMultiplier`, branch/actor ceilings, estimated storage budget, and verifies planned commands never exceed `maxCommands`. In the Go API, a zero field in `Limits` inherits its engine ceiling. Positive fields can only tighten those ceilings. Negative fields fail validation. For example, `Limits{MaxBranches: 1}` rejects the two-branch fixture even with no explicit command ceiling.
- **Deterministic actors, PRNG & stable keys (`actors.go`, `prng.go`, `keys.go`)**: Generates sorted actors with distinct natural-person `principalId`s, domain-separated Xoshiro256** random streams per actor and scenario, and OpenAPI-compliant (`^[A-Za-z0-9._:-]{1,128}$`) `IdempotencyKey`, `ClientInstructionId`, and `EffectId` derived without retry counts.
- **Canonical ordering (`engine.go`)**: Orders commands strictly by `(businessInstant, priority, actorId, actorSequence, eventId)` and assigns contiguous 1-based ordinals.
- **Checkpoint & resume with digest continuity (`digest.go`, `engine.go`)**: Captures offsets, actor sequences, PRNG state, open obligations, bank snapshot reference, marshaled `crypto/sha256` state, hash chain digest, and checkpoint integrity digest. Resuming rejects tampered or mismatched checkpoints and reproduces the exact uninterrupted `streamDigest` and `chainDigest`.
- **Control alignment**:
  - **EG02 (Law 194/2020 Art. 64 assumption)**: Flags miniature fixtures below the 5,000,000,000 EGP (`500000000000` piastres) institutional reference minimum and enforces the minimum for `institutional-capital-v1`.
  - **EG08 (Law 194/2020 Art. 94 assumption)**: Supports deterministic adverse stress scenarios (`adverse-stress-v1`: `depositFlight`, `creditLoss`, `fundingDisruption`, `supervisoryReview`) with replay and checkpoint continuity.

## CLI Usage (`bankgen`)

Run directly with `go run ./simulation/generator/cmd/bankgen` or build a binary with `go build ./simulation/generator/cmd/bankgen`.

### 1. Validate the F0 manifest and opening fixture

```sh
go run ./simulation/generator/cmd/bankgen validate \
  -manifest contracts/examples/manifest.json \
  -opening contracts/examples/opening.json
```

### 2. Generate deterministic NDJSON commands and summary

```sh
go run ./simulation/generator/cmd/bankgen generate \
  -manifest contracts/examples/manifest.json \
  -opening contracts/examples/opening.json \
  -out /tmp/run1.ndjson \
  -summary /tmp/run1-summary.json
```

### 3. Pause at an ordinal and save a checkpoint

```sh
go run ./simulation/generator/cmd/bankgen generate \
  -manifest contracts/examples/manifest.json \
  -opening contracts/examples/opening.json \
  -stop-at-ordinal 3 \
  -out /tmp/prefix.ndjson \
  -checkpoint-out /tmp/checkpoint.json
```

### 4. Resume from checkpoint and verify identical stream digest

```sh
go run ./simulation/generator/cmd/bankgen resume \
  -manifest contracts/examples/manifest.json \
  -opening contracts/examples/opening.json \
  -checkpoint /tmp/checkpoint.json \
  -out /tmp/suffix.ndjson \
  -summary /tmp/resume-summary.json
```

Concatenating `/tmp/prefix.ndjson` and `/tmp/suffix.ndjson` matches `/tmp/run1.ndjson` byte-for-byte, and `resume-summary.json`'s `streamDigest` and `chainDigest` match `run1-summary.json`.

### 5. Inspect deterministic synthetic actors

```sh
go run ./simulation/generator/cmd/bankgen inspect-actors \
  -manifest contracts/examples/manifest.json \
  -opening contracts/examples/opening.json
```

## Testing

```sh
go test -v -race ./simulation/generator/...
./verify F4
```

The offline planner draws the complete schedule before dispatch. Saved random states describe the end of that planning pass. Resume regenerates the plan from its seed, verifies the exact dispatched prefix against the checkpoint, then emits only the remaining commands. The actor cursor counts commands in dispatch order. A repeated economic operation in one timeline is invalid. Use the explicit duplicateApproval step to model a retry. Each opening leg carries a single branch, so line-mode funding must balance within that branch.
