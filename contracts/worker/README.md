# Worker control protocol proof (F0)

Isolated cross-language protobuf/gRPC proof for [contracts/worker.proto](../worker.proto), covering Java (JDK 21) and Go (1.26.4) without modifying root build or lock files.

## Usage

Run from the repository root (works immediately after `./gradlew clean`):

```sh
contracts/worker/check
```

### Prerequisites

- Linux `x86_64`
- JDK 21 (`JAVA_HOME` set or discoverable under `/usr/lib/jvm/java-21*`, `~/tools/jdk-21*`, or `~/jdks/jdk-21*`)
- Go `1.26.4` (`GOTOOLCHAIN=local` is enforced)
- Python 3, `diff`, `sha256sum`
- Network access to Maven Central and the Go module proxy on first cold run (subsequent runs reuse SHA-256 verified caches under `contracts/worker/.local/`)

## What `contracts/worker/check` proves

1. **Pinned tool and dependency resolution (no global installs):**
   - Downloads and SHA-256 verifies `protoc` (`3.25.9`), `protoc-gen-grpc-java` (`1.86.0`), `protobuf-java` (`3.25.9`), and `grpc-java` (`1.86.0`) JARs from [maven.lock.json](maven.lock.json) into ignored `contracts/worker/.local/maven/`.
   - Builds `protoc-gen-go` (`v1.36.12`) and `protoc-gen-go-grpc` (`v1.6.2`) using locked [go.mod](go.mod) / [go.sum](go.sum) (`-mod=readonly`) with isolated caches in `contracts/worker/.local/`.
2. **Fresh code generation into ignored `contracts/worker/build/`:**
   - Generates Java protobuf/gRPC bindings (`bank.worker.v1.*`, `WorkerControlGrpc`) into `contracts/worker/build/java/`.
   - Generates Go protobuf/gRPC bindings (`simulation/worker/v1/worker.pb.go`, `worker_grpc.pb.go`, respecting `option go_package = "bank/simulation/worker/v1"`) into `contracts/worker/build/go/`.
3. **Cross-language binary round-trip and adversarial checks:**
   - Encodes [vectors.json](vectors.json) in Java and Go (`RunCommand` and `RunStatus`), covering empty proto3 defaults, all six `RunStatus.State` enum values (`STATE_UNSPECIFIED`..`FAILED`), `uint64` boundaries (`0`, `2^63 - 1`, `2^63`, `2^64 - 1`), and UTF-8 Arabic/ASCII strings.
   - Verifies bidirectional `Java -> Go -> Java` and `Go -> Java -> Go` decoding and byte-for-byte wire equality.
   - Rejects truncated varints, truncated length-delimited fields, and invalid UTF-8 strings in both Java and Go.
4. **gRPC service signatures and in-memory RPC calls (no external services or ports):**
   - Asserts `bank.worker.v1.WorkerControl` service descriptors, exact unary method signatures (`StartRun`, `PauseRun`, `ResumeRun`, `GetRunStatus`), and generated client/server types in both languages.
   - Executes all four RPCs (including idempotent command replay before version checking) over `grpc-inprocess` in Java and `bufconn` in Go.
   - Diffs canonical `build/java-summary.json` against `build/go-summary.json`.

## Limitations

- **Platform pin:** `protoc` and `protoc-gen-grpc-java` binaries in [maven.lock.json](maven.lock.json) target Linux `x86_64` only.
- **No live cross-process HTTP/2 transport:** Java (`grpc-inprocess`) and Go (`bufconn`) exercise their gRPC client/server stacks in-memory without opening sockets or running external services; wire compatibility across Java and Go is proven via raw protobuf binary round-trips rather than a live Java-to-Go network RPC.
- **Contract proof only:** The in-memory `WorkerControl` test doubles validate protocol bindings and idempotency semantics for synthetic data only; real run lifecycle, persistence, and authentication belong to later tickets (`I2`).
