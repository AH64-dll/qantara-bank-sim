# Egyptian bank simulation

Synthetic EGP only. This workspace is under development. No external payment network or real customer data is supported. See [scope](PLAN.md), [ticket order](ROADMAP.md) and [acceptance criteria](TICKETS.md).

## Developer setup

See the [tested versions, local setup and recovery](BOOTSTRAP.md) for database and identity services.

Use Linux x86-64, Bash, Git, Python 3.12+, JDK 21, Go 1.26.4, Node 24.18.0 and npm 11.16.0. Set JAVA_HOME to the JDK if it is outside the normal search paths. The first build needs access to Gradle, Maven Central, the Go module proxy and npm.

```sh
./verify F0
```

F0 checks the Gradle 8.14.3 wrapper, OpenAPI 3.1 document, protobuf command round trip and generated Java and Go gRPC clients. It runs two clean builds and compares the Java, Go and TypeScript artifacts and decoded outputs. Verification cleans the build directory and reinstalls locked npm dependencies. Each invocation records a log and exit code under `evidence/<ticket>/<UTC time>-<pid>/`. Missing suites exit with status 2. A passing contract suite alone provides no assurance of banking readiness.

Run `python3 contracts/generate.py` after reviewing schema changes. Review generated source changes, then run `python3 contracts/generate.py --check`. The SHA-256 pins in `contracts/v1.lock.json` freeze both source definitions. Changes require explicit compatibility review, regenerated bindings and a coexistence plan for breaking revisions. To recover, restore the prior definitions, pins and generator together, regenerate and repeat F0.

The sample decoders are interoperability probes for synthetic fixtures. Authorization, eligibility and posting rules belong in the server. The CI workflow is configured locally and requires a separate hosted run.

## Try the simulation components

Run the deterministic two-branch payroll generator with the bundled inputs. It emits synthetic commands without sending them to the bank.

```sh
go run ./simulation/generator/cmd/bankgen generate \
    -manifest contracts/examples/manifest.json -opening contracts/examples/opening.json
./verify F4
```

The [generator guide](simulation/generator/README.md) covers pausing and resuming. For the Arabic and English mock workspaces, use the shared design app.

```sh
(cd clients/shared && npm ci --ignore-scripts && npm run dev)
```

Open the local URL printed by Vite and use Alt+L to switch languages. These screens use fixtures. To check the mock journeys, provision the pinned browser once and run the suite.

```sh
(cd clients/shared && ./node_modules/.bin/playwright install chromium)
./verify F5
```

## Verify a simulated banking day

Run `./verify D1` on a configured local host. The suite creates a disposable PostgreSQL and Keycloak stack, opens synthetic current accounts and posts a two-branch payroll. It restarts the stack between approval and retry. It checks the closing balances, then exercises reversal, hold capture and a second payroll. The test tears down its stack on exit. Its private evidence contains only synthetic identifiers and logs.

Run `acceptance/verify-export D1` to verify the committed revision without local edits. See the [review register](evidence/REVIEWS.md) for pending approvals. D1 exercises Java services directly. The integrated browser and HTTP service belong to D2.
