# Hybrid deployment plan

The same simulated bank must run locally, on private servers and in the cloud. Deployment location is independent of whether humans or autonomous actors operate the bank. The following topology and tools are proposed defaults.

## Deployment profiles

| Target | Intended use | Proposed packaging | Minimum evidence |
| --- | --- | --- | --- |
| Local | Developer and agent workspaces, offline scenario replay after setup | Docker Compose with a unique project name, ports and volumes per workspace | Start from empty storage, run smoke and payroll tests, restart, then reset one workspace without changing a second |
| Private servers | Shared integration, staff training and recovery exercises | Versioned container images on private infrastructure with persistent storage and an independent backup destination | Deploy from a clean host, upgrade, restore into isolation and reconcile the small profile |
| Cloud | Elastic load generation, scale qualification and recovery drills | Same images with infrastructure as code, optional Kubernetes and managed dependencies | Recreate the environment, run the common suite and small profile, measure larger profiles within budget, then verify teardown |

All targets support both books and the same bilingual application interfaces. Native clients select an environment through deployment configuration and display a persistent simulation and environment label. Record client builds alongside server versions.

## State and release boundaries

- Each deployment owns a separate simulation, identity configuration, credentials, journal, event streams and backup destination. One accounting service owns postings to one authoritative transactional database per simulation. Running all three targets never requires a network connection between their ledgers.
- Build server images once per release and promote by immutable digest. Pin migrations, dependency versions, API contracts, scenario manifests and translation catalogs. Keep endpoints, secrets, resource limits, storage and replica counts in environment configuration. Never bundle a shared administrator password.
- Move reproducible scenarios using synthetic fixtures, seeds and ordered inputs. For a stateful move, pause and drain writers, record a frozen journal manifest with its digest, database log position and pending operation IDs, take a consistent snapshot, restore in isolation and reconcile before enabling a single destination writer. Keep the source fenced. After new writes, reconcile those changes before any failback.
- Use simulated payment and messaging adapters in all profiles. Fail startup when an adapter points to a real payment service. Bind local services to loopback by default. Keep shared environments private unless separately approved for public access under [the Egyptian review plan](EGYPT.md).
- Before provisioning a load run, record the owner, target, budget, expiry and cleanup procedure. Bound generator traffic to the selected test environment. Keep the reset operation scoped to disposable simulation IDs. Preserve audit evidence and independently stored recovery copies.

## Agent handoff and release checks

1. **Platform** publishes one configuration schema and repeatable setup, status, migration, backup, restore and teardown procedures for all three profiles. Document how to identify the target before any destructive action.
2. **Accounting and simulation** provide a versioned fixture and expected journal, pending obligations and close totals. **Identity** supplies isolated test roles. **Channels** verify both languages against each target.
3. **Independent QA** runs the [payroll fixture](PLAN.md#milestone-2-acceptance-scenario) and [dual banking tests](INSTITUTION.md#dual-banking-contract) on all targets. Compare business outcomes using stable fixture IDs. Exclude environment-specific timestamps and generated infrastructure IDs. Expect payroll closing cash of 14,500 EGP, deposits of 9,500 EGP and capital of 5,000 EGP.
4. **Operations** interrupts a release during close, exercises application rollback with a compatible schema and tests isolated restore plus log replay. Verify one close, no duplicate postings and no missing acknowledged commits. Record actual recovery time and loss against the agreed objectives.
5. **QA** publishes a result per target with image digests, migration revision, configuration fingerprint excluding secrets, resource specifications, scenario seed, reconciliation and [capacity evidence](SCALE.md). A pass on one target cannot qualify another.

Provider, region, host sizing, orchestration, cost limits and recovery objectives remain open. No environment has been provisioned.
