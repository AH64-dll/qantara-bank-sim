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
import java.net.InetAddress;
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
    static final String OIDC_BIND_COOKIE = "qantara_oidc_bind";
    static final Set<String> OIDC_LOGIN_CLIENTS = Set.of("bank-web", "bank-ops", "bank-audit", "bank-kiosk");
    private static final Pattern LOOPBACK_HOST_PORT = Pattern.compile(
            "^(?:127\\.0\\.0\\.1|localhost|\\[::1\\])(?::[0-9]{1,5})?$");
    private static final Pattern IPV4_OR_V6_LITERAL = Pattern.compile("^[0-9a-fA-F:.]{2,64}$");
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

    private record PendingOidc(
            String verifier,
            String clientId,
            String returnTo,
            String callbackUri,
            String browserNonceHash,
            String clientIp,
            Instant expiresAt) {}
    private record AuthContext(SessionStore.AuthenticatedActor actor, Instant bearerExpiresAt) {}
    private record LoginThrottle(int failures, Instant windowStart) {}
    static final int MAX_OIDC_STATES = 2048;
    static final int MAX_OIDC_STATES_PER_IP = 32;
    private static final int MAX_LOGIN_THROTTLE_ENTRIES = 4096;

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
    private final Map<String, LoginThrottle> loginThrottles = new ConcurrentHashMap<>();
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
        this.writerFence = new WriterFenceService(this.dataSource);
        CloseOrchestrator.ActiveWriterCheck writerCheck = new CloseOrchestrator.ActiveWriterCheck() {
            @Override
            public void assertActive(UUID runId) throws SQLException {
                if (writerFencingEnabled) {
                    writerFence.assertActiveWriter(runId, activeWriterId, activeFencingToken);
                }
            }

            @Override
            public void assertActiveInTx(Connection tx, UUID runId) throws SQLException {
                if (writerFencingEnabled) {
                    writerFence.assertActiveWriterInTx(tx, runId, activeWriterId, activeFencingToken);
                }
            }
        };
        this.closer = new CloseOrchestrator(
                this.dataSource, access, clock, signer, pauseClose, 0L, writerCheck);
        this.activity = new ActivityStreamService(this.dataSource, access, payments, clock);
        this.staticMounts = staticMounts != null ? Map.copyOf(staticMounts) : Map.of();
        this.usersConfig = loadUsersConfig(usersFile);
        this.opsHandler = new InstitutionalOpsHandler(
                this.dataSource, access, payments, clock, closer, seedFile, writerCheck);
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
        if (writerFencingEnabled) {
            if (configuredWriterId == null || leasedRunId == null) {
                throw new IllegalStateException(
                        "EG_FENCE: Writer fencing requires non-blank writerId and resolvable single runId");
            }
            boolean forcePromote = "true".equalsIgnoreCase(
                    System.getenv().getOrDefault("BANK_WRITER_FORCE_PROMOTE", "false"));
            WriterFenceService.Lease lease = forcePromote
                    ? writerFence.acquireOrPromote(
                            leasedRunId, configuredWriterId, Duration.ofSeconds(leaseTtlSeconds), "server-start-force")
                    : writerFence.acquireExclusive(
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
                        metrics.setWriterLease(ok, activeFencingToken);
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
                applySecurityHeaders(h, false);
                ex.sendResponseHeaders(200, body.length);
                ex.getResponseBody().write(body);
                return;
            }
            if (path.startsWith("/api/v1/test/") || path.startsWith("/v1/test/")) {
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
                AuthContext auth = authenticate(ex, false);
                ObjectNode sess = opsHandler.buildBffSession(auth.actor());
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
                    AuthContext auth = authenticate(ex, isWriteMethod(method));
                    if (isWriteMethod(method)) {
                        writerFence.assertActiveWriter(auth.actor().runId(), activeWriterId, activeFencingToken);
                    }
                    opsHandler.handleRoute(ex, auth.actor(), method, normalized, correlationId);
                    if (isWriteMethod(method)) {
                        activity.invalidateHead(auth.actor().runId());
                    }
                    return;
                }
                path = normalized;
            }
            if (path.startsWith("/v1/")) {
                AuthContext auth = authenticate(ex, isWriteMethod(method));
                if (isWriteMethod(method)) {
                    writerFence.assertActiveWriter(auth.actor().runId(), activeWriterId, activeFencingToken);
                }
                if (opsHandler.canHandle(path)) {
                    opsHandler.handleRoute(ex, auth.actor(), method, path, correlationId);
                } else {
                    handleCoreApi(ex, auth, method, path, correlationId);
                }
                if (isWriteMethod(method) && !isSse) {
                    activity.invalidateHead(auth.actor().runId());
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
                if (!writerFence.isLeaseActive(leasedRunId, activeWriterId, activeFencingToken)) {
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
        enforceCookieOrigin(ex, false);
        String clientIp = resolveClientIp(ex);
        boolean checkIpSpray = !isLoopbackLiteral(clientIp);
        String ipKey = "ip:" + clientIp;
        if (checkIpSpray && isLoginThrottled(ipKey, 30)) {
            ex.getResponseHeaders().set("Retry-After", "60");
            sendBilingualError(ex, 429, "TOO_MANY_REQUESTS", correlationId,
                    "Too many failed login attempts. Retry later.",
                    "تم تجاوز الحد المسموح لمحاولات الدخول الفاشلة.");
            return;
        }
        JsonNode body = readJsonTree(ex);
        String directUser = body.path("username").asText("").trim();
        String directPass = body.path("password").asText("");
        String requestedClient = body.path("clientId").asText("bank-web").trim();
        if (!Set.of("bank-web", "bank-ops", "bank-audit").contains(requestedClient)) {
            requestedClient = "bank-web";
        }
        String rawAlias = body.path("actorId").asText(body.path("persona").asText(""));
        String personaKey = mapPersonaAlias(rawAlias);
        String acctRaw = !directUser.isEmpty() ? directUser : (!personaKey.isEmpty() ? personaKey : "?");
        String acctKey = "ipacct:" + clientIp + ":acct:" + acctRaw.toLowerCase(java.util.Locale.ROOT);
        if (isLoginThrottled(acctKey, 10)) {
            ex.getResponseHeaders().set("Retry-After", "60");
            sendBilingualError(ex, 429, "TOO_MANY_REQUESTS", correlationId,
                    "Too many failed login attempts. Retry later.",
                    "تم تجاوز الحد المسموح لمحاولات الدخول الفاشلة.");
            return;
        }
        String username;
        String password;
        if (!directUser.isEmpty() && !directPass.isEmpty()) {
            username = directUser;
            password = directPass;
        } else {
            JsonNode creds = usersConfig.get(personaKey);
            if (creds == null) {
                if (checkIpSpray) recordLoginFailure(ipKey);
                recordLoginFailure(acctKey);
                sendBilingualError(ex, 401, "UNKNOWN_PERSONA", correlationId,
                        "Unknown simulation persona: " + rawAlias,
                        "هوية المحاكاة غير معروفة.");
                return;
            }
            username = creds.path("username").asText("");
            password = creds.path("password").asText("");
        }
        KeycloakVerifier.VerifiedToken verified;
        try {
            verified = keycloak.exchangePasswordGrant(requestedClient, username, password);
        } catch (KeycloakVerifier.AuthException failed) {
            if (checkIpSpray) recordLoginFailure(ipKey);
            recordLoginFailure(acctKey);
            throw failed;
        }
        loginThrottles.remove(acctKey);
        SessionStore.AuthenticatedActor actor = sessions.resolveSubject(verified.subject(), verified.clientId());
        String sessionToken = sessions.createSession(actor, verified.expiresAt());
        ex.getResponseHeaders().add("Set-Cookie", sessionCookieHeader(ex, origin, sessionToken, -1));
        ObjectNode out = MAPPER.createObjectNode();
        out.set("session", opsHandler.buildBffSession(actor));
        sendJson(ex, 200, out);
    }

    private boolean isLoginThrottled(String key, int maxFailures) {
        Instant now = Instant.now();
        LoginThrottle current = loginThrottles.computeIfPresent(key, (k, prev) ->
                Duration.between(prev.windowStart(), now).getSeconds() >= 60 ? null : prev);
        return current != null && current.failures() >= maxFailures;
    }

    private void recordLoginFailure(String key) {
        Instant now = Instant.now();
        if (loginThrottles.size() >= MAX_LOGIN_THROTTLE_ENTRIES) {
            loginThrottles.entrySet().removeIf(e -> Duration.between(e.getValue().windowStart(), now).getSeconds() >= 60);
            if (loginThrottles.size() >= MAX_LOGIN_THROTTLE_ENTRIES) {
                int toEvict = Math.max(1, loginThrottles.size() / 4);
                loginThrottles.entrySet().stream()
                        .sorted((a, b) -> a.getValue().windowStart().compareTo(b.getValue().windowStart()))
                        .limit(toEvict)
                        .toList()
                        .forEach(e -> loginThrottles.remove(e.getKey(), e.getValue()));
            }
        }
        loginThrottles.compute(key, (k, prev) -> {
            if (prev == null || Duration.between(prev.windowStart(), now).getSeconds() >= 60) {
                return new LoginThrottle(1, now);
            }
            return new LoginThrottle(prev.failures() + 1, prev.windowStart());
        });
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
        enforceCookieOrigin(ex, true);
        String raw = readCookie(ex.getRequestHeaders(), SESSION_COOKIE);
        if (raw != null) sessions.deleteSession(raw);
        ex.getResponseHeaders().add("Set-Cookie", sessionCookieHeader(ex, origin, "", 0));
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        sendJson(ex, 200, MAPPER.createObjectNode().put("ok", true));
    }

    private void handleAuth(HttpExchange ex, String method, String path, UUID correlationId) throws Exception {
        Map<String, String> query = parseQuery(ex.getRequestURI().getRawQuery());
        if ("/auth/login".equals(path) && "GET".equals(method)) {
            String client = query.getOrDefault("client", "bank-web");
            if (!OIDC_LOGIN_CLIENTS.contains(client)) {
                sendBilingualError(ex, 400, "INVALID_OIDC_CLIENT", correlationId,
                        "Unsupported OIDC client", "عميل OIDC غير مدعوم");
                return;
            }
            Instant now = Instant.now();
            oidcStates.entrySet().removeIf(e -> e.getValue().expiresAt().isBefore(now));
            String clientIp = resolveClientIp(ex);
            long ipPendingCount = oidcStates.values().stream()
                    .filter(p -> clientIp.equals(p.clientIp()))
                    .count();
            if (oidcStates.size() >= MAX_OIDC_STATES || ipPendingCount >= MAX_OIDC_STATES_PER_IP) {
                ex.getResponseHeaders().set("Retry-After", "60");
                sendBilingualError(ex, 429, "TOO_MANY_REQUESTS", correlationId,
                        "Too many pending login handshakes.", "عدد كبير من جلسات الدخول المعلقة.");
                return;
            }
            String lang = "ar".equals(query.get("lang")) ? "ar" : "en";
            String returnTo = sanitizeReturnTo(query.getOrDefault("returnTo", "/?lang=" + lang));
            String callbackUri = effectiveCallbackOrigin(ex, origin) + "/auth/callback";
            String state = randomUrlToken(24);
            String verifier = randomUrlToken(32);
            String challenge = base64UrlSha256(verifier);
            String browserNonce = randomUrlToken(24);
            String authUrl = keycloak.buildAuthorizeUrl(client, callbackUri, state, challenge, lang);
            oidcStates.put(state, new PendingOidc(
                    verifier, client, returnTo, callbackUri, base64UrlSha256(browserNonce), clientIp, now.plusSeconds(300)));
            ex.getResponseHeaders().add("Set-Cookie", oidcBindCookieHeader(ex, origin, browserNonce, 300));
            ex.getResponseHeaders().set("Location", authUrl);
            ex.getResponseHeaders().set("Cache-Control", "no-store");
            applySecurityHeaders(ex.getResponseHeaders(), false);
            ex.sendResponseHeaders(302, -1);
            return;
        }
        if ("/auth/callback".equals(path) && "GET".equals(method)) {
            String state = query.get("state");
            String code = query.get("code");
            String browserNonce = readCookie(ex.getRequestHeaders(), OIDC_BIND_COOKIE);
            PendingOidc pending = state != null ? oidcStates.get(state) : null;
            Instant now = Instant.now();
            boolean validNonce = pending != null && browserNonce != null && !browserNonce.isBlank()
                    && MessageDigest.isEqual(
                            base64UrlSha256(browserNonce).getBytes(StandardCharsets.UTF_8),
                            pending.browserNonceHash().getBytes(StandardCharsets.UTF_8));
            if (pending == null || pending.expiresAt().isBefore(now)) {
                if (pending != null) oidcStates.remove(state, pending);
                ex.getResponseHeaders().add("Set-Cookie", oidcBindCookieHeader(ex, origin, "", 0));
                sendBilingualError(ex, 400, "INVALID_OIDC_STATE", correlationId, "Invalid OIDC state", "حالة OIDC غير صالحة");
                return;
            }
            if (!validNonce || code == null || code.isBlank() || !oidcStates.remove(state, pending)) {
                if (validNonce) ex.getResponseHeaders().add("Set-Cookie", oidcBindCookieHeader(ex, origin, "", 0));
                sendBilingualError(ex, 400, "INVALID_OIDC_STATE", correlationId, "Invalid OIDC state", "حالة OIDC غير صالحة");
                return;
            }
            ex.getResponseHeaders().add("Set-Cookie", oidcBindCookieHeader(ex, origin, "", 0));
            KeycloakVerifier.VerifiedToken verified = keycloak.exchangeAuthorizationCode(
                    pending.clientId(), code, pending.callbackUri(), pending.verifier());
            SessionStore.AuthenticatedActor actor = sessions.resolveSubject(verified.subject(), verified.clientId());
            String sessionToken = sessions.createSession(actor, verified.expiresAt());
            ex.getResponseHeaders().add("Set-Cookie", sessionCookieHeader(ex, origin, sessionToken, -1));
            ex.getResponseHeaders().set("Location", pending.returnTo());
            ex.getResponseHeaders().set("Cache-Control", "no-store");
            applySecurityHeaders(ex.getResponseHeaders(), false);
            ex.sendResponseHeaders(302, -1);
            return;
        }
        if ("/auth/logout".equals(path) && "POST".equals(method)) {
            enforceCookieOrigin(ex, true);
            String raw = readCookie(ex.getRequestHeaders(), SESSION_COOKIE);
            if (raw != null) sessions.deleteSession(raw);
            ex.getResponseHeaders().add("Set-Cookie", sessionCookieHeader(ex, origin, "", 0));
            ex.getResponseHeaders().set("Cache-Control", "no-store");
            applySecurityHeaders(ex.getResponseHeaders(), false);
            ex.sendResponseHeaders(204, -1);
            return;
        }
        if ("/auth/me".equals(path) && "GET".equals(method)) {
            AuthContext auth = authenticate(ex, false);
            ObjectNode sess = opsHandler.buildBffSession(auth.actor());
            ObjectNode resp = sess.deepCopy();
            resp.set("session", sess);
            sendJson(ex, 200, resp);
            return;
        }
        sendBilingualError(ex, 404, "NOT_FOUND", correlationId, "Not found", "غير موجود");
    }

    private void handleCoreApi(
            HttpExchange ex, AuthContext auth, String method, String path, UUID correlationId)
            throws Exception {
        SessionStore.AuthenticatedActor actor = auth.actor();
        ClockService.RunClock now = clock.current(actor.runId());

        if ("/v1/activity".equals(path) && "GET".equals(method)) {
            handleActivitySse(ex, actor, auth.bearerExpiresAt(), correlationId);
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
            HttpExchange ex, SessionStore.AuthenticatedActor actor, Instant bearerExpiresAt, UUID correlationId)
            throws Exception {
        Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery());
        String lastId = ex.getRequestHeaders().getFirst("Last-Event-ID");
        if (lastId == null || lastId.isBlank()) lastId = q.get("cursor");
        long cursor = (lastId != null && !lastId.isBlank()) ? Long.parseLong(lastId) : 0L;
        boolean once = "true".equals(q.get("once"));

        Headers h = ex.getResponseHeaders();
        h.set("Content-Type", "text/event-stream; charset=utf-8");
        h.set("Cache-Control", "no-store");
        applySecurityHeaders(h, false);
        ex.sendResponseHeaders(200, 0);

        String cookie = bearerExpiresAt == null ? readCookie(ex.getRequestHeaders(), SESSION_COOKIE) : null;
        OutputStream os = ex.getResponseBody();
        metrics.sseOpened();
        try {
            long lastKeepalive = System.currentTimeMillis();
            long lastAuthRecheck = System.currentTimeMillis();
            while (running) {
                long loopStartNs = System.nanoTime();
                if (System.currentTimeMillis() - lastAuthRecheck >= 5000) {
                    if (bearerExpiresAt != null && !Instant.now().isBefore(bearerExpiresAt)) {
                        return;
                    }
                    if (cookie != null && sessions.findSession(cookie).isEmpty()) {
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

    private static final String PORTAL_JS = """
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
                if (btn) btn.textContent = lang === "ar" ? "English (EN)" : "العربية (AR)";
              }
              if (btn) {
                btn.addEventListener("click", function () {
                  lang = lang === "ar" ? "en" : "ar";
                  apply();
                });
              }
              apply();
            })();
            """;

    private void handleStatic(HttpExchange ex, String method, String path) throws IOException {
        if (!"GET".equals(method) && !"HEAD".equals(method)) {
            ex.sendResponseHeaders(405, -1);
            return;
        }
        if ("/portal.js".equals(path)) {
            byte[] js = PORTAL_JS.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/javascript; charset=utf-8");
            ex.getResponseHeaders().set("Cache-Control", "no-store");
            applySecurityHeaders(ex.getResponseHeaders(), false);
            ex.sendResponseHeaders(200, js.length);
            if ("GET".equals(method)) ex.getResponseBody().write(js);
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
                String ct = contentType(target.getFileName().toString());
                ex.getResponseHeaders().set("Content-Type", ct);
                applySecurityHeaders(ex.getResponseHeaders(), ct.startsWith("text/html"));
                ex.sendResponseHeaders(200, bytes.length);
                if ("GET".equals(method)) ex.getResponseBody().write(bytes);
                return;
            }
        }
        byte[] portal = buildPortalDirectoryHtml(envLabel, profileName).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        applySecurityHeaders(ex.getResponseHeaders(), true);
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
                  <title>Qantara Institutional Bank — Official Simulation Portal</title>
                  <style>
                    * { box-sizing: border-box; }
                    body { font-family: 'IBM Plex Sans Arabic', 'Noto Sans', system-ui, -apple-system, sans-serif; margin: 0; background: #F6F4EE; color: #102125; line-height: 1.5; }
                    .sim-banner { background: #FEF3C7; color: #5C2D06; border-bottom: 2px solid #B45309; padding: 10px 20px; font-weight: 700; text-align: center; font-size: 0.9rem; }
                    .masthead { background: #0B1F2E; color: #F8F7F3; border-bottom: 3px solid #C5933A; padding: 18px 20px; }
                    .masthead__inner { max-width: 1120px; margin: 0 auto; display: flex; justify-content: space-between; align-items: center; gap: 16px; flex-wrap: wrap; }
                    .brand { display: flex; align-items: center; gap: 12px; }
                    .crest { width: 44px; height: 44px; border-radius: 10px; background: #132C40; border: 1px solid #C5933A; display: inline-flex; align-items: center; justify-content: center; flex-shrink: 0; }
                    .lang-btn { background: #FBF4E4; color: #0B1F2E; border: 1px solid #E5C787; border-radius: 8px; padding: 10px 18px; min-height: 44px; min-width: 44px; cursor: pointer; font-weight: 700; font-family: inherit; }
                    main { max-width: 1120px; margin: 0 auto; padding: 22px 20px 48px; display: flex; flex-direction: column; gap: 22px; }
                    .guide-box { background: #FFFFFF; border: 1px solid #D8D2C5; border-top: 4px solid #C5933A; border-radius: 12px; padding: 16px; display: flex; flex-direction: column; gap: 10px; }
                    .guide-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 260px), 1fr)); gap: 12px; }
                    .guide-details { background: #F6F4EE; border: 1px solid #D8D2C5; border-radius: 8px; padding: 8px 12px; }
                    .guide-details summary { cursor: pointer; font-weight: 700; color: #0B1F2E; min-height: 44px; display: flex; align-items: center; justify-content: space-between; }
                    .group-title { margin: 0 0 10px; font-size: 1.05rem; color: #0B1F2E; border-inline-start: 4px solid #C5933A; padding-inline-start: 10px; }
                    .grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 245px), 1fr)); gap: 14px; }
                    .card { background: #FFFFFF; border: 1px solid #D8D2C5; border-top: 3px solid #0B1F2E; border-radius: 12px; padding: 16px; display: flex; flex-direction: column; gap: 8px; box-shadow: 0 1px 2px rgba(16,33,37,0.05); }
                    .card h3 { margin: 0; font-size: 1rem; color: #0D4A52; }
                    .card p { margin: 0; font-size: 0.88rem; color: #334A50; }
                    .card a { display: inline-flex; align-items: center; justify-content: center; min-height: 44px; min-width: 44px; padding: 8px 14px; border-radius: 8px; background: #0D4A52; color: #FFFFFF; text-decoration: none; font-weight: 600; margin-top: auto; }
                    .card a:hover { background: #09373D; }
                    footer { padding-top: 16px; border-top: 1px solid #D8D2C5; color: #4F656B; font-size: 0.85rem; display: flex; flex-wrap: wrap; gap: 12px; align-items: center; }
                    footer a { color: #0D4A52; font-weight: 600; display: inline-flex; align-items: center; min-height: 44px; min-width: 44px; padding: 0 8px; }
                  </style>
                </head>
                <body>
                  <div class="sim-banner" data-testid="portal-sim-banner">
                    SIMULATION · __ENV__ · Profile: __PROF__ · ORG-1 · EGP-1 (No Real Money) · محاكاة مصرفية افتراضية
                  </div>
                  <header class="masthead">
                    <div class="masthead__inner">
                      <div class="brand">
                        <span class="crest" aria-hidden="true">
                          <svg width="28" height="28" viewBox="0 0 32 32" fill="none">
                            <rect x="3" y="25" width="26" height="3" rx="1.5" fill="#C5933A" />
                            <path d="M5 23V16C5 9.925 9.925 5 16 5C22.075 5 27 9.925 27 16V23" stroke="#E5C787" stroke-width="2.6" stroke-linecap="round" />
                            <path d="M10.5 23V16.5C10.5 13.462 12.962 11 16 11C19.038 11 21.5 13.462 21.5 16.5V23" stroke="#C5933A" stroke-width="2.2" stroke-linecap="round" />
                            <circle cx="16" cy="7.5" r="1.8" fill="#FBF4E4" />
                          </svg>
                        </span>
                        <div>
                          <h1 style="margin:0;font-size:1.35rem;" data-testid="portal-title" data-en="Qantara Institutional Bank — Simulation Portal" data-ar="بنك قنطرة المؤسسي — البوابة الرسمية الشاملة">Qantara Institutional Bank — Simulation Portal</h1>
                          <p style="margin:3px 0 0;color:#D7E2E7;font-size:0.86rem;" data-en="10 official banking portals + live health metrics backed by PostgreSQL, EdDSA/Ed25519 Keycloak, and Hybrid PQC TLS 1.3." data-ar="عشر بوابات مصرفية متكاملة ولوحة مراقبة حية متصلة بقاعدة البيانات وهوية Ed25519 وتشفير PQC.">10 official banking portals + live health metrics backed by PostgreSQL, EdDSA/Ed25519 Keycloak, and Hybrid PQC TLS 1.3.</p>
                        </div>
                      </div>
                      <button type="button" class="lang-btn" id="toggle-lang" data-testid="portal-lang-btn">العربية (AR)</button>
                    </div>
                  </header>
                  <main>
                    <section class="guide-box" data-testid="portal-guide-box">
                      <strong data-en="New to Qantara? Start here" data-ar="جديد في منصة قنطرة؟ ابدأ من هنا">New to Qantara? Start here</strong>
                      <p style="margin:0;font-size:0.9rem;color:#334A50;" data-en="Every banking channel below runs live against real PostgreSQL double-entry ledgers using synthetic balances (EGP-1) and simulated personas — never real money." data-ar="تعمل كل البوابات أدناه مباشرة على قيود مزدوجة حقيقية في PostgreSQL بأرصدة تجريبية فقط دون أموال حقيقية.">Every banking channel below runs live against real PostgreSQL double-entry ledgers using synthetic balances (EGP-1) and simulated personas — never real money.</p>
                      <div class="guide-grid">
                        <details class="guide-details">
                          <summary data-en="3-Step Tour Guide" data-ar="جولة البداية السريعة (٣ خطوات)">3-Step Tour Guide</summary>
                          <ol style="margin:6px 0 2px;padding-inline-start:20px;font-size:0.86rem;">
                            <li data-en="1. Customers: open Personal Banking (R01–R07) and sign in as emp-01 to view balances, Murabaha loans &amp; send transfers." data-ar="١. للأفراد: افتح بوابة الأفراد وسجّل الدخول كـ emp-01 لاستعراض الرصيد والمرابحة وإجراء التحويلات.">1. Customers: open Personal Banking (R01–R07) and sign in as emp-01 to view balances, Murabaha loans &amp; send transfers.</li>
                            <li data-en="2. Dual Control: open Corporate Banking (C01–C05), prepare payroll as corp-prep, then approve as corp-sign." data-ar="٢. للرقابة الثنائية: افتح الشركات، وأعدّ الرواتب كـ corp-prep ثم اعتمدها كـ corp-sign.">2. Dual Control: open Corporate Banking (C01–C05), prepare payroll as corp-prep, then approve as corp-sign.</li>
                            <li data-en="3. Audit &amp; Live Shocks: inject shocks in Simulation Control (M02) and watch Executive Dashboard (X01) &amp; Observability update." data-ar="٣. للمراقبة: احقن صدمة في مركز التحكم (M02) وشاهد التحديث الفوري في لوحة الإدارة (X01) والمراقبة الحية.">3. Audit &amp; Live Shocks: inject shocks in Simulation Control (M02) and watch Executive Dashboard (X01) &amp; Observability update.</li>
                          </ol>
                        </details>
                        <details class="guide-details">
                          <summary data-en="Quick Glossary: Key Terms" data-ar="شرح مبسط لأهم المصطلحات">Quick Glossary: Key Terms</summary>
                          <div style="margin-top:6px;font-size:0.84rem;display:grid;gap:6px;">
                            <div><strong data-en="CONV vs. ISL (Dual-Book):" data-ar="التقليدي والإسلامي:">CONV vs. ISL (Dual-Book):</strong> <span data-en="Conventional loans/deposits and Islamic Murabaha ledgers are isolated strictly." data-ar="دفاتر مستقلة للفوائد التقليدية وللمرابحة الإسلامية.">Conventional loans/deposits and Islamic Murabaha ledgers are isolated strictly.</span></div>
                            <div><strong data-en="Maker-Checker:" data-ar="المعدّ والمعتمد:">Maker-Checker:</strong> <span data-en="Same person cannot prepare and approve payroll or branch vault releases." data-ar="يُمنع نفس الشخص من إعداد واعتماد نفس الدفعة أو حركة الخزينة.">Same person cannot prepare and approve payroll or branch vault releases.</span></div>
                            <div><strong data-en="Zero-RSA PQC Security:" data-ar="أمان Ed25519 وتشفير ما بعد الكم:">Zero-RSA PQC Security:</strong> <span data-en="Ed25519 tokens and X25519MLKEM768 TLS 1.3 replace legacy RSA keys." data-ar="توقيعات Ed25519 وتشفير X25519MLKEM768 بدلاً من RSA التقليدي.">Ed25519 tokens and X25519MLKEM768 TLS 1.3 replace legacy RSA keys.</span></div>
                          </div>
                        </details>
                      </div>
                    </section>

                    <section>
                      <h2 class="group-title" data-en="1. Customer &amp; Corporate Channels" data-ar="١. قنوات الأفراد والشركات والخدمة الذاتية">1. Customer &amp; Corporate Channels</h2>
                      <div class="grid">
                        <div class="card"><h3 data-en="Public Bank Website (W01/W02)" data-ar="الموقع العام للبنك (W01/W02)">Public Bank Website (W01/W02)</h3><p data-en="Compare Conventional &amp; Islamic products and start onboarding applications" data-ar="مقارنة المنتجات التقليدية والإسلامية وتقديم طلبات فتح الحساب">Compare Conventional &amp; Islamic products and start onboarding applications</p><a href="/web/?app=public" data-en="Open Public Portal" data-ar="فتح البوابة العامة">Open Public Portal</a></div>
                        <div class="card"><h3 data-en="Personal Banking (R01–R07)" data-ar="الخدمات الشخصية (R01–R07)">Personal Banking (R01–R07)</h3><p data-en="Balances, statements, Murabaha schedules, transfers, bills, cards &amp; complaints" data-ar="الأرصدة والكشوف وجدول المرابحة والتحويلات والفواتير والبطاقات والشكاوى">Balances, statements, Murabaha schedules, transfers, bills, cards &amp; complaints</p><a href="/web/?app=personal" data-en="Open Personal Banking" data-ar="فتح حسابات الأفراد">Open Personal Banking</a></div>
                        <div class="card"><h3 data-en="Mobile Web Preview (390×844)" data-ar="معاينة الهاتف المحمول">Mobile Web Preview (390×844)</h3><p data-en="Touch-first mobile retail &amp; corporate approver views" data-ar="واجهة الهاتف المخصصة للأفراد ومعتمدي الشركات">Touch-first mobile retail &amp; corporate approver views</p><a href="/mobile/" data-en="Open Mobile Preview" data-ar="فتح واجهة الهاتف">Open Mobile Preview</a></div>
                        <div class="card"><h3 data-en="Corporate Banking (C01–C05)" data-ar="خدمات الشركات (C01–C05)">Corporate Banking (C01–C05)</h3><p data-en="Dual-control payroll batches, mandates, supplier files &amp; credit draws" data-ar="دفعات الرواتب بالاعتماد الثنائي والتفويضات والموردين">Dual-control payroll batches, mandates, supplier files &amp; credit draws</p><a href="/web/?app=corporate" data-en="Open Corporate Banking" data-ar="فتح بوابة الشركات">Open Corporate Banking</a></div>
                        <div class="card"><h3 data-en="ATM &amp; Self-Service Kiosk (K01/K02)" data-ar="محاكي الصراف الآلي (K01/K02)">ATM &amp; Self-Service Kiosk (K01/K02)</h3><p data-en="Cardless OIDC cash withdrawal, uncertain dispense &amp; session wipe" data-ar="السحب الآلي واختبار تعثر الصرف والمسح التلقائي للجلسة">Cardless OIDC cash withdrawal, uncertain dispense &amp; session wipe</p><a href="/kiosk/" data-en="Open ATM Simulator" data-ar="فتح محاكي الصراف الآلي">Open ATM Simulator</a></div>
                      </div>
                    </section>

                    <section>
                      <h2 class="group-title" data-en="2. Branch, Teller &amp; Institutional Operations" data-ar="٢. الفروع والصرافين والعمليات المؤسسية">2. Branch, Teller &amp; Institutional Operations</h2>
                      <div class="grid">
                        <div class="card"><h3 data-en="Teller &amp; Branch Desktop (T01/B01/E01)" data-ar="محطة الصراف والفرع والموظفين">Teller &amp; Branch Desktop (T01/B01/E01)</h3><p data-en="Physical cash till desk, branch vault dual custody &amp; institutional controls" data-ar="درج الصراف والرقابة الثنائية للخزينة والعمليات المؤسسية">Physical cash till desk, branch vault dual custody &amp; institutional controls</p><a href="/desktop/" data-en="Open Workstation" data-ar="فتح محطة العمل">Open Workstation</a></div>
                        <div class="card"><h3 data-en="Back-Office Employees (E01–E18)" data-ar="بوابة الموظفين والحوكمة (E01–E18)">Back-Office Employees (E01–E18)</h3><p data-en="KYC activation, E12 period close, EG07 secrecy &amp; Treasury/Risk/AML" data-ar="تفعيل العملاء وإغلاق اليوم وسرية EG07 والخزانة والمخاطر">KYC activation, E12 period close, EG07 secrecy &amp; Treasury/Risk/AML</p><a href="/web/?app=employee" data-en="Open Back-Office" data-ar="فتح بوابة الموظفين">Open Back-Office</a></div>
                      </div>
                    </section>

                    <section>
                      <h2 class="group-title" data-en="3. Executive Oversight, Supervision &amp; Live Control" data-ar="٣. الإدارة التنفيذية والرقابة ومركز التحكم">3. Executive Oversight, Supervision &amp; Live Control</h2>
                      <div class="grid">
                        <div class="card"><h3 data-en="Executive Dashboard (X01)" data-ar="لوحة الإدارة التنفيذية (X01)">Executive Dashboard (X01)</h3><p data-en="Read-only CONV, ISL &amp; Consolidated liquidity (LCR/NSFR) and solvency" data-ar="متابعة السيولة والملاءة عبر الدفاتر التقليدية والإسلامية والموحدة">Read-only CONV, ISL &amp; Consolidated liquidity (LCR/NSFR) and solvency</p><a href="/oversight/?mode=executive" data-en="Open Executive View" data-ar="فتح اللوحة التنفيذية">Open Executive View</a></div>
                        <div class="card"><h3 data-en="Regulatory Supervision (V01)" data-ar="الرقابة الإشرافية والتدقيق (V01)">Regulatory Supervision (V01)</h3><p data-en="Sealed close snapshots, GL drilldown, EG05 findings &amp; remediation" data-ar="فحص اللقطات المغلقة وتتبع الأستاذ العام وإخطارات المدقق">Sealed close snapshots, GL drilldown, EG05 findings &amp; remediation</p><a href="/oversight/?mode=supervision" data-en="Open Supervision" data-ar="فتح بوابة الرقابة">Open Supervision</a></div>
                        <div class="card"><h3 data-en="Simulation Control Center (M01/M02)" data-ar="مركز التحكم في المحاكاة (M01/M02)">Simulation Control Center (M01/M02)</h3><p data-en="Scale seeding, business clock control, causal shocks &amp; replay digests" data-ar="ضبط النطاق وتقديم الزمن وحقن الصدمات ومقارنة الإعادة">Scale seeding, business clock control, causal shocks &amp; replay digests</p><a href="/controller/" data-en="Open Controller" data-ar="فتح مركز التحكم">Open Controller</a></div>
                        <div class="card"><h3 data-en="Live Operations &amp; SLOs" data-ar="المراقبة الحية ومؤشرات الأداء">Live Operations &amp; SLOs</h3><p data-en="Live Prometheus metrics, latency p95/p99, DB pool, SSE &amp; writer lease" data-ar="مؤشرات الأداء الحية وزمن الاستجابة ومجمع قاعدة البيانات وعقد الكاتب">Live Prometheus metrics, latency p95/p99, DB pool, SSE &amp; writer lease</p><a href="/observability/" data-en="Open Observability" data-ar="فتح لوحة المراقبة">Open Observability</a></div>
                      </div>
                    </section>

                    <footer>
                      <span data-en="System Endpoints:" data-ar="نقاط الفحص التقنية:">System Endpoints:</span>
                      <a href="/health">/health</a>
                      <a href="/readyz">/readyz</a>
                      <a href="/metrics">/metrics</a>
                    </footer>
                  </main>
                  <script src="/portal.js"></script>
                </body>
                </html>
                """.replace("__ENV__", safeEnv).replace("__PROF__", safeProf);
    }

    private static String escapeHtml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private AuthContext authenticate(HttpExchange ex, boolean isWrite) throws SQLException {
        String authHeader = ex.getRequestHeaders().getFirst("Authorization");
        if (authHeader != null && authHeader.startsWith("Bearer ")) {
            String token = authHeader.substring("Bearer ".length()).trim();
            KeycloakVerifier.VerifiedToken verified = keycloak.verifyAccessToken(token);
            return new AuthContext(sessions.resolveSubject(verified.subject(), verified.clientId()), verified.expiresAt());
        }
        String cookie = readCookie(ex.getRequestHeaders(), SESSION_COOKIE);
        if (cookie != null) {
            if (isWrite) enforceCookieOrigin(ex, true);
            SessionStore.AuthenticatedActor actor = sessions.findSession(cookie)
                    .orElseThrow(() -> new KeycloakVerifier.AuthException("Invalid or expired session"));
            return new AuthContext(actor, null);
        }
        throw new KeycloakVerifier.AuthException("Authentication required");
    }

    private void enforceCookieOrigin(HttpExchange ex, boolean requireOrigin) {
        enforceCookieOrigin(ex, origin, requireOrigin);
    }

    static void enforceCookieOrigin(HttpExchange ex, String allowedOrigin, boolean requireOrigin) {
        String secFetchSite = ex.getRequestHeaders().getFirst("Sec-Fetch-Site");
        String trimmedSecFetch = secFetchSite != null ? secFetchSite.trim() : "";
        if (!trimmedSecFetch.isEmpty()
                && !"same-origin".equalsIgnoreCase(trimmedSecFetch)
                && !"none".equalsIgnoreCase(trimmedSecFetch)) {
            throw new KeycloakVerifier.AuthException("Cross-site session mutation blocked");
        }
        String reqOrigin = ex.getRequestHeaders().getFirst("Origin");
        if (reqOrigin == null || reqOrigin.isBlank()) {
            if (requireOrigin) {
                throw new KeycloakVerifier.AuthException("Origin header required for cookie-authenticated write");
            }
            return;
        }
        String trimmed = reqOrigin.trim();
        String effectiveOrigin = effectiveCallbackOrigin(ex, allowedOrigin);
        boolean allowedIsLoopback = allowedOrigin == null || allowedOrigin.isBlank()
                || isLoopbackOrigin(allowedOrigin.trim());
        boolean exactMatch = trimmed.equals(allowedOrigin) || trimmed.equals(effectiveOrigin);
        boolean trustedLoopbackProxy = allowedIsLoopback
                && isLoopbackOrigin(trimmed)
                && "same-origin".equalsIgnoreCase(trimmedSecFetch);
        if (!exactMatch && !trustedLoopbackProxy) {
            throw new KeycloakVerifier.AuthException("Cross-origin session mutation blocked");
        }
    }

    private static boolean isLoopbackOrigin(String candidate) {
        return candidate.matches("^https?://(?:127\\.0\\.0\\.1|localhost|\\[::1\\])(?::[0-9]+)?$");
    }

    private static boolean isContainerMode() {
        return "true".equalsIgnoreCase(System.getenv().getOrDefault("BANK_CONTAINER_MODE", "false"));
    }

    static boolean isTrustedProxyPeer(HttpExchange ex) {
        InetAddress addr = ex.getRemoteAddress() != null ? ex.getRemoteAddress().getAddress() : null;
        if (addr == null) return false;
        return addr.isLoopbackAddress() || (isContainerMode() && addr.isSiteLocalAddress());
    }

    static String resolveClientIp(HttpExchange ex) {
        InetAddress addr = ex.getRemoteAddress() != null ? ex.getRemoteAddress().getAddress() : null;
        String peerIp = addr != null ? addr.getHostAddress() : "unknown";
        if (!isTrustedProxyPeer(ex)) {
            return peerIp;
        }
        List<String> xffList = ex.getRequestHeaders().get("X-Forwarded-For");
        if (xffList != null) {
            for (int i = xffList.size() - 1; i >= 0; i--) {
                String hdr = xffList.get(i);
                if (hdr == null || hdr.isBlank()) continue;
                String[] parts = hdr.split(",");
                for (int j = parts.length - 1; j >= 0; j--) {
                    String candidate = parts[j].trim();
                    if (IPV4_OR_V6_LITERAL.matcher(candidate).matches()) {
                        return candidate;
                    }
                }
            }
        }
        return peerIp;
    }

    private static boolean isLoopbackLiteral(String ip) {
        if (ip == null || ip.isBlank()) return false;
        return ip.startsWith("127.") || "::1".equals(ip) || "0:0:0:0:0:0:0:1".equals(ip);
    }

    static String effectiveCallbackOrigin(HttpExchange ex, String configuredOrigin) {
        if (isSecureRequest(ex, configuredOrigin) && isTrustedProxyPeer(ex)) {
            String xfh = ex.getRequestHeaders().getFirst("X-Forwarded-Host");
            if (xfh != null && LOOPBACK_HOST_PORT.matcher(xfh.trim()).matches()) {
                return "https://" + xfh.trim();
            }
            if (configuredOrigin != null && configuredOrigin.startsWith("https://")) {
                return configuredOrigin;
            }
        }
        return configuredOrigin;
    }

    static boolean isSecureRequest(HttpExchange ex, String publicOrigin) {
        if (publicOrigin != null && publicOrigin.startsWith("https://")) return true;
        String xfp = ex.getRequestHeaders().getFirst("X-Forwarded-Proto");
        if (xfp == null || !"https".equalsIgnoreCase(xfp.trim())) return false;
        return isTrustedProxyPeer(ex);
    }

    static String sessionCookieHeader(HttpExchange ex, String publicOrigin, String value, long maxAgeSeconds) {
        StringBuilder sb = new StringBuilder(SESSION_COOKIE).append('=').append(value == null ? "" : value)
                .append("; Path=/; HttpOnly; SameSite=Lax");
        if (maxAgeSeconds >= 0) {
            sb.append("; Max-Age=").append(maxAgeSeconds);
        }
        if (isSecureRequest(ex, publicOrigin)) {
            sb.append("; Secure");
        }
        return sb.toString();
    }

    static String oidcBindCookieHeader(HttpExchange ex, String publicOrigin, String value, long maxAgeSeconds) {
        StringBuilder sb = new StringBuilder(OIDC_BIND_COOKIE).append('=').append(value == null ? "" : value)
                .append("; Path=/auth/callback; Max-Age=").append(Math.max(0L, maxAgeSeconds))
                .append("; HttpOnly; SameSite=Lax");
        if (isSecureRequest(ex, publicOrigin)) {
            sb.append("; Secure");
        }
        return sb.toString();
    }

    static void applySecurityHeaders(Headers h, boolean isHtml) {
        h.set("X-Content-Type-Options", "nosniff");
        h.set("X-Frame-Options", "DENY");
        h.set("Referrer-Policy", "no-referrer");
        h.set("Permissions-Policy", "camera=(), microphone=(), geolocation=(), payment=()");
        if (isHtml) {
            h.set("Content-Security-Policy",
                    "default-src 'self'; base-uri 'self'; frame-ancestors 'none'; object-src 'none'; "
                            + "form-action 'self'; img-src 'self' data: blob:; style-src 'self' 'unsafe-inline'; "
                            + "script-src 'self'; connect-src 'self'");
        }
    }

    private static boolean isWriteMethod(String method) {
        return "POST".equals(method) || "PUT".equals(method) || "PATCH".equals(method) || "DELETE".equals(method);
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
        applySecurityHeaders(h, false);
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

    static String readCookie(Headers headers, String name) {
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

    static String sanitizeReturnTo(String raw) {
        if (raw == null || !raw.startsWith("/") || raw.startsWith("//")
                || raw.contains("\\") || raw.contains("\r") || raw.contains("\n")) {
            return "/";
        }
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
