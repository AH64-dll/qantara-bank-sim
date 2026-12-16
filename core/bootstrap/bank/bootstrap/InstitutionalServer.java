package bank.bootstrap;

import bank.access.AccessDeniedException;
import bank.access.AccessService;
import bank.accounting.AccountingException;
import bank.accounting.Book;
import bank.accounts.AccountException;
import bank.contracts.*;
import bank.integration.CommandStore;
import bank.integration.PooledDataSource;
import bank.integration.WriterFenceService;
import bank.payments.day.PaymentContext;
import bank.payments.day.PaymentException;
import bank.payments.day.PaymentModels.*;
import bank.payments.day.PaymentService;
import bank.payments.rails.RailsException;
import bank.products.common.ProductException;
import bank.reporting.ReportingException;
import bank.risk.RiskException;
import bank.treasury.TreasuryException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * Full Institutional I2 loopback HTTP server (OpenAPI v1.1.0 + P1/P2/I1/I2 domain APIs + live
 * Channel BFF + static mounts for all 10 application families).
 * Fails closed on non-simulated adapters; contains ZERO test fault routes and ZERO balance-edit shortcuts.
 */
public final class InstitutionalServer implements AutoCloseable {
    private static com.fasterxml.jackson.databind.Module javaTimeStringModule() {
        var mod = new com.fasterxml.jackson.databind.module.SimpleModule();
        var ts = com.fasterxml.jackson.databind.ser.std.ToStringSerializer.instance;
        mod.addSerializer(Instant.class, ts);
        mod.addSerializer(LocalDate.class, ts);
        mod.addSerializer(java.time.LocalTime.class, ts);
        return mod;
    }

    static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(javaTimeStringModule())
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true);
    static final ObjectMapper LENIENT_MAPPER = new ObjectMapper()
            .registerModule(javaTimeStringModule())
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private static final SecureRandom RNG = new SecureRandom();
    private static final String SESSION_COOKIE = "bank_session";
    private static final int MAX_BODY_BYTES = 2_097_152;
    private static final ThreadLocal<String> LAST_DECLINE_CODE = new ThreadLocal<>();

    private static final Pattern P_PAYROLL_APPROVE = Pattern.compile("^/v1/payroll/([^/]+)/approvals$");
    private static final Pattern P_INSTRUCTION = Pattern.compile("^/v1/instructions/([^/]+)$");
    private static final Pattern P_INST_BY_CLIENT = Pattern.compile("^/v1/instructions/by-client/([^/]+)$");
    private static final Pattern P_REVERSAL = Pattern.compile("^/v1/instructions/([^/]+)/reversals$");
    private static final Pattern P_ACCT_POSITION = Pattern.compile("^/v1/accounts/([^/]+)/position$");
    private static final Pattern P_ACCT_ENTRIES = Pattern.compile("^/v1/accounts/([^/]+)/entries$");
    private static final Pattern P_TILL = Pattern.compile("^/v1/tills/([^/]+)$");
    private static final Pattern P_TILL_FUNDING = Pattern.compile("^/v1/tills/([^/]+)/funding$");
    private static final Pattern P_TILL_DEPOSITS = Pattern.compile("^/v1/tills/([^/]+)/deposits$");
    private static final Pattern P_TILL_WITHDRAWALS = Pattern.compile("^/v1/tills/([^/]+)/withdrawals$");
    private static final Pattern P_TILL_COUNTS = Pattern.compile("^/v1/tills/([^/]+)/counts$");
    private static final Pattern P_COUNT_REVIEWS = Pattern.compile("^/v1/cash-counts/([^/]+)/reviews$");
    private static final Pattern P_PERIOD = Pattern.compile("^/v1/periods/([^/]+)$");
    private static final Pattern P_PERIOD_CLOSE = Pattern.compile("^/v1/periods/([^/]+)/close$");
    private static final Pattern P_PERIOD_SNAPSHOT = Pattern.compile("^/v1/periods/([^/]+)/snapshot$");

    private record PendingOidc(String verifier, String clientId, String returnTo, Instant expiresAt) {}

    private final DataSource dataSource;
    private final PooledDataSource pooledDataSource;
    private final boolean ownsPool;
    private final AccessService access;
    private final PaymentService payments;
    private final ClockService clock;
    private final KeycloakVerifier keycloak;
    private final SessionStore sessions;
    private final CloseOrchestrator closer;
    private final ActivityStreamService activity;
    private final InstitutionalOpsHandler opsHandler;
    private final WriterFenceService writerFence;
    private final MetricsRegistry metrics;
    private final Map<String, Path> staticMounts;
    private final HttpServer server;
    private final int port;
    private final String origin;
    private final String envLabel;
    private final String profileName;
    private final String configuredWriterId;
    private final boolean writerFencingEnabled;
    private final long leaseTtlSeconds;
    private final UUID initialRunId;
    private final Map<String, PendingOidc> oidcStates = new ConcurrentHashMap<>();
    private final Map<String, JsonNode> usersConfig;
    private volatile UUID leasedRunId;
    private volatile String activeWriterId;
    private volatile long activeFencingToken;
    private volatile boolean running = true;

    public InstitutionalServer(
            DataSource dataSource,
            String issuer,
            Path keyDir,
            Map<String, Path> staticMounts,
            Path usersFile,
            Path seedFile,
            int requestedPort) throws Exception {
        this(dataSource, issuer, null, null, "127.0.0.1", "SIM-CAIRO-01", "local", null, false, 30L,
                keyDir, staticMounts, usersFile, seedFile, requestedPort);
    }

    public InstitutionalServer(
            DataSource dataSource,
            String issuer,
            String internalIssuer,
            String publicOriginOverride,
            String bindHost,
            String envLabel,
            String profileName,
            String writerId,
            boolean writerFencingEnabled,
            long leaseTtlSeconds,
            Path keyDir,
            Map<String, Path> staticMounts,
            Path usersFile,
            Path seedFile,
            int requestedPort) throws Exception {
        assertSimulatedOnlyEnvironment();
        String host = (bindHost == null || bindHost.isBlank()) ? "127.0.0.1" : bindHost.trim();
        boolean containerMode = "true".equalsIgnoreCase(System.getenv().getOrDefault("BANK_CONTAINER_MODE", "false"));
        if (!"127.0.0.1".equals(host) && !"localhost".equals(host) && !containerMode) {
            throw new IllegalStateException("EG01: Non-loopback bind requires BANK_CONTAINER_MODE=true");
        }
        if (dataSource instanceof PooledDataSource existingPool) {
            this.pooledDataSource = existingPool;
            this.ownsPool = false;
        } else {
            this.pooledDataSource = new PooledDataSource(
                    dataSource,
                    envInt("BANK_DB_POOL_MAX", 48),
                    envInt("BANK_DB_POOL_MIN_IDLE", 4),
                    envInt("BANK_DB_POOL_BORROW_TIMEOUT_MS", 5000),
                    envInt("BANK_DB_STATEMENT_TIMEOUT_MS", 30000));
            this.ownsPool = true;
        }
        this.dataSource = this.pooledDataSource;
        this.access = new AccessService(this.dataSource::getConnection);
        this.payments = new PaymentService(this.dataSource, access);
        this.clock = new ClockService(this.dataSource);
        this.keycloak = new KeycloakVerifier(issuer, internalIssuer);
        this.sessions = new SessionStore(this.dataSource);
        CloseSigner signer = CloseSigner.loadOrCreate(keyDir);
        boolean pauseClose = "true".equalsIgnoreCase(
                System.getenv().getOrDefault("BANK_CLOSE_PAUSE_AFTER_ROLL", "false"));
        this.closer = new CloseOrchestrator(this.dataSource, access, clock, signer, pauseClose, 0L);
        this.activity = new ActivityStreamService(this.dataSource, access, payments, clock);
        this.writerFence = new WriterFenceService(this.dataSource);
        this.staticMounts = staticMounts != null ? Map.copyOf(staticMounts) : Map.of();
        this.usersConfig = loadUsersConfig(usersFile);
        this.opsHandler = new InstitutionalOpsHandler(this.dataSource, access, payments, clock, closer, seedFile);
        this.envLabel = (envLabel == null || envLabel.isBlank()) ? "SIM-CAIRO-01" : envLabel.trim();
        this.profileName = (profileName == null || profileName.isBlank()) ? "local" : profileName.trim();
        this.configuredWriterId = (writerId == null || writerId.isBlank()) ? null : writerId.trim();
        this.writerFencingEnabled = writerFencingEnabled;
        this.leaseTtlSeconds = Math.max(6L, leaseTtlSeconds);
        this.metrics = new MetricsRegistry(this.profileName, this.envLabel);

        UUID seedRun = null;
        String envRun = System.getenv("BANK_RUN_ID");
        if (envRun != null && !envRun.isBlank()) {
            seedRun = UUID.fromString(envRun.trim());
        } else if (seedFile != null && Files.isRegularFile(seedFile)) {
            JsonNode tree = LENIENT_MAPPER.readTree(seedFile.toFile());
            String r = tree.path("runId").asText("");
            if (!r.isBlank()) seedRun = UUID.fromString(r);
        }
        this.initialRunId = seedRun;

        this.server = HttpServer.create(new InetSocketAddress(host, requestedPort), 1024);
        this.port = server.getAddress().getPort();
        String defaultHost = ("0.0.0.0".equals(host) || "::".equals(host)) ? "127.0.0.1" : host;
        if (publicOriginOverride != null && !publicOriginOverride.isBlank()) {
            this.origin = publicOriginOverride.trim().replaceAll("/+$", "");
        } else {
            this.origin = "http://" + defaultHost + ":" + this.port;
        }
        this.server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        this.server.createContext("/", this::dispatch);
    }

    private static void assertSimulatedOnlyEnvironment() {
        String payAdapter = System.getenv().getOrDefault("PAYMENT_ADAPTER", "simulated");
        String msgAdapter = System.getenv().getOrDefault("MESSAGE_ADAPTER", "simulated");
        String payUrl = System.getenv().getOrDefault("PAYMENT_URL", "");
        String msgUrl = System.getenv().getOrDefault("MESSAGE_URL", "");
        if (!"simulated".equals(payAdapter) || !"simulated".equals(msgAdapter)
                || !payUrl.isBlank() || !msgUrl.isBlank()) {
            throw new IllegalStateException("EG01: Only simulated payment/message adapters are permitted");
        }
    }

    private static Map<String, JsonNode> loadUsersConfig(Path usersFile) throws IOException {
        Map<String, JsonNode> map = new LinkedHashMap<>();
        if (usersFile != null && Files.isRegularFile(usersFile)) {
            JsonNode tree = LENIENT_MAPPER.readTree(usersFile.toFile());
            tree.fields().forEachRemaining(e -> map.put(e.getKey(), e.getValue()));
        }
        return Map.copyOf(map);
    }

    public void start() throws SQLException {
        try {
            pooledDataSource.warmUp();
        } catch (SQLException ignored) {}
        this.leasedRunId = resolveSingleRunId();
        if (writerFencingEnabled && configuredWriterId != null && leasedRunId != null) {
            WriterFenceService.Lease lease = writerFence.acquireOrPromote(
                    leasedRunId, configuredWriterId, Duration.ofSeconds(leaseTtlSeconds), "server-start");
            this.activeWriterId = lease.writerId();
            this.activeFencingToken = lease.fencingToken();
            metrics.setWriterLease(true, activeFencingToken);
            long renewEveryMs = Math.max(2000L, (leaseTtlSeconds * 1000L) / 3L);
            Thread.ofVirtual().name("writer-lease-heartbeat").start(() -> {
                while (running) {
                    try {
                        Thread.sleep(renewEveryMs);
                        if (!running) break;
                        boolean ok = writerFence.renew(
                                leasedRunId, activeWriterId, activeFencingToken, Duration.ofSeconds(leaseTtlSeconds));
                        if (!ok) {
                            metrics.setWriterLease(false, activeFencingToken);
                        }
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    } catch (SQLException ignored) {
                        metrics.setWriterLease(false, activeFencingToken);
                    }
                }
            });
        } else if (leasedRunId != null) {
            writerFence.currentLease(leasedRunId)
                    .ifPresent(l -> metrics.setWriterLease("ACTIVE".equals(l.state()), l.fencingToken()));
        }
        closer.resumePendingJobs();
        server.start();
    }

    private UUID resolveSingleRunId() {
        if (initialRunId != null) return initialRunId;
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT id FROM integration.run ORDER BY created_at ASC LIMIT 2");
             ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) return null;
            UUID first = (UUID) rs.getObject(1);
            return rs.next() ? null : first;
        } catch (SQLException ignored) {
            return null;
        }
    }

    public int port() { return port; }
    public String origin() { return origin; }

    @Override
    public void close() {
        running = false;
        metrics.setWriterLease(false, activeFencingToken);
        server.stop(1);
        closer.close();
        if (ownsPool) {
            pooledDataSource.close();
        }
    }

    private void dispatch(HttpExchange ex) throws IOException {
        long startNs = System.nanoTime();
        UUID correlationId = UUID.randomUUID();
        String method = ex.getRequestMethod();
        String path = ex.getRequestURI().getRawPath();
        String routeGroup = MetricsRegistry.classifyRoute(path);
        boolean isSse = "/v1/activity".equals(path) || "/api/v1/activity".equals(path);
        try {
            if ("/health".equals(path) && "GET".equals(method)) {
                ObjectNode h = MAPPER.createObjectNode()
                        .put("status", "ok")
                        .put("simulation", true)
                        .put("policy", "ORG-1")
                        .put("mode", "institutional-i2")
                        .put("profile", profileName)
                        .put("envLabel", envLabel)
                        .put("fencingToken", activeFencingToken);
                if (activeWriterId != null) h.put("writerId", activeWriterId);
                sendJson(ex, 200, h);
                return;
            }
            if ("/readyz".equals(path) && "GET".equals(method)) {
                handleReadyz(ex);
                return;
            }
            if ("/metrics".equals(path) && "GET".equals(method)) {
                if (leasedRunId != null) {
                    try (Connection conn = dataSource.getConnection()) {
                        metrics.observeOutboxSeq(activity.latestSeqCached(conn, leasedRunId));
                    } catch (SQLException ignored) {}
                }
                byte[] body = metrics.renderPrometheus(pooledDataSource.metrics()).getBytes(StandardCharsets.UTF_8);
                Headers h = ex.getResponseHeaders();
                h.set("Content-Type", "text/plain; version=0.0.4; charset=utf-8");
                h.set("Cache-Control", "no-store");
                h.set("X-Content-Type-Options", "nosniff");
                ex.sendResponseHeaders(200, body.length);
                ex.getResponseBody().write(body);
                return;
            }
            if (path.startsWith("/api/v1/test/")) {
                sendBilingualError(ex, 404, "NOT_FOUND", correlationId,
                        "Test fault endpoints are disabled on the institutional server.",
                        "مسارات الاختبار معطلة في الخادم المؤسسي.");
                return;
            }
            if ("/api/v1/auth/login".equals(path) && "POST".equals(method)) {
                handleBffLogin(ex, correlationId);
                return;
            }
            if ("/api/v1/auth/logout".equals(path) && "POST".equals(method)) {
                handleLogout(ex);
                return;
            }
            if ("/api/v1/auth/me".equals(path) && "GET".equals(method)) {
                SessionStore.AuthenticatedActor actor = authenticate(ex, false);
                ObjectNode sess = opsHandler.buildBffSession(actor);
                ObjectNode resp = sess.deepCopy();
                resp.set("session", sess);
                sendJson(ex, 200, resp);
                return;
            }
            if (path.startsWith("/auth/")) {
                handleAuth(ex, method, path, correlationId);
                return;
            }
            if (path.startsWith("/api/v1/")) {
                String normalized = path.substring("/api".length());
                if (normalized.startsWith("/v1/p3/") || normalized.startsWith("/v1/institutional/")
                        || normalized.startsWith("/v1/simulation/")
                        || P_INST_BY_CLIENT.matcher(normalized).matches()) {
                    SessionStore.AuthenticatedActor actor = authenticate(ex, isWriteMethod(method));
                    if (isWriteMethod(method)) {
                        writerFence.assertActiveWriter(actor.runId(), activeWriterId, activeFencingToken);
                    }
                    opsHandler.handleRoute(ex, actor, method, normalized, correlationId);
                    if (isWriteMethod(method)) {
                        activity.invalidateHead(actor.runId());
                    }
                    return;
                }
                path = normalized;
            }
            if (path.startsWith("/v1/")) {
                SessionStore.AuthenticatedActor actor = authenticate(ex, isWriteMethod(method));
                if (isWriteMethod(method)) {
                    writerFence.assertActiveWriter(actor.runId(), activeWriterId, activeFencingToken);
                }
                if (opsHandler.canHandle(path)) {
                    opsHandler.handleRoute(ex, actor, method, path, correlationId);
                } else {
                    handleCoreApi(ex, actor, method, path, correlationId);
                }
                if (isWriteMethod(method) && !isSse) {
                    activity.invalidateHead(actor.runId());
                }
                return;
            }
            handleStatic(ex, method, path);
        } catch (WriterFenceService.WriterFencedException wfe) {
            metrics.recordWriterFencedRejection();
            metrics.setWriterLease(false, activeFencingToken);
            sendBilingualError(ex, 503, "WRITER_FENCED", correlationId,
                    "This writer instance has been fenced (" + wfe.getMessage() + "). Retry against active writer.",
                    "تم عزل هذا الخادم الكاتب لحماية وحدة السجل المالي. أعد المحاولة مع الخادم النشط.");
        } catch (KeycloakVerifier.AuthException unauth) {
            sendBilingualError(ex, 401, "UNAUTHENTICATED", correlationId,
                    "Authentication required: " + unauth.getMessage(),
                    "مطلوب تسجيل الدخول للوصول إلى الخادم المؤسسي.");
        } catch (PaymentException pex) {
            if (pex.code().httpStatus() >= 400 && pex.code().httpStatus() < 500) {
                LAST_DECLINE_CODE.set(pex.code().name());
            }
            sendJson(ex, pex.code().httpStatus(), pex.toApiError());
        } catch (AccountException aex) {
            int st = switch (aex.code()) {
                case TEMPLATE_NOT_FOUND, BRANCH_NOT_FOUND, OWNER_NOT_FOUND, ACCOUNT_NOT_FOUND, PARTY_LINK_NOT_FOUND -> 404;
                case CLOSED_ACCOUNT_PRIVACY_RESTRICTED -> 403;
                case INVALID_REQUEST, TEMPLATE_SEGMENT_MISMATCH, TEMPLATE_BOOK_MISMATCH, TEMPLATE_BRANCH_INELIGIBLE -> 400;
                default -> 409;
            };
            sendBilingualError(ex, st, aex.code().name(), correlationId, aex.getMessage(), aex.getMessage());
        } catch (RailsException rex) {
            sendBilingualError(ex, rex.code().httpStatus(), rex.code().name(), correlationId,
                    rex.getMessage(), rex.getMessage());
        } catch (ProductException prex) {
            sendBilingualError(ex, prex.code().httpStatus(), prex.code().name(), correlationId,
                    prex.getMessage(), prex.getMessage());
        } catch (TreasuryException tex) {
            int st = switch (tex.code()) {
                case NOT_FOUND -> 404;
                case UNAUTHORIZED, CONFLICT_OF_INTEREST -> 403;
                case INVALID_INPUT -> 400;
                case INSUFFICIENT_COLLATERAL, BOOK_INELIGIBLE -> 422;
                default -> 409;
            };
            sendBilingualError(ex, st, tex.code().name(), correlationId, tex.getMessage(), tex.getMessage());
        } catch (RiskException rke) {
            int st = switch (rke.code()) {
                case NOT_FOUND -> 404;
                case UNAUTHORIZED, BOARD_AUTHORITY_REQUIRED, AUDITOR_INDEPENDENCE_VIOLATION,
                        EXECUTIVE_SUPPRESSION_BLOCKED -> 403;
                case INVALID_INPUT -> 400;
                case CONCENTRATION_BREACH -> 422;
                default -> 409;
            };
            sendBilingualError(ex, st, rke.code().name(), correlationId, rke.getMessage(), rke.getMessage());
        } catch (ReportingException rpe) {
            int st = switch (rpe.code()) {
                case NOT_FOUND -> 404;
                case UNAUTHORIZED, CONFLICT_OF_INTEREST -> 403;
                case INVALID_INPUT, UNBALANCED_ADJUSTMENT, DEPOSIT_GL_FORBIDDEN -> 422;
                default -> 409;
            };
            sendBilingualError(ex, st, rpe.code().name(), correlationId, rpe.getMessage(), rpe.getMessage());
        } catch (AccessDeniedException dex) {
            int status = switch (dex.code()) {
                case UNAUTHENTICATED -> 401;
                case STALE_REVISION, DUPLICATE_APPROVAL -> 409;
                default -> 403;
            };
            sendBilingualError(ex, status, dex.code().name(), dex.correlationId(),
                    dex.getMessage(), "غير مصرح بتنفيذ هذا الإجراء بموجب سياسة ORG-1.");
        } catch (AccountingException aex) {
            boolean varianceBlocked = aex.getCause() != null && aex.getCause().getMessage() != null
                    && aex.getCause().getMessage().contains("Cash variance requires independent review");
            int status = switch (aex.errorCode()) {
                case PERIOD_NOT_FOUND, POSITION_NOT_FOUND, HOLD_NOT_FOUND -> 404;
                case INSUFFICIENT_FUNDS, OVERDRAFT_EXCEEDED -> 422;
                case PERIOD_CLOSED, EFFECT_CONFLICT, UNBALANCED_BOOK, HOLD_NOT_ACTIVE, HOLD_EXPIRED,
                        HOLD_EXCEEDED, REVERSAL_EXCEEDED, IMMUTABLE_LEDGER -> 409;
                case SERIALIZATION_FAILURE -> 503;
                default -> 400;
            };
            String code = varianceBlocked ? "UNRESOLVED_CASH_VARIANCE" : aex.errorCode().name();
            sendBilingualError(ex, status, code, correlationId, aex.getMessage(), aex.getMessage());
        } catch (CommandStore.KeyReused kr) {
            sendBilingualError(ex, 409, "KEY_REUSED", correlationId, "Idempotency-Key reused", "تمت إعادة استخدام مفتاح التكرار");
        } catch (IllegalArgumentException | JsonProcessingException bad) {
            sendBilingualError(ex, 400, "INVALID_INPUT", correlationId, bad.getMessage(), "مدخلات غير صالحة");
        } catch (IllegalStateException conflict) {
            String code = "INTENT_CONFLICT".equals(conflict.getMessage()) ? "INTENT_CONFLICT" : "ILLEGAL_STATE";
            sendBilingualError(ex, 409, code, correlationId, conflict.getMessage(), conflict.getMessage());
        } catch (SQLException sql) {
            String state = sql.getSQLState();
            if ("40001".equals(state) || "40P01".equals(state)) {
                sendBilingualError(ex, 503, "SERIALIZATION_FAILURE", correlationId, "Retryable serialization conflict", "تعارض مؤقت");
            } else if ("23514".equals(state) || "55000".equals(state)) {
                sendBilingualError(ex, 409, "INVARIANT_VIOLATION", correlationId, sql.getMessage(), sql.getMessage());
            } else {
                System.err.println("SQL_ERR " + path + " [" + state + "]: " + sql.getMessage());
                sendBilingualError(ex, 500, "INTERNAL_ERROR", correlationId, "Database error", "خطأ داخلي");
            }
        } catch (Exception unexpected) {
            System.err.println("UNEXPECTED_ERR " + path + ": " + unexpected.getClass().getSimpleName() + ": " + unexpected.getMessage());
            sendBilingualError(ex, 500, "INTERNAL_ERROR", correlationId, "Internal server error", "خطأ داخلي في الخادم");
        } finally {
            int code = ex.getResponseCode();
            String declineCode = LAST_DECLINE_CODE.get();
            LAST_DECLINE_CODE.remove();
            if (code >= 400 && code < 500 && declineCode != null) {
                metrics.recordBusinessDecline(declineCode);
            } else if (code >= 400 && code < 500 && !"static".equals(routeGroup)) {
                metrics.recordBusinessDecline("HTTP_" + code);
            }
            if (code > 0 && !isSse) {
                metrics.recordHttp(routeGroup, method, code, System.nanoTime() - startNs);
            }
            ex.close();
        }
    }

    private void handleReadyz(HttpExchange ex) throws IOException {
        if (!running) {
            sendJson(ex, 503, MAPPER.createObjectNode().put("ready", false).put("reason", "SHUTTING_DOWN"));
            return;
        }
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT 1");
             ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                sendJson(ex, 503, MAPPER.createObjectNode().put("ready", false).put("reason", "DB_CHECK_FAILED"));
                return;
            }
        } catch (SQLException exSql) {
            sendJson(ex, 503, MAPPER.createObjectNode().put("ready", false).put("reason", "DB_UNREACHABLE"));
            return;
        }
        if (writerFencingEnabled && activeWriterId != null && leasedRunId != null) {
            try {
                Optional<WriterFenceService.Lease> lease = writerFence.currentLease(leasedRunId);
                if (lease.isEmpty() || !"ACTIVE".equals(lease.get().state())
                        || !activeWriterId.equals(lease.get().writerId())
                        || lease.get().fencingToken() != activeFencingToken
                        || !lease.get().expiresAt().isAfter(Instant.now())) {
                    metrics.setWriterLease(false, activeFencingToken);
                    sendJson(ex, 503, MAPPER.createObjectNode()
                            .put("ready", false)
                            .put("reason", "WRITER_FENCED_OR_DRAINING")
                            .put("writerId", activeWriterId)
                            .put("fencingToken", activeFencingToken));
                    return;
                }
            } catch (SQLException sqlEx) {
                sendJson(ex, 503, MAPPER.createObjectNode().put("ready", false).put("reason", "LEASE_CHECK_FAILED"));
                return;
            }
        }
        PooledDataSource.PoolMetrics pm = pooledDataSource.metrics();
        ObjectNode ok = MAPPER.createObjectNode()
                .put("ready", true)
                .put("simulation", true)
                .put("profile", profileName)
                .put("envLabel", envLabel)
                .put("fencingToken", activeFencingToken)
                .put("poolActive", pm.active())
                .put("poolIdle", pm.idle())
                .put("poolMax", pm.maxSize());
        if (activeWriterId != null) ok.put("writerId", activeWriterId);
        sendJson(ex, 200, ok);
    }

    private void handleBffLogin(HttpExchange ex, UUID correlationId) throws Exception {
        enforceCookieOrigin(ex);
        JsonNode body = readJsonTree(ex);
        String directUser = body.path("username").asText("").trim();
        String directPass = body.path("password").asText("");
        String requestedClient = body.path("clientId").asText("bank-web").trim();
        if (!Set.of("bank-web", "bank-ops", "bank-audit").contains(requestedClient)) {
            requestedClient = "bank-web";
        }
        String username;
        String password;
        if (!directUser.isEmpty() && !directPass.isEmpty()) {
            username = directUser;
            password = directPass;
        } else {
            String rawAlias = body.path("actorId").asText(body.path("persona").asText(""));
            String personaKey = mapPersonaAlias(rawAlias);
            JsonNode creds = usersConfig.get(personaKey);
            if (creds == null) {
                sendBilingualError(ex, 401, "UNKNOWN_PERSONA", correlationId,
                        "Unknown simulation persona: " + rawAlias,
                        "هوية المحاكاة غير معروفة.");
                return;
            }
            username = creds.path("username").asText("");
            password = creds.path("password").asText("");
        }
        KeycloakVerifier.VerifiedToken verified = keycloak.exchangePasswordGrant(requestedClient, username, password);
        SessionStore.AuthenticatedActor actor = sessions.resolveSubject(verified.subject(), verified.clientId());
        String sessionToken = sessions.createSession(actor, verified.expiresAt());
        ex.getResponseHeaders().add("Set-Cookie",
                SESSION_COOKIE + "=" + sessionToken + "; Path=/; HttpOnly; SameSite=Lax");
        ObjectNode out = MAPPER.createObjectNode();
        out.set("session", opsHandler.buildBffSession(actor));
        sendJson(ex, 200, out);
    }

    static String mapPersonaAlias(String raw) {
        if (raw == null) return "";
        return switch (raw.trim()) {
            case "emp-01", "hh-01", "hh01" -> "hh01";
            case "hh-02", "hh02" -> "hh02";
            case "merch-01", "merch01" -> "merch01";
            case "corp-prep", "corpPrep" -> "corpPrep";
            case "corp-sign", "corpSign" -> "corpSign";
            case "teller-a", "tellerA" -> "tellerA";
            case "teller-b", "tellerB" -> "tellerB";
            case "branch-mgr-b", "branchMgrB" -> "branchMgrB";
            case "staff-ops", "staffOps" -> "staffOps";
            case "tech-ops", "techOps" -> "techOps";
            case "treasury-dealer", "treasuryDealer" -> "treasuryDealer";
            case "treasury-reviewer", "treasuryReviewer" -> "treasuryReviewer";
            case "risk-analyst", "riskAnalyst" -> "riskAnalyst";
            case "head-of-risk", "headOfRisk" -> "headOfRisk";
            case "compliance-officer", "complianceOfficer" -> "complianceOfficer";
            case "aml-officer", "amlOfficer" -> "amlOfficer";
            case "privacy-officer", "privacyOfficer" -> "privacyOfficer";
            case "finance-maker", "financeMaker" -> "financeMaker";
            case "finance-controller", "financeController" -> "financeController";
            case "internal-auditor", "internalAuditor" -> "internalAuditor";
            case "ext-aud-1", "extAud1" -> "extAud1";
            case "ext-aud-2", "extAud2" -> "extAud2";
            case "shareholder-1", "shareholder1" -> "shareholder1";
            case "ceo-exec", "ceoExec" -> "ceoExec";
            case "supervisor" -> "supervisor";
            case "sim-controller", "simController" -> "simController";
            case "ned-chair", "nedChair" -> "nedChair";
            default -> raw.trim();
        };
    }

    private void handleLogout(HttpExchange ex) throws Exception {
        enforceCookieOrigin(ex);
        String raw = readCookie(ex.getRequestHeaders(), SESSION_COOKIE);
        if (raw != null) sessions.deleteSession(raw);
        ex.getResponseHeaders().add("Set-Cookie",
                SESSION_COOKIE + "=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        sendJson(ex, 200, MAPPER.createObjectNode().put("ok", true));
    }

    private void handleAuth(HttpExchange ex, String method, String path, UUID correlationId) throws Exception {
        Map<String, String> query = parseQuery(ex.getRequestURI().getRawQuery());
        if ("/auth/login".equals(path) && "GET".equals(method)) {
            Instant now = Instant.now();
            oidcStates.entrySet().removeIf(e -> e.getValue().expiresAt().isBefore(now));
            String client = query.getOrDefault("client", "bank-web");
            String lang = "ar".equals(query.get("lang")) ? "ar" : "en";
            String returnTo = sanitizeReturnTo(query.getOrDefault("returnTo", "/?lang=" + lang));
            String state = randomUrlToken(24);
            String verifier = randomUrlToken(32);
            String challenge = base64UrlSha256(verifier);
            oidcStates.put(state, new PendingOidc(verifier, client, returnTo, now.plusSeconds(300)));
            String authUrl = keycloak.buildAuthorizeUrl(client, origin + "/auth/callback", state, challenge, lang);
            ex.getResponseHeaders().set("Location", authUrl);
            ex.getResponseHeaders().set("Cache-Control", "no-store");
            ex.sendResponseHeaders(302, -1);
            return;
        }
        if ("/auth/callback".equals(path) && "GET".equals(method)) {
            String state = query.get("state");
            String code = query.get("code");
            PendingOidc pending = state != null ? oidcStates.remove(state) : null;
            if (pending == null || code == null || code.isBlank() || pending.expiresAt().isBefore(Instant.now())) {
                sendBilingualError(ex, 400, "INVALID_OIDC_STATE", correlationId, "Invalid OIDC state", "حالة OIDC غير صالحة");
                return;
            }
            KeycloakVerifier.VerifiedToken verified = keycloak.exchangeAuthorizationCode(
                    pending.clientId(), code, origin + "/auth/callback", pending.verifier());
            SessionStore.AuthenticatedActor actor = sessions.resolveSubject(verified.subject(), verified.clientId());
            String sessionToken = sessions.createSession(actor, verified.expiresAt());
            ex.getResponseHeaders().add("Set-Cookie",
                    SESSION_COOKIE + "=" + sessionToken + "; Path=/; HttpOnly; SameSite=Lax");
            ex.getResponseHeaders().set("Location", pending.returnTo());
            ex.getResponseHeaders().set("Cache-Control", "no-store");
            ex.sendResponseHeaders(302, -1);
            return;
        }
        if ("/auth/logout".equals(path) && "POST".equals(method)) {
            enforceCookieOrigin(ex);
            String raw = readCookie(ex.getRequestHeaders(), SESSION_COOKIE);
            if (raw != null) sessions.deleteSession(raw);
            ex.getResponseHeaders().add("Set-Cookie",
                    SESSION_COOKIE + "=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax");
            ex.getResponseHeaders().set("Cache-Control", "no-store");
            ex.sendResponseHeaders(204, -1);
            return;
        }
        if ("/auth/me".equals(path) && "GET".equals(method)) {
            SessionStore.AuthenticatedActor actor = authenticate(ex, false);
            ObjectNode sess = opsHandler.buildBffSession(actor);
            ObjectNode resp = sess.deepCopy();
            resp.set("session", sess);
            sendJson(ex, 200, resp);
            return;
        }
        sendBilingualError(ex, 404, "NOT_FOUND", correlationId, "Not found", "غير موجود");
    }

    private void handleCoreApi(
            HttpExchange ex, SessionStore.AuthenticatedActor actor, String method, String path, UUID correlationId)
            throws Exception {
        ClockService.RunClock now = clock.current(actor.runId());

        if ("/v1/activity".equals(path) && "GET".equals(method)) {
            handleActivitySse(ex, actor, correlationId);
            return;
        }
        if ("/v1/payroll".equals(path) && "POST".equals(method)) {
            String key = requireIdempotencyKey(ex);
            PayrollRequest rawReq = readJson(ex, PayrollRequest.class);
            List<PayrollItem> resolvedItems = new java.util.ArrayList<>(rawReq.items().size());
            for (PayrollItem item : rawReq.items()) {
                resolvedItems.add(new PayrollItem(
                        item.itemId(),
                        resolveAccountReference(actor.runId(), item.creditAccountId()),
                        item.amount()));
            }
            PayrollRequest req = new PayrollRequest(
                    rawReq.clientInstructionId(),
                    resolveAccountReference(actor.runId(), rawReq.debitAccountId()),
                    resolvedItems);
            PayrollResponse resp = payments.submitPayroll(paymentCtx(actor, now, key, correlationId), req);
            sendJson(ex, 201, resp);
            return;
        }
        if ("/v1/transfers".equals(path) && "POST".equals(method)) {
            String key = requireIdempotencyKey(ex);
            TransferRequest rawReq = readJson(ex, TransferRequest.class);
            TransferRequest req = new TransferRequest(
                    rawReq.clientInstructionId(),
                    resolveAccountReference(actor.runId(), rawReq.debitAccountId()),
                    resolveAccountReference(actor.runId(), rawReq.creditAccountId()),
                    rawReq.amount());
            TransferResult res = payments.submitTransfer(paymentCtx(actor, now, key, correlationId), req);
            Instruction inst = payments.getInstruction(readCtx(actor, now, correlationId), res.instructionId());
            sendJson(ex, 201, inst);
            return;
        }
        if ("/v1/tills".equals(path) && "POST".equals(method)) {
            String key = requireIdempotencyKey(ex);
            TillRegistration req = readJson(ex, TillRegistration.class);
            CashUnitView view = payments.openCashUnit(paymentCtx(actor, now, key, correlationId),
                    new OpenCashUnitRequest(UUID.fromString(req.branchId()), CashUnitKind.TILL,
                            req.code(), Book.valueOf(req.book()), UUID.fromString(req.custodianActorId())));
            sendJson(ex, 201, toTillStatus(view));
            return;
        }

        Matcher m;
        if ((m = P_PAYROLL_APPROVE.matcher(path)).matches() && "POST".equals(method)) {
            String key = requireIdempotencyKey(ex);
            UUID id = UUID.fromString(m.group(1));
            ApprovalRequest req = readJson(ex, ApprovalRequest.class);
            ApprovalResponse resp = payments.approvePayroll(paymentCtx(actor, now, key, correlationId), id, req);
            sendJson(ex, 200, resp);
            return;
        }
        if ((m = P_INSTRUCTION.matcher(path)).matches() && "GET".equals(method)) {
            UUID id = UUID.fromString(m.group(1));
            Instruction inst = payments.getInstruction(readCtx(actor, now, correlationId), id);
            sendJson(ex, 200, inst);
            return;
        }
        if ((m = P_REVERSAL.matcher(path)).matches() && "POST".equals(method)) {
            String key = requireIdempotencyKey(ex);
            UUID id = UUID.fromString(m.group(1));
            ReversalRequest req = readJson(ex, ReversalRequest.class);
            ReversalResult res = payments.requestReversal(paymentCtx(actor, now, key, correlationId), id, req);
            Instruction inst = payments.getInstruction(readCtx(actor, now, correlationId), res.instructionId());
            sendJson(ex, 201, inst);
            return;
        }
        if ((m = P_ACCT_POSITION.matcher(path)).matches() && "GET".equals(method)) {
            String ref = resolveAccountReference(actor.runId(), urlDecode(m.group(1)));
            Position pos = payments.getAccountPosition(readCtx(actor, now, correlationId), ref);
            sendJson(ex, 200, pos);
            return;
        }
        if ((m = P_ACCT_ENTRIES.matcher(path)).matches() && "GET".equals(method)) {
            String ref = resolveAccountReference(actor.runId(), urlDecode(m.group(1)));
            Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery());
            int afterSeq = q.containsKey("cursor") && !q.get("cursor").isBlank() ? Integer.parseInt(q.get("cursor")) : 0;
            Integer upperBound = q.containsKey("upperBound") && !q.get("upperBound").isBlank() ? Integer.valueOf(q.get("upperBound")) : null;
            int limit = q.containsKey("limit") && !q.get("limit").isBlank() ? Integer.parseInt(q.get("limit")) : 100;
            Statement st = payments.getAccountEntries(readCtx(actor, now, correlationId), ref, afterSeq, upperBound, limit);
            sendJson(ex, 200, st);
            return;
        }
        if ((m = P_TILL.matcher(path)).matches() && "GET".equals(method)) {
            UUID id = UUID.fromString(m.group(1));
            CashUnitView view = payments.getCashUnit(readCtx(actor, now, correlationId), id);
            sendJson(ex, 200, toTillStatus(view));
            return;
        }
        if ((m = P_TILL_FUNDING.matcher(path)).matches() && "POST".equals(method)) {
            String key = requireIdempotencyKey(ex);
            UUID id = UUID.fromString(m.group(1));
            TillFunding req = readJson(ex, TillFunding.class);
            CashOperationResult res = payments.fundOpeningCash(paymentCtx(actor, now, key, correlationId),
                    new OpeningCashRequest(req.clientInstructionId(), id, req.amount(), req.allocationKey()));
            sendJson(ex, 201, toTillReceipt(res));
            return;
        }
        if ((m = P_TILL_DEPOSITS.matcher(path)).matches() && "POST".equals(method)) {
            String key = requireIdempotencyKey(ex);
            UUID id = UUID.fromString(m.group(1));
            TillMovement req = readJson(ex, TillMovement.class);
            String acctRef = resolveAccountReference(actor.runId(), req.accountReference());
            CashOperationResult res = payments.depositCash(paymentCtx(actor, now, key, correlationId),
                    new CashDepositRequest(req.clientInstructionId(), id, acctRef, req.amount()));
            sendJson(ex, 201, toTillReceipt(res));
            return;
        }
        if ((m = P_TILL_WITHDRAWALS.matcher(path)).matches() && "POST".equals(method)) {
            String key = requireIdempotencyKey(ex);
            UUID id = UUID.fromString(m.group(1));
            TillMovement req = readJson(ex, TillMovement.class);
            String acctRef = resolveAccountReference(actor.runId(), req.accountReference());
            CashOperationResult res = payments.withdrawCash(paymentCtx(actor, now, key, correlationId),
                    new CashWithdrawalRequest(req.clientInstructionId(), id, acctRef, req.amount()));
            sendJson(ex, 201, toTillReceipt(res));
            return;
        }
        if ((m = P_TILL_COUNTS.matcher(path)).matches() && "POST".equals(method)) {
            String key = requireIdempotencyKey(ex);
            UUID id = UUID.fromString(m.group(1));
            TillCount req = readJson(ex, TillCount.class);
            if (req.countedPiastres() == null || !req.countedPiastres().matches("^(0|[1-9][0-9]*)$")) {
                throw new IllegalArgumentException("Invalid countedPiastres");
            }
            CashCountView view = payments.recordCashCount(paymentCtx(actor, now, key, correlationId),
                    new CashCountRequest(id, LocalDate.parse(req.businessDate()),
                            Math.toIntExact(req.attempt()), Long.parseLong(req.countedPiastres())));
            sendJson(ex, 201, toTillReconciliation(view));
            return;
        }
        if ((m = P_COUNT_REVIEWS.matcher(path)).matches() && "POST".equals(method)) {
            String key = requireIdempotencyKey(ex);
            UUID id = UUID.fromString(m.group(1));
            TillReview req = readJson(ex, TillReview.class);
            CashCountView view = payments.reviewCashCount(paymentCtx(actor, now, key, correlationId),
                    new CashCountReviewRequest(id, req.note()));
            sendJson(ex, 200, toTillReconciliation(view));
            return;
        }
        if ((m = P_PERIOD_CLOSE.matcher(path)).matches() && "POST".equals(method)) {
            String key = requireIdempotencyKey(ex);
            UUID id = UUID.fromString(m.group(1));
            CloseRequest req = readJson(ex, CloseRequest.class);
            CloseStatus status = closer.initiateClose(actor, id, key, correlationId, req);
            sendJson(ex, 202, status);
            return;
        }
        if ((m = P_PERIOD.matcher(path)).matches() && "GET".equals(method)) {
            UUID id = UUID.fromString(m.group(1));
            CloseStatus status = closer.getPeriodStatus(actor, id, correlationId);
            sendJson(ex, 200, status);
            return;
        }
        if ((m = P_PERIOD_SNAPSHOT.matcher(path)).matches() && "GET".equals(method)) {
            UUID id = UUID.fromString(m.group(1));
            Optional<CloseSnapshot> snap = closer.getSnapshot(actor, id, correlationId);
            if (snap.isEmpty()) {
                sendBilingualError(ex, 404, "SNAPSHOT_NOT_READY", correlationId, "Snapshot not ready", "اللقطة غير جاهزة");
                return;
            }
            sendJson(ex, 200, snap.get());
            return;
        }
        sendBilingualError(ex, 404, "NOT_FOUND", correlationId, "Endpoint not found: " + path, "المسار غير موجود");
    }

    private void handleActivitySse(
            HttpExchange ex, SessionStore.AuthenticatedActor actor, UUID correlationId) throws Exception {
        Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery());
        String lastId = ex.getRequestHeaders().getFirst("Last-Event-ID");
        if (lastId == null || lastId.isBlank()) lastId = q.get("cursor");
        long cursor = (lastId != null && !lastId.isBlank()) ? Long.parseLong(lastId) : 0L;
        boolean once = "true".equals(q.get("once"));

        Headers h = ex.getResponseHeaders();
        h.set("Content-Type", "text/event-stream; charset=utf-8");
        h.set("Cache-Control", "no-store");
        h.set("X-Content-Type-Options", "nosniff");
        ex.sendResponseHeaders(200, 0);

        String cookie = readCookie(ex.getRequestHeaders(), SESSION_COOKIE);
        OutputStream os = ex.getResponseBody();
        metrics.sseOpened();
        try {
            long lastKeepalive = System.currentTimeMillis();
            long lastAuthRecheck = System.currentTimeMillis();
            while (running) {
                long loopStartNs = System.nanoTime();
                if (cookie != null && System.currentTimeMillis() - lastAuthRecheck >= 5000) {
                    if (sessions.findSession(cookie).isEmpty()) {
                        return;
                    }
                    lastAuthRecheck = System.currentTimeMillis();
                }
                long prevCursor = cursor;
                ActivityStreamService.PollBatch batch = activity.pollAuthorizedWithCursor(actor, cursor, 100, correlationId);
                for (ActivityStreamService.ScopedEvent ev : batch.events()) {
                    metrics.observeOutboxSeq(ev.cursor());
                    String frame = "id: " + ev.cursor() + "\nevent: " + ev.eventType()
                            + "\ndata: " + ev.payloadJson() + "\n\n";
                    os.write(frame.getBytes(StandardCharsets.UTF_8));
                    metrics.recordSseEvent((System.nanoTime() - loopStartNs) / 1_000_000_000.0);
                }
                cursor = Math.max(cursor, batch.nextCursor());
                if (!batch.events().isEmpty()) {
                    os.flush();
                }
                if (once) {
                    if (cursor >= batch.headSeq() || cursor <= prevCursor) return;
                    continue;
                }
                if (cursor < batch.headSeq() && cursor > prevCursor) {
                    continue;
                }
                long nowMs = System.currentTimeMillis();
                if (nowMs - lastKeepalive >= 5000) {
                    os.write(": keepalive\n\n".getBytes(StandardCharsets.UTF_8));
                    os.flush();
                    lastKeepalive = nowMs;
                }
                try {
                    Thread.sleep(100);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        } catch (IOException ignored) {
        } finally {
            metrics.sseClosed();
        }
    }

    private void handleStatic(HttpExchange ex, String method, String path) throws IOException {
        if (!"GET".equals(method) && !"HEAD".equals(method)) {
            ex.sendResponseHeaders(405, -1);
            return;
        }
        for (Map.Entry<String, Path> mount : staticMounts.entrySet()) {
            String prefix = mount.getKey();
            if (path.equals(prefix) || path.startsWith(prefix + "/")) {
                Path root = mount.getValue().toAbsolutePath().normalize();
                if (!Files.isDirectory(root)) break;
                String rel = path.equals(prefix) || path.equals(prefix + "/")
                        ? "index.html"
                        : path.substring(prefix.length() + 1).replaceFirst("^/+", "");
                Path target = root.resolve(rel).normalize();
                if (!target.startsWith(root) || !Files.isRegularFile(target)) {
                    target = root.resolve("index.html");
                }
                if (!Files.isRegularFile(target)) {
                    ex.sendResponseHeaders(404, -1);
                    return;
                }
                byte[] bytes = Files.readAllBytes(target);
                ex.getResponseHeaders().set("Content-Type", contentType(target.getFileName().toString()));
                ex.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
                ex.sendResponseHeaders(200, bytes.length);
                if ("GET".equals(method)) ex.getResponseBody().write(bytes);
                return;
            }
        }
        byte[] portal = buildPortalDirectoryHtml(envLabel, profileName).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        ex.sendResponseHeaders(200, portal.length);
        if ("GET".equals(method)) ex.getResponseBody().write(portal);
    }

    private static String buildPortalDirectoryHtml(String envLabel, String profileName) {
        String safeEnv = escapeHtml(envLabel);
        String safeProf = escapeHtml(profileName);
        return """
                <!DOCTYPE html>
                <html lang="en" dir="ltr">
                <head>
                  <meta charset="utf-8">
                  <meta name="viewport" content="width=device-width, initial-scale=1">
                  <title>Qantara Institutional Server (SIMULATION)</title>
                  <style>
                    body { font-family: system-ui, -apple-system, sans-serif; margin: 0; background: #0f172a; color: #f8fafc; }
                    .sim-banner { background: #b45309; color: #fff; padding: 10px 20px; font-weight: 700; text-align: center; }
                    main { max-width: 1040px; margin: 0 auto; padding: 28px 20px 48px; }
                    .header { display: flex; justify-content: space-between; align-items: center; gap: 16px; flex-wrap: wrap; margin-bottom: 24px; }
                    .lang-btn { background: #1e293b; color: #f8fafc; border: 1px solid #475569; border-radius: 8px; padding: 10px 16px; min-height: 44px; cursor: pointer; font-weight: 600; }
                    .grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(240px, 1fr)); gap: 16px; }
                    .card { background: #1e293b; border: 1px solid #334155; border-radius: 12px; padding: 18px; display: flex; flex-direction: column; gap: 10px; }
                    .card h2 { margin: 0; font-size: 1.05rem; color: #38bdf8; }
                    .card p { margin: 0; font-size: 0.92rem; color: #cbd5e1; }
                    .card a { display: inline-flex; align-items: center; justify-content: center; min-height: 44px; padding: 8px 14px; border-radius: 8px; background: #0284c7; color: #fff; text-decoration: none; font-weight: 600; margin-top: auto; }
                    .card a:hover { background: #0369a1; }
                    footer { margin-top: 28px; color: #94a3b8; font-size: 0.85rem; display: flex; flex-wrap: wrap; gap: 12px; align-items: center; }
                    footer a { color: #38bdf8; display: inline-flex; align-items: center; min-height: 44px; min-width: 44px; padding: 0 8px; }
                  </style>
                </head>
                <body>
                  <div class="sim-banner" data-testid="portal-sim-banner">
                    SIMULATION · __ENV__ · Profile: __PROF__ · ORG-1 · EGP-1 (No Real Money) · محاكاة مصرفية افتراضية
                  </div>
                  <main>
                    <div class="header">
                      <div>
                        <h1 data-testid="portal-title" data-en="Qantara Institutional Bank — Simulation Portal" data-ar="بنك قنطرة المؤسسي — بوابة المحاكاة الشاملة">Qantara Institutional Bank — Simulation Portal</h1>
                        <p data-en="10 integrated banking channels + live R1 observability connected to PostgreSQL and Keycloak." data-ar="عشر قنوات مصرفية متكاملة ولوحة مراقبة حية متصلة بقاعدة البيانات وخدمة الهوية.">10 integrated banking channels + live R1 observability connected to PostgreSQL and Keycloak.</p>
                      </div>
                      <button type="button" class="lang-btn" id="toggle-lang" data-testid="portal-lang-btn">العربية (AR)</button>
                    </div>
                    <section class="grid">
                      <div class="card"><h2 data-en="Public Bank Website (W01/W02)" data-ar="الموقع العام للبنك">Public Bank Website (W01/W02)</h2><p data-en="Products, disclosures & onboarding applications" data-ar="المنتجات والإفصاحات وطلبات فتح الحساب">Products, disclosures &amp; onboarding applications</p><a href="/web/?app=public">Open / فتح</a></div>
                      <div class="card"><h2 data-en="Personal Web & Mobile (R01–R07)" data-ar="الخدمات الشخصية ويب وموبايل">Personal Web &amp; Mobile (R01–R07)</h2><p data-en="CONV & ISL accounts, transfers, cards, complaints" data-ar="الحسابات التقليدية والإسلامية والتحويلات والبطاقات">CONV &amp; ISL accounts, transfers, cards, complaints</p><a href="/web/?app=personal">Open / فتح</a></div>
                      <div class="card"><h2 data-en="Mobile Web Preview (390×844)" data-ar="واجهة الهاتف المحمول">Mobile Web Preview (390×844)</h2><p data-en="Retail & corporate mobile customer journeys" data-ar="تطبيق العميل والشركات للهاتف">Retail &amp; corporate mobile customer journeys</p><a href="/mobile/">Open / فتح</a></div>
                      <div class="card"><h2 data-en="Corporate Banking (C01–C05)" data-ar="خدمات الشركات">Corporate Banking (C01–C05)</h2><p data-en="Dual-control payroll batches, mandates & approvals" data-ar="دفعات الرواتب والاعتماد الثنائي والتفويضات">Dual-control payroll batches, mandates &amp; approvals</p><a href="/web/?app=corporate">Open / فتح</a></div>
                      <div class="card"><h2 data-en="Employee & Branch Desktop (E01–E17/B01)" data-ar="بوابة الموظفين والفرع">Employee &amp; Branch Desktop (E01–E17/B01)</h2><p data-en="Teller workstation, vault dual custody & treasury/risk" data-ar="محطة الصراف والخزينة والخزانة والمخاطر">Teller workstation, vault dual custody &amp; treasury/risk</p><a href="/desktop/">Open / فتح</a></div>
                      <div class="card"><h2 data-en="ATM & Self-Service Kiosk (K01/K02)" data-ar="محاكي الصراف الآلي">ATM &amp; Self-Service Kiosk (K01/K02)</h2><p data-en="PIN-free OIDC kiosk withdrawal & auto session wipe" data-ar="السحب الآلي ومسح الجلسة تلقائياً">PIN-free OIDC kiosk withdrawal &amp; auto session wipe</p><a href="/kiosk/">Open / فتح</a></div>
                      <div class="card"><h2 data-en="Executive Dashboard & Tablet (X01)" data-ar="لوحة الإدارة التنفيذية">Executive Dashboard &amp; Tablet (X01)</h2><p data-en="CONV, ISL & Consolidated liquidity/solvency oversight" data-ar="متابعة السيولة والملاءة عبر الدفاتر">CONV, ISL &amp; Consolidated liquidity/solvency oversight</p><a href="/oversight/?mode=executive">Open / فتح</a></div>
                      <div class="card"><h2 data-en="Regulatory Supervision (V01)" data-ar="الرقابة الإشرافية">Regulatory Supervision (V01)</h2><p data-en="Statement inspection, drilldown & bilingual PDFs" data-ar="فحص القوائم المالية والتتبع والتقارير">Statement inspection, drilldown &amp; bilingual PDFs</p><a href="/oversight/?mode=supervision">Open / فتح</a></div>
                      <div class="card"><h2 data-en="Simulation Control Center (M01/M02)" data-ar="مركز التحكم في المحاكاة">Simulation Control Center (M01/M02)</h2><p data-en="Advance date, pause/resume worker & inject shocks" data-ar="تقديم التاريخ وإدارة الصدمات وإعادة التشغيل">Advance date, pause/resume worker &amp; inject shocks</p><a href="/controller/">Open / فتح</a></div>
                      <div class="card"><h2 data-en="Live R1 Observability & SLOs" data-ar="المراقبة الحية ومؤشرات الأداء">Live R1 Observability &amp; SLOs</h2><p data-en="Live Prometheus metrics, latency, pool, SSE & fencing" data-ar="مؤشرات الأداء الحية وقواعد البيانات والبث">Live Prometheus metrics, latency, pool, SSE &amp; fencing</p><a href="/observability/">Open / فتح</a></div>
                    </section>
                    <footer>Health: <a href="/health" style="color:#38bdf8">/health</a> · Ready: <a href="/readyz" style="color:#38bdf8">/readyz</a> · Prometheus: <a href="/metrics" style="color:#38bdf8">/metrics</a></footer>
                  </main>
                  <script>
                    (function () {
                      var urlLang = new URLSearchParams(window.location.search).get("lang");
                      var lang = urlLang === "ar" ? "ar" : "en";
                      var btn = document.getElementById("toggle-lang");
                      function apply() {
                        document.documentElement.lang = lang === "ar" ? "ar-EG" : "en";
                        document.documentElement.dir = lang === "ar" ? "rtl" : "ltr";
                        document.querySelectorAll("[data-en][data-ar]").forEach(function (el) {
                          el.textContent = el.getAttribute(lang === "ar" ? "data-ar" : "data-en");
                        });
                        btn.textContent = lang === "ar" ? "English (EN)" : "العربية (AR)";
                      }
                      btn.addEventListener("click", function () {
                        lang = lang === "ar" ? "en" : "ar";
                        apply();
                      });
                      apply();
                    })();
                  </script>
                </body>
                </html>
                """.replace("__ENV__", safeEnv).replace("__PROF__", safeProf);
    }

    private static String escapeHtml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private SessionStore.AuthenticatedActor authenticate(HttpExchange ex, boolean isWrite) throws SQLException {
        String authHeader = ex.getRequestHeaders().getFirst("Authorization");
        if (authHeader != null && authHeader.startsWith("Bearer ")) {
            String token = authHeader.substring("Bearer ".length()).trim();
            KeycloakVerifier.VerifiedToken verified = keycloak.verifyAccessToken(token);
            return sessions.resolveSubject(verified.subject(), verified.clientId());
        }
        String cookie = readCookie(ex.getRequestHeaders(), SESSION_COOKIE);
        if (cookie != null) {
            if (isWrite) enforceCookieOrigin(ex);
            return sessions.findSession(cookie)
                    .orElseThrow(() -> new KeycloakVerifier.AuthException("Invalid or expired session"));
        }
        throw new KeycloakVerifier.AuthException("Authentication required");
    }

    private void enforceCookieOrigin(HttpExchange ex) {
        String reqOrigin = ex.getRequestHeaders().getFirst("Origin");
        if (reqOrigin != null && !reqOrigin.equals(origin)
                && !reqOrigin.matches("^http://127\\.0\\.0\\.1:[0-9]+$")) {
            throw new KeycloakVerifier.AuthException("Cross-origin session mutation blocked");
        }
    }

    private static boolean isWriteMethod(String method) {
        return "POST".equals(method) || "PUT".equals(method) || "DELETE".equals(method);
    }

    private String resolveAccountReference(UUID runId, String refOrUuid) throws SQLException {
        try {
            UUID acctId = UUID.fromString(refOrUuid);
            try (Connection conn = dataSource.getConnection();
                 PreparedStatement ps = conn.prepareStatement("SELECT reference FROM accounts.account WHERE run = ? AND id = ?")) {
                ps.setObject(1, runId);
                ps.setObject(2, acctId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return rs.getString(1);
                }
            }
        } catch (IllegalArgumentException ignored) {}
        return refOrUuid;
    }

    private PaymentContext paymentCtx(
            SessionStore.AuthenticatedActor actor, ClockService.RunClock now, String key, UUID correlationId) {
        return new PaymentContext(actor.runId(), actor.actorId(), now.currentInstant(), key, correlationId, actor.policy());
    }

    private PaymentContext readCtx(
            SessionStore.AuthenticatedActor actor, ClockService.RunClock now, UUID correlationId) {
        return new PaymentContext(actor.runId(), actor.actorId(), now.currentInstant(), null, correlationId, actor.policy());
    }

    static String requireIdempotencyKey(HttpExchange ex) {
        String key = ex.getRequestHeaders().getFirst("Idempotency-Key");
        if (key == null || !key.matches("^[a-zA-Z0-9._:-]{1,128}$")) {
            throw new IllegalArgumentException("Missing or invalid Idempotency-Key");
        }
        return key;
    }

    static String optionalIdempotencyKey(HttpExchange ex, String fallbackPrefix) {
        String key = ex.getRequestHeaders().getFirst("Idempotency-Key");
        if (key != null && key.matches("^[a-zA-Z0-9._:-]{1,128}$")) return key;
        return fallbackPrefix + "-" + UUID.randomUUID();
    }

    private static <T> T readJson(HttpExchange ex, Class<T> type) throws IOException {
        try (InputStream in = ex.getRequestBody()) {
            byte[] buf = in.readNBytes(MAX_BODY_BYTES + 1);
            if (buf.length > MAX_BODY_BYTES) throw new IllegalArgumentException("Payload too large");
            return MAPPER.readValue(buf, type);
        }
    }

    static JsonNode readJsonTree(HttpExchange ex) throws IOException {
        try (InputStream in = ex.getRequestBody()) {
            byte[] buf = in.readNBytes(MAX_BODY_BYTES + 1);
            if (buf.length > MAX_BODY_BYTES) throw new IllegalArgumentException("Payload too large");
            if (buf.length == 0) return MAPPER.createObjectNode();
            return LENIENT_MAPPER.readTree(buf);
        }
    }

    static void sendJson(HttpExchange ex, int status, Object body) throws IOException {
        byte[] bytes = MAPPER.writeValueAsBytes(body);
        Headers h = ex.getResponseHeaders();
        h.set("Content-Type", "application/json; charset=utf-8");
        h.set("Cache-Control", "no-store");
        h.set("X-Content-Type-Options", "nosniff");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
    }

    static void sendBilingualError(
            HttpExchange ex, int status, String code, UUID correlationId, String msgEn, String msgAr)
            throws IOException {
        if (status >= 400 && status < 500) {
            LAST_DECLINE_CODE.set(code);
        }
        ObjectNode root = MAPPER.createObjectNode();
        root.put("code", code);
        root.put("correlationId", correlationId.toString());
        root.put("retryable", status == 503);
        ObjectNode err = root.putObject("error");
        err.put("code", code);
        err.put("messageEn", msgEn != null ? msgEn : code);
        err.put("messageAr", msgAr != null ? msgAr : code);
        err.put("correlationId", correlationId.toString());
        sendJson(ex, status, root);
    }

    private static TillStatus toTillStatus(CashUnitView v) {
        return new TillStatus(v.id().toString(), v.branchId().toString(), v.code(),
                v.book().name(), v.state().name(), Long.toString(v.balancePiastres()));
    }

    private static TillReceipt toTillReceipt(CashOperationResult r) {
        return new TillReceipt(r.instructionId().toString(), r.revision(), r.journalId().toString(),
                r.cashUnitId().toString(), Long.toString(r.cashUnitBalancePiastres()));
    }

    private static TillReconciliation toTillReconciliation(CashCountView v) {
        return new TillReconciliation(v.id().toString(), v.cashUnitId().toString(), v.businessDate().toString(),
                v.attempt(), Long.toString(v.expectedPiastres()), Long.toString(v.countedPiastres()),
                Long.toString(v.variancePiastres()), v.status());
    }

    private static String readCookie(Headers headers, String name) {
        List<String> cookies = headers.get("Cookie");
        if (cookies == null) return null;
        for (String header : cookies) {
            for (String part : header.split(";")) {
                String trimmed = part.trim();
                int eq = trimmed.indexOf('=');
                if (eq > 0 && trimmed.substring(0, eq).equals(name)) {
                    return trimmed.substring(eq + 1);
                }
            }
        }
        return null;
    }

    static Map<String, String> parseQuery(String raw) {
        Map<String, String> map = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) return map;
        for (String pair : raw.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            if (eq < 0) map.put(urlDecode(pair), "");
            else map.put(urlDecode(pair.substring(0, eq)), urlDecode(pair.substring(eq + 1)));
        }
        return map;
    }

    static String urlDecode(String s) {
        return URLDecoder.decode(s, StandardCharsets.UTF_8);
    }

    private static String sanitizeReturnTo(String raw) {
        if (raw == null || !raw.startsWith("/") || raw.startsWith("//")) return "/";
        return raw;
    }

    private static String randomUrlToken(int bytes) {
        byte[] b = new byte[bytes];
        RNG.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    private static String base64UrlSha256(String value) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(d);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String contentType(String filename) {
        if (filename.endsWith(".html")) return "text/html; charset=utf-8";
        if (filename.endsWith(".js") || filename.endsWith(".mjs")) return "application/javascript; charset=utf-8";
        if (filename.endsWith(".css")) return "text/css; charset=utf-8";
        if (filename.endsWith(".json")) return "application/json; charset=utf-8";
        if (filename.endsWith(".svg")) return "image/svg+xml";
        return "application/octet-stream";
    }

    public static void main(String[] args) throws Exception {
        if (args.length >= 2 && "--health-check".equals(args[0])) {
            HttpClient hc = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
            HttpRequest req = HttpRequest.newBuilder(URI.create(args[1])).timeout(Duration.ofSeconds(3)).GET().build();
            try {
                HttpResponse<Void> resp = hc.send(req, HttpResponse.BodyHandlers.discarding());
                System.exit(resp.statusCode() == 200 ? 0 : 1);
            } catch (Exception ex) {
                System.exit(1);
            }
            return;
        }
        String dbUrl = requireEnv("BANK_DB_URL");
        String dbUser = requireEnv("BANK_DB_USER");
        String dbPassword = requireEnv("BANK_DB_PASSWORD");
        String issuer = requireEnv("BANK_ISSUER");
        String internalIssuer = System.getenv("BANK_ISSUER_INTERNAL");
        String publicOrigin = System.getenv("BANK_PUBLIC_ORIGIN");
        String bindHost = System.getenv().getOrDefault("BANK_BIND_HOST", "127.0.0.1");
        String envLabel = System.getenv().getOrDefault("BANK_ENV_LABEL", "SIM-CAIRO-01");
        String profileName = System.getenv().getOrDefault("BANK_PROFILE", "local");
        String writerId = System.getenv("BANK_WRITER_ID");
        boolean fencing = "true".equalsIgnoreCase(System.getenv().getOrDefault("BANK_WRITER_FENCING", "false"));
        long ttlSec = Long.parseLong(System.getenv().getOrDefault("BANK_WRITER_LEASE_TTL_SECONDS", "30"));
        Path keyDir = Path.of(System.getenv().getOrDefault("BANK_KEY_DIR", ".local/keys"));
        String usersEnv = System.getenv("BANK_I2_USERS_FILE");
        Path usersFile = (usersEnv != null && !usersEnv.isBlank()) ? Path.of(usersEnv) : null;
        String seedEnv = System.getenv("BANK_I2_SEED_FILE");
        Path seedFile = (seedEnv != null && !seedEnv.isBlank()) ? Path.of(seedEnv) : null;
        int port = Integer.parseInt(System.getenv().getOrDefault("BANK_HTTP_PORT", "0"));

        Map<String, Path> mounts = new LinkedHashMap<>();
        addMount(mounts, "/web", System.getenv().getOrDefault("BANK_WEB_APPS_DIR", "clients/web/apps/dist"));
        addMount(mounts, "/desktop", System.getenv().getOrDefault("BANK_DESKTOP_DIR", "clients/desktop/dist"));
        addMount(mounts, "/kiosk", System.getenv().getOrDefault("BANK_KIOSK_DIR", "clients/kiosk/dist"));
        addMount(mounts, "/mobile", System.getenv().getOrDefault("BANK_MOBILE_DIR", "clients/mobile/web-preview/dist"));
        addMount(mounts, "/oversight", System.getenv().getOrDefault("BANK_OVERSIGHT_DIR", "clients/oversight/dist"));
        addMount(mounts, "/controller", System.getenv().getOrDefault("BANK_CONTROLLER_DIR", "clients/controller/dist"));
        addMount(mounts, "/observability", System.getenv().getOrDefault("BANK_OBSERVABILITY_DIR", "observability/dashboard"));

        PooledDataSource ds = PooledDataSource.forPostgres(
                dbUrl,
                dbUser,
                dbPassword,
                envInt("BANK_DB_POOL_MAX", 48),
                envInt("BANK_DB_POOL_MIN_IDLE", 4),
                envInt("BANK_DB_POOL_BORROW_TIMEOUT_MS", 5000),
                envInt("BANK_DB_STATEMENT_TIMEOUT_MS", 30000));

        InstitutionalServer server = new InstitutionalServer(
                ds, issuer, internalIssuer, publicOrigin, bindHost, envLabel, profileName,
                writerId, fencing, ttlSec, keyDir, mounts, usersFile, seedFile, port);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.close();
            ds.close();
        }));
        server.start();
        String portFile = System.getenv("BANK_PORT_FILE");
        if (portFile != null && !portFile.isBlank()) {
            Files.writeString(Path.of(portFile), server.port() + "\n", StandardCharsets.UTF_8);
        }
        System.out.println("BANK_INSTITUTIONAL_SERVER_READY " + server.origin()
                + " profile=" + profileName + " fencingToken=" + server.activeFencingToken);
        System.out.flush();
        Thread.sleep(Long.MAX_VALUE);
    }

    private static int envInt(String name, int def) {
        String v = System.getenv(name);
        if (v == null || v.isBlank()) return def;
        return Integer.parseInt(v.trim());
    }

    private static void addMount(Map<String, Path> mounts, String prefix, String dir) {
        if (dir != null && !dir.isBlank()) {
            Path p = Path.of(dir);
            if (Files.isDirectory(p)) mounts.put(prefix, p);
        }
    }

    private static String requireEnv(String name) {
        String val = System.getenv(name);
        if (val == null || val.isBlank()) throw new IllegalStateException("Missing env " + name);
        return val;
    }
}
