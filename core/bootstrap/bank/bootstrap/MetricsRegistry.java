package bank.bootstrap;

import bank.integration.PooledDataSource;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Dependency-free Prometheus 0.0.4 metrics registry for InstitutionalServer.
 * Uses strictly bounded label sets and zero PII/secrets/tokens.
 */
final class MetricsRegistry {
    private static final double[] HTTP_BUCKETS = {
        0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1.0, 2.5, 5.0
    };
    private static final double[] SSE_BUCKETS = {
        0.05, 0.1, 0.25, 0.5, 1.0, 2.0, 5.0
    };

    private static final class Histogram {
        private final double[] bounds;
        private final LongAdder[] buckets;
        private final LongAdder totalCount = new LongAdder();
        private final LongAdder totalMicros = new LongAdder();

        Histogram(double[] bounds) {
            this.bounds = bounds;
            this.buckets = new LongAdder[bounds.length + 1];
            for (int i = 0; i < this.buckets.length; i++) {
                this.buckets[i] = new LongAdder();
            }
        }

        void observeSeconds(double sec) {
            totalCount.increment();
            totalMicros.add(Math.max(0L, Math.round(sec * 1_000_000.0)));
            for (int i = 0; i < bounds.length; i++) {
                if (sec <= bounds[i]) {
                    buckets[i].increment();
                }
            }
            buckets[bounds.length].increment(); // +Inf cumulative
        }

        void appendPrometheus(String name, StringBuilder out) {
            appendPrometheusWithLabel(name, null, null, out);
        }

        void appendPrometheusWithLabel(String name, String labelKey, String labelVal, StringBuilder out) {
            String base = labelKey != null ? labelKey + "=\"" + escape(labelVal) + "\"," : "";
            for (int i = 0; i < bounds.length; i++) {
                out.append(name).append("_bucket{").append(base).append("le=\"").append(bounds[i]).append("\"} ")
                        .append(buckets[i].sum()).append('\n');
            }
            out.append(name).append("_bucket{").append(base).append("le=\"+Inf\"} ")
                    .append(buckets[bounds.length].sum()).append('\n');
            String sumLabels = labelKey != null ? "{" + labelKey + "=\"" + escape(labelVal) + "\"}" : "";
            double sumSeconds = totalMicros.sum() / 1_000_000.0;
            out.append(name).append("_sum").append(sumLabels).append(' ').append(String.format(java.util.Locale.ROOT, "%.6f", sumSeconds)).append('\n');
            out.append(name).append("_count").append(sumLabels).append(' ').append(totalCount.sum()).append('\n');
        }
    }

    private final long startedEpochSeconds = System.currentTimeMillis() / 1000L;
    private final String profile;
    private final String envLabel;

    private final ConcurrentHashMap<String, LongAdder> httpRequests = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Histogram> httpDurations = new ConcurrentHashMap<>();
    private final LongAdder technicalErrorsTotal = new LongAdder();
    private final ConcurrentHashMap<String, LongAdder> businessDeclines = new ConcurrentHashMap<>();

    private final AtomicInteger sseActiveConnections = new AtomicInteger();
    private final LongAdder sseEventsDeliveredTotal = new LongAdder();
    private final Histogram sseDeliveryLatency = new Histogram(SSE_BUCKETS);

    private final AtomicInteger writerLeaseActive = new AtomicInteger(0);
    private final AtomicLong writerFencingToken = new AtomicLong(0);
    private final LongAdder writerFencedRejections = new LongAdder();
    private final AtomicLong latestOutboxSeq = new AtomicLong(0);

    MetricsRegistry(String profile, String envLabel) {
        this.profile = (profile == null || profile.isBlank()) ? "local" : profile;
        this.envLabel = (envLabel == null || envLabel.isBlank()) ? "SIM-CAIRO-01" : envLabel;
    }

    static String classifyRoute(String path) {
        if (path == null) return "other";
        if ("/health".equals(path) || "/readyz".equals(path) || "/metrics".equals(path)) return path.substring(1);
        if (path.startsWith("/api/v1/auth/") || path.startsWith("/auth/")) return "auth";
        if ("/v1/transfers".equals(path) || "/api/v1/transfers".equals(path) || path.equals("/v1/p3/transfers")) return "transfers";
        if (path.startsWith("/v1/payroll") || path.startsWith("/api/v1/payroll") || path.startsWith("/v1/p3/payroll")) return "payroll";
        if (path.startsWith("/v1/cards") || path.startsWith("/api/v1/cards")) return "cards";
        if (path.startsWith("/v1/atm") || path.startsWith("/api/v1/atm") || path.equals("/v1/p3/kiosk/withdraw")) return "atm";
        if (path.startsWith("/v1/peers") || path.startsWith("/api/v1/peers")) return "peers";
        if (path.startsWith("/v1/bills") || path.startsWith("/api/v1/bills")) return "bills";
        if (path.startsWith("/v1/complaints") || path.startsWith("/api/v1/complaints")) return "complaints";
        if (path.startsWith("/v1/products") || path.startsWith("/api/v1/products")) return "products";
        if (path.startsWith("/v1/tills") || path.startsWith("/api/v1/tills") || path.startsWith("/v1/cash-counts")) return "cash";
        if (path.startsWith("/v1/accounts") && path.endsWith("/position")) return "account_position";
        if (path.startsWith("/v1/accounts") && path.endsWith("/entries")) return "account_entries";
        if (path.startsWith("/v1/periods") || path.startsWith("/v1/institutional/close")) return "close";
        if (path.equals("/v1/activity") || path.equals("/api/v1/activity")) return "sse";
        if (path.startsWith("/v1/p3/")) return "bff";
        if (path.startsWith("/v1/institutional/")) return "institutional";
        if (path.startsWith("/v1/simulation/") || path.startsWith("/api/v1/simulation/")) return "simulation";
        return "static";
    }

    private static final Set<String> ALLOWED_HTTP_METHODS =
            Set.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS");

    void recordHttp(String routeGroup, String method, int status, long durationNs) {
        if ("metrics".equals(routeGroup)) {
            return; // Avoid polluting traffic rates with scraper probes.
        }
        String safeMethod = (method != null && ALLOWED_HTTP_METHODS.contains(method)) ? method : "OTHER";
        String statusClass = (status / 100) + "xx";
        String key = routeGroup + "|" + safeMethod + "|" + statusClass;
        httpRequests.computeIfAbsent(key, k -> new LongAdder()).increment();
        httpDurations.computeIfAbsent(routeGroup, k -> new Histogram(HTTP_BUCKETS))
                .observeSeconds(durationNs / 1_000_000_000.0);
        if (status >= 500) {
            technicalErrorsTotal.increment();
        }
    }

    void recordBusinessDecline(String code) {
        String safe = sanitizeCode(code);
        businessDeclines.computeIfAbsent(safe, k -> new LongAdder()).increment();
    }

    void recordTechnicalError() {
        technicalErrorsTotal.increment();
    }

    void sseOpened() { sseActiveConnections.incrementAndGet(); }
    void sseClosed() { sseActiveConnections.updateAndGet(v -> Math.max(0, v - 1)); }

    void recordSseEvent(double lagSeconds) {
        sseEventsDeliveredTotal.increment();
        if (lagSeconds >= 0.0) {
            sseDeliveryLatency.observeSeconds(lagSeconds);
        }
    }

    void setWriterLease(boolean active, long token) {
        writerLeaseActive.set(active ? 1 : 0);
        writerFencingToken.set(Math.max(0L, token));
    }

    void recordWriterFencedRejection() {
        writerFencedRejections.increment();
    }

    void observeOutboxSeq(long seq) {
        latestOutboxSeq.accumulateAndGet(seq, Math::max);
    }

    String renderPrometheus(PooledDataSource.PoolMetrics poolMetrics) {
        StringBuilder out = new StringBuilder(4096);
        out.append("# HELP bank_build_info Simulated bank runtime metadata (EG01 simulation only).\n");
        out.append("# TYPE bank_build_info gauge\n");
        out.append("bank_build_info{profile=\"").append(escape(profile))
                .append("\",env_label=\"").append(escape(envLabel))
                .append("\",policy=\"ORG-1\",chart=\"EGP-1\",simulation=\"true\"} 1\n");

        long uptime = Math.max(0L, (System.currentTimeMillis() / 1000L) - startedEpochSeconds);
        out.append("# HELP bank_process_uptime_seconds Seconds since InstitutionalServer start.\n");
        out.append("# TYPE bank_process_uptime_seconds gauge\n");
        out.append("bank_process_uptime_seconds ").append(uptime).append('\n');

        MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        out.append("# HELP bank_jvm_heap_used_bytes JVM heap used bytes.\n");
        out.append("# TYPE bank_jvm_heap_used_bytes gauge\n");
        out.append("bank_jvm_heap_used_bytes ").append(heap.getUsed()).append('\n');
        out.append("# HELP bank_jvm_heap_max_bytes JVM heap max bytes.\n");
        out.append("# TYPE bank_jvm_heap_max_bytes gauge\n");
        out.append("bank_jvm_heap_max_bytes ").append(Math.max(0L, heap.getMax())).append('\n');

        out.append("# HELP bank_http_requests_total Total HTTP requests by route group, method, and status class.\n");
        out.append("# TYPE bank_http_requests_total counter\n");
        for (Map.Entry<String, LongAdder> e : new TreeMap<>(httpRequests).entrySet()) {
            String[] p = e.getKey().split("\\|", 3);
            out.append("bank_http_requests_total{route=\"").append(escape(p[0]))
                    .append("\",method=\"").append(escape(p[1]))
                    .append("\",status_class=\"").append(escape(p[2])).append("\"} ")
                    .append(e.getValue().sum()).append('\n');
        }

        out.append("# HELP bank_http_request_duration_seconds Request latency histogram by route group.\n");
        out.append("# TYPE bank_http_request_duration_seconds histogram\n");
        for (Map.Entry<String, Histogram> e : new TreeMap<>(httpDurations).entrySet()) {
            e.getValue().appendPrometheusWithLabel("bank_http_request_duration_seconds", "route", e.getKey(), out);
        }

        out.append("# HELP bank_http_technical_errors_total Total HTTP 5xx technical failures.\n");
        out.append("# TYPE bank_http_technical_errors_total counter\n");
        out.append("bank_http_technical_errors_total ").append(technicalErrorsTotal.sum()).append('\n');

        out.append("# HELP bank_business_declines_total Expected business/domain rejections by error code.\n");
        out.append("# TYPE bank_business_declines_total counter\n");
        for (Map.Entry<String, LongAdder> e : new TreeMap<>(businessDeclines).entrySet()) {
            out.append("bank_business_declines_total{code=\"").append(escape(e.getKey())).append("\"} ")
                    .append(e.getValue().sum()).append('\n');
        }

        out.append("# HELP bank_db_pool_active Active borrowed JDBC connections.\n");
        out.append("# TYPE bank_db_pool_active gauge\n");
        out.append("bank_db_pool_active ").append(poolMetrics.active()).append('\n');
        out.append("# HELP bank_db_pool_idle Idle pooled JDBC connections.\n");
        out.append("# TYPE bank_db_pool_idle gauge\n");
        out.append("bank_db_pool_idle ").append(poolMetrics.idle()).append('\n');
        out.append("# HELP bank_db_pool_max Configured maximum JDBC pool size.\n");
        out.append("# TYPE bank_db_pool_max gauge\n");
        out.append("bank_db_pool_max ").append(poolMetrics.maxSize()).append('\n');
        out.append("# HELP bank_db_pool_borrow_total Total JDBC pool borrows.\n");
        out.append("# TYPE bank_db_pool_borrow_total counter\n");
        out.append("bank_db_pool_borrow_total ").append(poolMetrics.borrowTotal()).append('\n');
        out.append("# HELP bank_db_pool_borrow_timeouts_total Total JDBC pool borrow timeouts.\n");
        out.append("# TYPE bank_db_pool_borrow_timeouts_total counter\n");
        out.append("bank_db_pool_borrow_timeouts_total ").append(poolMetrics.borrowTimeouts()).append('\n');
        out.append("# HELP bank_db_pool_borrow_wait_micros_total Cumulative JDBC borrow wait microseconds.\n");
        out.append("# TYPE bank_db_pool_borrow_wait_micros_total counter\n");
        out.append("bank_db_pool_borrow_wait_micros_total ").append(poolMetrics.borrowWaitMicrosTotal()).append('\n');

        out.append("# HELP bank_sse_active_connections Open live activity SSE streams.\n");
        out.append("# TYPE bank_sse_active_connections gauge\n");
        out.append("bank_sse_active_connections ").append(sseActiveConnections.get()).append('\n');
        out.append("# HELP bank_sse_events_delivered_total Scoped activity events flushed over SSE.\n");
        out.append("# TYPE bank_sse_events_delivered_total counter\n");
        out.append("bank_sse_events_delivered_total ").append(sseEventsDeliveredTotal.sum()).append('\n');
        out.append("# HELP bank_sse_delivery_latency_seconds Outbox occurrence to SSE flush latency.\n");
        out.append("# TYPE bank_sse_delivery_latency_seconds histogram\n");
        sseDeliveryLatency.appendPrometheus("bank_sse_delivery_latency_seconds", out);

        out.append("# HELP bank_writer_lease_active 1 if this instance holds an active single-writer lease.\n");
        out.append("# TYPE bank_writer_lease_active gauge\n");
        out.append("bank_writer_lease_active ").append(writerLeaseActive.get()).append('\n');
        out.append("# HELP bank_writer_fencing_token Active single-writer monotonic fencing token.\n");
        out.append("# TYPE bank_writer_fencing_token gauge\n");
        out.append("bank_writer_fencing_token ").append(writerFencingToken.get()).append('\n');
        out.append("# HELP bank_writer_fenced_rejections_total Mutating requests rejected because writer was fenced.\n");
        out.append("# TYPE bank_writer_fenced_rejections_total counter\n");
        out.append("bank_writer_fenced_rejections_total ").append(writerFencedRejections.sum()).append('\n');

        out.append("# HELP bank_outbox_latest_seq Highest observed outbox sequence.\n");
        out.append("# TYPE bank_outbox_latest_seq gauge\n");
        out.append("bank_outbox_latest_seq ").append(latestOutboxSeq.get()).append('\n');

        return out.toString();
    }

    private static String sanitizeCode(String code) {
        if (code == null || code.isBlank()) return "UNKNOWN";
        String clean = code.replaceAll("[^A-Za-z0-9_]", "_");
        return clean.length() > 48 ? clean.substring(0, 48) : clean;
    }

    private static String escape(String v) {
        return v.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
    }
}
