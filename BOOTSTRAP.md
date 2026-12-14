# Build and recovery baseline

The supported development host for this revision is Linux x86-64 with Bash and Git. The first verified host runs Fedora 44. Hosted Ubuntu CI and Docker Compose are configured and await separate qualification. The Windows Gradle launcher alone does not qualify Windows.

| Component | Local version or pin | Check |
| --- | --- | --- |
| Java | Temurin JDK 21.0.12+8, Gradle 8.14.3, Jackson 2.20.1, JUnit BOM 5.13.4 | `./gradlew jar contractSample` after generating vectors |
| Go | 1.26.4 | `go build ./contracts/samples/go` with an explicit output path |
| Worker wire protocol | protoc 3.25.9, grpc-java 1.86.0, grpc-go 1.86.0 | [Generated client tests](contracts/worker/README.md) |
| Node | 24.18.0, npm 11.16.0, TypeScript 5.9.3 | `npm ci --ignore-scripts` then `node_modules/.bin/tsc` |
| Host scripting | Python 3.14.3 tested, 3.12+ required | `python3 contracts/generate.py --check` |
| Containers | Rootless Podman 5.8.1, podman-compose 1.5.0 via uvx | `./verify F1` |
| Storage | PostgreSQL 17.7 alpine, JDBC 42.7.8 | [Compose image digests](deploy/local/compose.yaml) |
| Identity | Keycloak 26.4.7 in local development mode | Loopback discovery for the synthetic realm in F1 |

The project-local psql runner applies numbered migrations transactionally, under a PostgreSQL advisory lock. Reserve 001–009 for integration, 010–019 for accounting, 020–029 for identity and 030–043 for the bank day. Migration 043 preserves the original teller and records separate review evidence. Historical reviewed rows have no recorded note. Migration 042 binds cash counts to the open period and blocks rollover until independent variance review. Migration 041 protects closed accounts and records hold captures by business identifier. Migration 040 requires new product templates to start as drafts and retain independent review evidence. It preserves existing rows. Review expiry uses the simulated clock in the application. Name each file `NNN_description.sql`. Append forward changes to applied migrations. Missing files, duplicate numbers and modified checksums fail the run. Test upgrades on a restored copy. The simulation run registry anchors composite foreign keys.

## Local workspaces

Run these commands from the checkout. The first start downloads the pinned images. Each new workspace gets random credentials, separate loopback ports, its own realm and volumes. Only use synthetic data. The local development database owner is privileged. Do not deploy this development profile on a shared or public host.

```sh
deploy/local/bank lab create
deploy/local/bank lab status
deploy/local/bank lab sql -c 'TABLE public.bank_migrations'
deploy/local/bank lab restart
deploy/local/bank lab backup > .local/lab.dump
deploy/local/bank recovery create
deploy/local/bank recovery restore < .local/lab.dump
```

Use `down` to stop a workspace and retain volumes, then `up` to restart it. Only restore a trusted dump into a fresh workspace without writers. The snapshot covers the bank database only. The Keycloak realm has separate local storage. Reset a disposable workspace with `deploy/local/bank recovery destroy egsim_recovery` and create it again. Destroy removes the named project's volumes. Preserve any required backups outside its directory first. Generated credentials in `.local/`, local dumps and evidence must stay private.

## Evidence and open gates

Run `./verify F0` for contract regeneration, compatibility refusal, recovery and repeatable builds. Run `./verify F1` to create two temporary projects, exercise scoped keys, test restart and restore, then destroy only these projects. A failed or unavailable check blocks approval. See [execution cards](TICKETS.md) for subsequent commands. Local F1 checks neither writer failover nor point-in-time log replay. Those remain R1 targets. No release status is implied.

EG01 and EG07 refer to the [control register](EGYPT.md). F0 and F1 use API v1, ORG-1 and a synthetic two-branch fixture. The integration lead owns the bundle. Platform review covers client interoperability. Accounting review covers persistence. Public branding, operational authentication, hardening and legal applicability require separate reviews.

### Reproduce a reviewed commit

Run `acceptance/verify-export F0` or `acceptance/verify-export F1` to verify a clean archive of the current local commit even while unrelated work is in progress. The runner copies evidence back to the original checkout. It excludes all uncommitted changes. Local restore accepts only an unchanged workspace, imports into a separate staging database and checks the migration chain there. On promotion, PostgreSQL retains the prior empty database as `bank_before_restore` until that project is destroyed.

Disposable F1, F2 and F3 fixtures use the migrations through 009, 019 and 029 respectively. This retains the predecessor fixtures that predate account and instruction foreign keys. Regular local creation and D1 integration use the full migration chain. Backups without the initial registry migration are refused.

## Institutional finance

Migrations 070–073 introduce treasury and risk controls, financial statements and close checkpoints. Use `./acceptance/verify-export I1` to run a committed revision against a disposable stack. Inspect both JUnit summaries and `report.json` in the resulting evidence directory. Repeat the independent arithmetic checks with `python3 acceptance/I1/check_close.py path/to/report.json`. The suite compares interrupted and continuous runs for June 30 and December 31. Quarter close keeps income open. Year close transfers income into retained earnings. Each retry must use the initial cutoff and retained earnings branch.
