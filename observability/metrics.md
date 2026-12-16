# Qantara Institutional Bank Observability Contract

`GET /metrics` exposes Prometheus 0.0.4 text format telemetry directly from `InstitutionalServer` (`MetricsRegistry.java`).

## Cardinality & Privacy Rules (`EG07`, `SECURITY.md`)
- Labels are strictly bounded (`profile`, `env_label`, `route`, `method`, `status_class`, `code`).
- Raw account numbers, UUIDs, actor subjects, JWTs, session cookies, passwords, and national IDs are NEVER emitted in metric names or label values.

## Exported Series
| Metric | Type | Purpose |
| --- | --- | --- |
| `bank_build_info` | Gauge | Profile, environment label, `ORG-1`/`EGP-1` pins, `simulation="true"` (`EG01`) |
| `bank_process_uptime_seconds` | Gauge | Server uptime |
| `bank_jvm_heap_used_bytes` / `bank_jvm_heap_max_bytes` | Gauge | JVM heap saturation visibility |
| `bank_http_requests_total` | Counter | Request volume per route group, HTTP method, and status class |
| `bank_http_request_duration_seconds` | Histogram | End-to-end HTTP duration distribution (`0.005`..`5.0`s buckets) |
| `bank_http_technical_errors_total` | Counter | Total HTTP `5xx` technical failures (`SCALE.md` < `0.1%` SLO) |
| `bank_business_declines_total` | Counter | Expected `4xx` domain rejections (`INSUFFICIENT_FUNDS`, `403`, etc.) tracked separately from technical errors |
| `bank_db_pool_active` / `idle` / `max` | Gauge | Bounded `PooledDataSource` utilization |
| `bank_db_pool_borrow_total` / `borrow_timeouts_total` / `borrow_wait_micros_total` | Counter | Pool queueing & saturation diagnostics |
| `bank_sse_active_connections` | Gauge | Concurrent subscribed activity SSE streams |
| `bank_sse_events_delivered_total` | Counter | Scoped activity events delivered |
| `bank_sse_delivery_latency_seconds` | Histogram | Server wake-to-flush latency distribution (`<= 2.0s` bucket enforces `>= 95%` SLO) |
| `bank_writer_lease_active` / `bank_writer_fencing_token` / `bank_writer_fenced_rejections_total` | Gauge/Counter | Single-writer lease liveness and split-brain rejection telemetry |
| `bank_outbox_latest_seq` | Gauge | Outbox monotonic progression |
