package bank.bootstrap;

import bank.access.AccessDeniedException;
import bank.access.AccessService;
import bank.accounting.AccountingException;
import bank.accounting.Book;
import bank.accounts.AccountException;
import bank.contracts.*;
import bank.integration.CommandStore;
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
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
    private final AccessService access;
    private final PaymentService payments;
    private final ClockService clock;
    private final KeycloakVerifier keycloak;
    private final SessionStore sessions;
    private final CloseOrchestrator closer;
    private final ActivityStreamService activity;
    private final InstitutionalOpsHandler opsHandler;
    private final Map<String, Path> staticMounts;
    private final HttpServer server;
    private final int port;
    private final String origin;
    private final Map<String, PendingOidc> oidcStates = new ConcurrentHashMap<>();
    private final Map<String, JsonNode> usersConfig;
    private volatile boolean running = true;

    public InstitutionalServer(
            DataSource dataSource,
            String issuer,
            Path keyDir,
            Map<String, Path> staticMounts,
            Path usersFile,
            Path seedFile,
            int requestedPort) throws Exception {
        assertSimulatedOnlyEnvironment();
        this.dataSource = dataSource;
        this.access = new AccessService(dataSource::getConnection);
        this.payments = new PaymentService(dataSource, access);
        this.clock = new ClockService(dataSource);
        this.keycloak = new KeycloakVerifier(issuer);
        this.sessions = new SessionStore(dataSource);
        CloseSigner signer = CloseSigner.loadOrCreate(keyDir);
        this.closer = new CloseOrchestrator(dataSource, access, clock, signer, false, 0L);
        this.activity = new ActivityStreamService(dataSource, access, payments, clock);
        this.staticMounts = staticMounts != null ? Map.copyOf(staticMounts) : Map.of();
        this.usersConfig = loadUsersConfig(usersFile);
        this.opsHandler = new InstitutionalOpsHandler(dataSource, access, payments, clock, closer, seedFile);

        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", requestedPort), 256);
        this.port = server.getAddress().getPort();
        this.origin = "http://127.0.0.1:" + this.port;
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
        closer.resumePendingJobs();
        server.start();
    }

    public int port() { return port; }
    public String origin() { return origin; }

    @Override
    public void close() {
        running = false;
        server.stop(1);
        closer.close();
    }

    private void dispatch(HttpExchange ex) throws IOException {
        UUID correlationId = UUID.randomUUID();
        String method = ex.getRequestMethod();
        String path = ex.getRequestURI().getRawPath();
        try {
            if ("/health".equals(path) && "GET".equals(method)) {
                ObjectNode h = MAPPER.createObjectNode()
                        .put("status", "ok")
                        .put("simulation", true)
                        .put("policy", "ORG-1")
                        .put("mode", "institutional-i2");
                sendJson(ex, 200, h);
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
                    opsHandler.handleRoute(ex, actor, method, normalized, correlationId);
                    return;
                }
                path = normalized;
            }
            if (path.startsWith("/v1/")) {
                SessionStore.AuthenticatedActor actor = authenticate(ex, isWriteMethod(method));
                if (opsHandler.canHandle(path)) {
                    opsHandler.handleRoute(ex, actor, method, path, correlationId);
                    return;
                }
                handleCoreApi(ex, actor, method, path, correlationId);
                return;
            }
            handleStatic(ex, method, path);
        } catch (KeycloakVerifier.AuthException unauth) {
            sendBilingualError(ex, 401, "UNAUTHENTICATED", correlationId,
                    "Authentication required: " + unauth.getMessage(),
                    "مطلوب تسجيل الدخول للوصول إلى الخادم المؤسسي.");
        } catch (PaymentException pex) {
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
            ex.close();
        }
    }

    private void handleBffLogin(HttpExchange ex, UUID correlationId) throws Exception {
        enforceCookieOrigin(ex);
        JsonNode body = readJsonTree(ex);
        String rawAlias = body.path("actorId").asText(body.path("persona").asText(""));
        String personaKey = mapPersonaAlias(rawAlias);
        JsonNode creds = usersConfig.get(personaKey);
        if (creds == null) {
            sendBilingualError(ex, 401, "UNKNOWN_PERSONA", correlationId,
                    "Unknown simulation persona: " + rawAlias,
                    "هوية المحاكاة غير معروفة.");
            return;
        }
        String username = creds.path("username").asText("");
        String password = creds.path("password").asText("");
        KeycloakVerifier.VerifiedToken verified = keycloak.exchangePasswordGrant("bank-web", username, password);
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
            String client = query.getOrDefault("client", "bank-web");
            String lang = "ar".equals(query.get("lang")) ? "ar" : "en";
            String returnTo = sanitizeReturnTo(query.getOrDefault("returnTo", "/?lang=" + lang));
            String state = randomUrlToken(24);
            String verifier = randomUrlToken(32);
            String challenge = base64UrlSha256(verifier);
            oidcStates.put(state, new PendingOidc(verifier, client, returnTo, Instant.now().plusSeconds(300)));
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

        OutputStream os = ex.getResponseBody();
        try {
            long lastKeepalive = System.currentTimeMillis();
            while (running) {
                List<ActivityStreamService.ScopedEvent> batch = activity.pollAuthorized(actor, cursor, 50, correlationId);
                for (ActivityStreamService.ScopedEvent ev : batch) {
                    cursor = Math.max(cursor, ev.cursor());
                    String frame = "id: " + ev.cursor() + "\nevent: " + ev.eventType()
                            + "\ndata: " + ev.payloadJson() + "\n\n";
                    os.write(frame.getBytes(StandardCharsets.UTF_8));
                    os.flush();
                }
                if (once) return;
                long nowMs = System.currentTimeMillis();
                if (nowMs - lastKeepalive >= 5000) {
                    os.write(": keepalive\n\n".getBytes(StandardCharsets.UTF_8));
                    os.flush();
                    lastKeepalive = nowMs;
                }
                try {
                    Thread.sleep(200);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        } catch (IOException ignored) {}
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
        byte[] msg = "Qantara Institutional I2 Server (SIMULATION)".getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        ex.sendResponseHeaders(200, msg.length);
        if ("GET".equals(method)) ex.getResponseBody().write(msg);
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
        String dbUrl = requireEnv("BANK_DB_URL");
        String dbUser = requireEnv("BANK_DB_USER");
        String dbPassword = requireEnv("BANK_DB_PASSWORD");
        String issuer = requireEnv("BANK_ISSUER");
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

        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setURL(dbUrl);
        ds.setUser(dbUser);
        ds.setPassword(dbPassword);

        InstitutionalServer server = new InstitutionalServer(ds, issuer, keyDir, mounts, usersFile, seedFile, port);
        Runtime.getRuntime().addShutdownHook(new Thread(server::close));
        server.start();
        String portFile = System.getenv("BANK_PORT_FILE");
        if (portFile != null && !portFile.isBlank()) {
            Files.writeString(Path.of(portFile), server.port() + "\n", StandardCharsets.UTF_8);
        }
        System.out.println("BANK_INSTITUTIONAL_SERVER_READY " + server.origin());
        System.out.flush();
        Thread.sleep(Long.MAX_VALUE);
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
