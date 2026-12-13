# Engineering baseline

The selected stack is the implementation baseline. Pin exact versions and record a tested compatibility matrix during bootstrap. The F0 build uses the [developer setup](README.md) and checked-in dependency locks.

| Area | Selection | First proof |
| --- | --- | --- |
| Core | Java, Spring Boot, JUnit | Transactional payroll and concurrency tests against PostgreSQL |
| Storage | PostgreSQL | Forward migrations, rebuild and backup restore |
| Simulation | Go | Deterministic seeded command stream and replay |
| Interfaces | OpenAPI for HTTP, gRPC for internal worker control | Generated client round trip and compatibility tests |
| Async processing | Kafka | Duplicate delivery and delayed publication drill |
| Cache | Redis | Repeat an authorized transfer with an empty cache |
| Identity | Keycloak | Synthetic actors, scoped sessions and revoked mandates |
| Browser, tablet and kiosk | React and TypeScript | Arabic and English payroll and kiosk reset with Playwright |
| Mobile | Flutter for Android and iOS | Approval and reconnect on both platforms |
| Desktop | Tauri with React | Packaged teller session and receipt printing |
| Deployment | Docker, Kubernetes | Compose locally, repeatable cluster deployment for shared environments |
| Observability | Prometheus and Grafana | Correlate request latency, outbox age, pending payments and close duration |
| Testing | JUnit, Playwright, k6 and native client tests | Financial fixtures, rendered journeys and scheduled load |

## Integration conventions

- Proposed build choices are a Gradle wrapper, versioned SQL migrations, Go modules and locked client dependencies. Record runtime, SDK, database, container and tool versions in the first build manifest.
- Keep HTTP schemas, protobuf definitions and event examples under contracts/. Generate clients from reviewed definitions. Reject breaking changes in compatibility checks unless a migration and coexistence window are documented.
- Share translation keys and design tokens across clients. Keep financial calculations in the core. Use decimal arithmetic for rates, integer piastres for postings and string representations for large integer amounts on the wire.
- Use UTC instants and explicit Africa/Cairo business dates. Inject the simulation clock into domain logic. Use wall time for session expiry, infrastructure timeouts and capacity measurements.
- Run fast module tests before integration tests against real isolated dependencies. Archive test results and build digests. Reuse the same server artifacts across [deployment profiles](DEPLOYMENT.md).

The first ledger proof needs the core and PostgreSQL. Introduce the other components with their first tested use in [the roadmap](ROADMAP.md).
