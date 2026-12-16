package bank.bootstrap;

import bank.access.AccessDeniedException;
import bank.access.AccessService;
import bank.accounting.AccountingException;
import bank.accounting.Book;
import bank.contracts.*;
import bank.integration.CommandStore;
import bank.payments.day.PaymentContext;
import bank.payments.day.PaymentErrorCode;
import bank.payments.day.PaymentException;
import bank.payments.day.PaymentModels.*;
import bank.payments.day.PaymentService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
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
import java.util.ArrayList;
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
 * D2 loopback banking API server (OpenAPI v1.1.0), OIDC PKCE BFF session handler,
 * scoped SSE activity stream, and static host for the bilingual bank-day web client.
 */
public final class DayServer implements AutoCloseable {
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true);
    private static final SecureRandom RNG = new SecureRandom();
    private static final String SESSION_COOKIE = "bank_session";
    private static final int MAX_BODY_BYTES = 1_048_576;

    private static final Pattern P_PAYROLL_APPROVE = Pattern.compile("^/v1/payroll/([^/]+)/approvals$");
    private static final Pattern P_INSTRUCTION = Pattern.compile("^/v1/instructions/([^/]+)$");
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

    private final DataSource dataSource;
    private final AccessService access;
    private final PaymentService payments;
    private final ClockService clock;
    private final KeycloakVerifier keycloak;
    private final SessionStore sessions;
    private final CloseOrchestrator closer;
    private final ActivityStreamService activity;
    private final Path webRoot;
    private final HttpServer server;
    private final int port;
    private final String origin;
    private final Map<String, PendingOidc> oidcStates = new ConcurrentHashMap<>();
    private volatile boolean running = true;

    public DayServer(
            DataSource dataSource,
            String issuer,
            Path keyDir,
            Path webRoot,
            int requestedPort,
            boolean pauseAfterRoll,
            long sealDelayMs) throws Exception {
        this.dataSource = dataSource;
        this.access = new AccessService(dataSource::getConnection);
        this.payments = new PaymentService(dataSource, access);
        this.clock = new ClockService(dataSource);
        this.keycloak = new KeycloakVerifier(issuer);
        this.sessions = new SessionStore(dataSource);
        CloseSigner signer = CloseSigner.loadOrCreate(keyDir);
        this.closer = new CloseOrchestrator(dataSource, access, clock, signer, pauseAfterRoll, sealDelayMs);
        this.activity = new ActivityStreamService(dataSource, access, payments, clock);
        this.webRoot = webRoot != null ? webRoot.toAbsolutePath().normalize() : null;

        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", requestedPort), 128);
        this.port = server.getAddress().getPort();
        this.origin = "http://127.0.0.1:" + this.port;
        this.server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        this.server.createContext("/", this::dispatch);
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
                        .put("policy", "ORG-1");
                sendJson(ex, 200, h);
                return;
            }
            if (path.startsWith("/auth/")) {
                handleAuth(ex, method, path, correlationId);
                return;
            }
            if (path.startsWith("/v1/")) {
                handleApi(ex, method, path, correlationId);
                return;
            }
            handleStatic(ex, method, path);
        } catch (KeycloakVerifier.AuthException unauth) {
            System.err.println("AUTH_ERR " + path + ": " + unauth.getMessage());
            sendError(ex, 401, "UNAUTHENTICATED", correlationId, false, List.of());
        } catch (PaymentException pex) {
            ApiError err = pex.toApiError();
            sendJson(ex, pex.code().httpStatus(), err);
        } catch (AccessDeniedException dex) {
            int status = switch (dex.code()) {
                case UNAUTHENTICATED -> 401;
                case STALE_REVISION, DUPLICATE_APPROVAL -> 409;
                default -> 403;
            };
            sendError(ex, status, dex.code().name(), dex.correlationId(),
                    false, dex.safeField() != null ? List.of(dex.safeField()) : List.of());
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
            boolean retryable = status == 503;
            sendError(ex, status, code, correlationId, retryable, List.of());
        } catch (CommandStore.KeyReused kr) {
            sendError(ex, 409, "KEY_REUSED", correlationId, false, List.of("Idempotency-Key"));
        } catch (IllegalArgumentException | JsonProcessingException bad) {
            sendError(ex, 400, "INVALID_INPUT", correlationId, false, List.of());
        } catch (IllegalStateException conflict) {
            String code = "INTENT_CONFLICT".equals(conflict.getMessage()) ? "INTENT_CONFLICT" : "ILLEGAL_STATE";
            sendError(ex, 409, code, correlationId, false, List.of());
        } catch (SQLException sql) {
            String state = sql.getSQLState();
            if ("40001".equals(state) || "40P01".equals(state)) {
                sendError(ex, 503, "SERIALIZATION_FAILURE", correlationId, true, List.of());
            } else if (sql.getMessage() != null && sql.getMessage().contains("Unresolved cash count variance")) {
                sendError(ex, 409, "UNRESOLVED_CASH_VARIANCE", correlationId, false, List.of("businessDate"));
            } else {
                System.err.println("SQL_ERR " + path + " [" + state + "]: " + sql.getMessage());
                sendError(ex, 500, "INTERNAL_ERROR", correlationId, false, List.of());
            }
        } catch (Exception unexpected) {
            System.err.println("UNEXPECTED_ERR " + path + ": " + unexpected.getClass().getSimpleName() + ": " + unexpected.getMessage());
            sendError(ex, 500, "INTERNAL_ERROR", correlationId, false, List.of());
        } finally {
            ex.close();
        }
    }

    // ---- OIDC BFF Auth Endpoints ----

    private void handleAuth(HttpExchange ex, String method, String path, UUID correlationId) throws Exception {
        Map<String, String> query = parseQuery(ex.getRequestURI().getRawQuery());
        if ("/auth/login".equals(path) && "GET".equals(method)) {
            String client = query.getOrDefault("client", "bank-web");
            if (!InstitutionalServer.OIDC_LOGIN_CLIENTS.contains(client)) {
                sendError(ex, 400, "INVALID_OIDC_CLIENT", correlationId, false, List.of());
                return;
            }
            Instant now = Instant.now();
            oidcStates.entrySet().removeIf(e -> e.getValue().expiresAt().isBefore(now));
            String clientIp = InstitutionalServer.resolveClientIp(ex);
            long ipPendingCount = oidcStates.values().stream()
                    .filter(p -> clientIp.equals(p.clientIp()))
                    .count();
            if (oidcStates.size() >= InstitutionalServer.MAX_OIDC_STATES
                    || ipPendingCount >= InstitutionalServer.MAX_OIDC_STATES_PER_IP) {
                ex.getResponseHeaders().set("Retry-After", "60");
                sendError(ex, 429, "TOO_MANY_REQUESTS", correlationId, true, List.of());
                return;
            }
            String lang = "ar".equals(query.get("lang")) ? "ar" : "en";
            String returnTo = InstitutionalServer.sanitizeReturnTo(query.getOrDefault("returnTo", "/?lang=" + lang));
            String callbackUri = InstitutionalServer.effectiveCallbackOrigin(ex, origin) + "/auth/callback";
            String state = randomUrlToken(24);
            String verifier = randomUrlToken(32);
            String challenge = base64UrlSha256(verifier);
            String browserNonce = randomUrlToken(24);
            String authUrl = keycloak.buildAuthorizeUrl(client, callbackUri, state, challenge, lang);
            oidcStates.put(state, new PendingOidc(
                    verifier, client, returnTo, callbackUri, base64UrlSha256(browserNonce), clientIp, now.plusSeconds(300)));
            ex.getResponseHeaders().add("Set-Cookie",
                    InstitutionalServer.oidcBindCookieHeader(ex, origin, browserNonce, 300));
            ex.getResponseHeaders().set("Location", authUrl);
            ex.getResponseHeaders().set("Cache-Control", "no-store");
            InstitutionalServer.applySecurityHeaders(ex.getResponseHeaders(), false);
            ex.sendResponseHeaders(302, -1);
            return;
        }
        if ("/auth/callback".equals(path) && "GET".equals(method)) {
            String state = query.get("state");
            String code = query.get("code");
            String browserNonce = readCookie(ex.getRequestHeaders(), InstitutionalServer.OIDC_BIND_COOKIE);
            PendingOidc pending = state != null ? oidcStates.get(state) : null;
            Instant now = Instant.now();
            boolean validNonce = pending != null && browserNonce != null && !browserNonce.isBlank()
                    && MessageDigest.isEqual(
                            base64UrlSha256(browserNonce).getBytes(StandardCharsets.UTF_8),
                            pending.browserNonceHash().getBytes(StandardCharsets.UTF_8));
            if (pending == null || pending.expiresAt().isBefore(now)) {
                if (pending != null) oidcStates.remove(state, pending);
                ex.getResponseHeaders().add("Set-Cookie",
                        InstitutionalServer.oidcBindCookieHeader(ex, origin, "", 0));
                sendError(ex, 400, "INVALID_OIDC_STATE", correlationId, false, List.of());
                return;
            }
            if (!validNonce || code == null || code.isBlank() || !oidcStates.remove(state, pending)) {
                if (validNonce) {
                    ex.getResponseHeaders().add("Set-Cookie",
                            InstitutionalServer.oidcBindCookieHeader(ex, origin, "", 0));
                }
                sendError(ex, 400, "INVALID_OIDC_STATE", correlationId, false, List.of());
                return;
            }
            ex.getResponseHeaders().add("Set-Cookie",
                    InstitutionalServer.oidcBindCookieHeader(ex, origin, "", 0));
            KeycloakVerifier.VerifiedToken verified = keycloak.exchangeAuthorizationCode(
                    pending.clientId(), code, pending.callbackUri(), pending.verifier());
            SessionStore.AuthenticatedActor actor = sessions.resolveSubject(verified.subject(), verified.clientId());
            String sessionToken = sessions.createSession(actor, verified.expiresAt());
            ex.getResponseHeaders().add("Set-Cookie", InstitutionalServer.sessionCookieHeader(ex, origin, sessionToken, -1));
            ex.getResponseHeaders().set("Location", pending.returnTo());
            ex.getResponseHeaders().set("Cache-Control", "no-store");
            InstitutionalServer.applySecurityHeaders(ex.getResponseHeaders(), false);
            ex.sendResponseHeaders(302, -1);
            return;
        }
        if ("/auth/logout".equals(path) && "POST".equals(method)) {
            InstitutionalServer.enforceCookieOrigin(ex, origin, true);
            String raw = readCookie(ex.getRequestHeaders(), SESSION_COOKIE);
            if (raw != null) sessions.deleteSession(raw);
            ex.getResponseHeaders().add("Set-Cookie", InstitutionalServer.sessionCookieHeader(ex, origin, "", 0));
            ex.getResponseHeaders().set("Cache-Control", "no-store");
            InstitutionalServer.applySecurityHeaders(ex.getResponseHeaders(), false);
            ex.sendResponseHeaders(204, -1);
            return;
        }
        if ("/auth/me".equals(path) && "GET".equals(method)) {
            SessionStore.AuthenticatedActor actor = authenticate(ex, false).actor();
            sendJson(ex, 200, buildActorWorkspaceContext(actor, correlationId));
            return;
        }
        sendError(ex, 404, "NOT_FOUND", correlationId, false, List.of());
    }

    // ---- OpenAPI v1.1.0 Business Routes ----

    private void handleApi(HttpExchange ex, String method, String path, UUID correlationId) throws Exception {
        boolean isWrite = "POST".equals(method) || "PUT".equals(method) || "PATCH".equals(method) || "DELETE".equals(method);
        AuthContext auth = authenticate(ex, isWrite);
        SessionStore.AuthenticatedActor actor = auth.actor();
        ClockService.RunClock now = clock.current(actor.runId());

        if ("/v1/activity".equals(path) && "GET".equals(method)) {
            handleActivitySse(ex, actor, auth.bearerExpiresAt(), correlationId);
            return;
        }
        if ("/v1/payroll".equals(path) && "POST".equals(method)) {
            String key = requireIdempotencyKey(ex);
            PayrollRequest req = readJson(ex, PayrollRequest.class);
            PayrollResponse resp = payments.submitPayroll(paymentCtx(actor, now, key, correlationId), req);
            sendJson(ex, 201, resp);
            return;
        }
        if ("/v1/transfers".equals(path) && "POST".equals(method)) {
            String key = requireIdempotencyKey(ex);
            TransferRequest req = readJson(ex, TransferRequest.class);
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
            int afterSeq = q.containsKey("cursor") && !q.get("cursor").isBlank()
                    ? Integer.parseInt(q.get("cursor")) : 0;
            Integer upperBound = q.containsKey("upperBound") && !q.get("upperBound").isBlank()
                    ? Integer.valueOf(q.get("upperBound")) : null;
            int limit = q.containsKey("limit") && !q.get("limit").isBlank()
                    ? Integer.parseInt(q.get("limit")) : 100;
            Statement st = payments.getAccountEntries(
                    readCtx(actor, now, correlationId), ref, afterSeq, upperBound, limit);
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
            CashOperationResult res = payments.depositCash(paymentCtx(actor, now, key, correlationId),
                    new CashDepositRequest(req.clientInstructionId(), id, req.accountReference(), req.amount()));
            sendJson(ex, 201, toTillReceipt(res));
            return;
        }
        if ((m = P_TILL_WITHDRAWALS.matcher(path)).matches() && "POST".equals(method)) {
            String key = requireIdempotencyKey(ex);
            UUID id = UUID.fromString(m.group(1));
            TillMovement req = readJson(ex, TillMovement.class);
            CashOperationResult res = payments.withdrawCash(paymentCtx(actor, now, key, correlationId),
                    new CashWithdrawalRequest(req.clientInstructionId(), id, req.accountReference(), req.amount()));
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
                sendError(ex, 404, "SNAPSHOT_NOT_READY", correlationId, true, List.of());
                return;
            }
            sendJson(ex, 200, snap.get());
            return;
        }
        sendError(ex, 404, "NOT_FOUND", correlationId, false, List.of());
    }

    private void handleActivitySse(
            HttpExchange ex, SessionStore.AuthenticatedActor actor, Instant bearerExpiresAt, UUID correlationId)
            throws Exception {
        Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery());
        String lastId = ex.getRequestHeaders().getFirst("Last-Event-ID");
        if (lastId == null || lastId.isBlank()) {
            lastId = q.get("cursor");
        }
        long cursor = 0L;
        if (lastId != null && !lastId.isBlank()) {
            cursor = Long.parseLong(lastId);
        }
        boolean once = "true".equals(q.get("once"));
        boolean simulateGap = "true".equals(q.get("simulateGap"));

        Headers h = ex.getResponseHeaders();
        h.set("Content-Type", "text/event-stream; charset=utf-8");
        h.set("Cache-Control", "no-store");
        InstitutionalServer.applySecurityHeaders(h, false);
        ex.sendResponseHeaders(200, 0);

        String cookie = bearerExpiresAt == null ? readCookie(ex.getRequestHeaders(), SESSION_COOKIE) : null;
        OutputStream os = ex.getResponseBody();
        try {
            if (simulateGap) {
                String frame = "event: gap\ndata: {\"reason\":\"CURSOR_GAP\",\"resyncRequired\":true,\"simulationId\":\""
                        + actor.runId() + "\"}\n\n";
                os.write(frame.getBytes(StandardCharsets.UTF_8));
                os.flush();
                if (once) return;
            }

            long lastKeepalive = System.currentTimeMillis();
            long lastAuthRecheck = System.currentTimeMillis();
            while (running) {
                if (System.currentTimeMillis() - lastAuthRecheck >= 5000) {
                    if (bearerExpiresAt != null && !Instant.now().isBefore(bearerExpiresAt)) {
                        return;
                    }
                    if (cookie != null) {
                        try {
                            if (sessions.findSession(cookie).isEmpty()) return;
                        } catch (SQLException ignored) {
                            return;
                        }
                    }
                    lastAuthRecheck = System.currentTimeMillis();
                }
                List<ActivityStreamService.ScopedEvent> batch = activity.pollAuthorized(actor, cursor, 50, correlationId);
                for (ActivityStreamService.ScopedEvent ev : batch) {
                    cursor = Math.max(cursor, ev.cursor());
                    String frame = "id: " + ev.cursor() + "\n"
                            + "event: " + ev.eventType() + "\n"
                            + "data: " + ev.payloadJson() + "\n\n";
                    os.write(frame.getBytes(StandardCharsets.UTF_8));
                    os.flush();
                }
                if (once) {
                    return;
                }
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
        } catch (IOException clientDisconnected) {
            // Normal SSE client disconnect.
        }
    }

    /** Build safe, strictly authorized workspace metadata for the authenticated principal's UI shell. */
    private ObjectNode buildActorWorkspaceContext(
            SessionStore.AuthenticatedActor actor, UUID correlationId) throws SQLException {
        ObjectNode root = MAPPER.createObjectNode();
        ClockService.RunClock now = clock.current(actor.runId());
        root.put("simulationId", actor.runId().toString());
        root.put("actorId", actor.actorId().toString());
        root.put("alias", actor.alias());
        root.put("policy", actor.policy());
        root.put("businessDate", now.businessDate().toString());
        root.put("clockInstant", now.currentInstant().toString());
        root.put("simulation", true);

        PaymentContext rctx = readCtx(actor, now, correlationId);
        ArrayNode roles = root.putArray("roles");
        ArrayNode accounts = root.putArray("accounts");
        ArrayNode tills = root.putArray("tills");
        ArrayNode instructions = root.putArray("instructions");
        ArrayNode cashCounts = root.putArray("cashCounts");
        ArrayNode periods = root.putArray("periods");

        try (Connection conn = dataSource.getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT DISTINCT role FROM organization.role_grant
                    WHERE run = ? AND person = ? AND revoked IS NULL AND effect = 'ALLOW'
                    ORDER BY role
                    """)) {
                ps.setObject(1, actor.runId());
                ps.setObject(2, actor.personId());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) roles.add(rs.getString(1));
                }
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id, reference, book FROM accounts.account WHERE run = ? ORDER BY reference")) {
                ps.setObject(1, actor.runId());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String ref = rs.getString(2);
                        try {
                            Position pos = payments.getAccountPosition(rctx, ref);
                            ObjectNode a = accounts.addObject();
                            a.put("id", rs.getObject(1).toString());
                            a.put("reference", ref);
                            a.put("book", rs.getString(3));
                            a.set("position", MAPPER.valueToTree(pos));
                        } catch (PaymentException | AccessDeniedException ignored) {}
                    }
                }
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id FROM payments.cash_unit WHERE run = ? ORDER BY code")) {
                ps.setObject(1, actor.runId());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        UUID tid = (UUID) rs.getObject(1);
                        try {
                            CashUnitView unit = payments.getCashUnit(rctx, tid);
                            tills.add(MAPPER.valueToTree(toTillStatus(unit)));
                        } catch (PaymentException | AccessDeniedException ignored) {}
                    }
                }
            }
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT id FROM payments.instruction
                    WHERE run = ? AND kind = 'PAYROLL'
                    ORDER BY created_at DESC LIMIT 20
                    """)) {
                ps.setObject(1, actor.runId());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        UUID iid = (UUID) rs.getObject(1);
                        try {
                            InstructionDetail d = payments.getInstructionDetail(rctx, iid);
                            ObjectNode node = instructions.addObject();
                            node.put("instructionId", d.instructionId().toString());
                            node.put("clientInstructionId", d.clientInstructionId());
                            node.put("state", d.state().name());
                            node.put("revision", d.currentRevision());
                            node.put("totalPiastres", Long.toString(d.totalPiastres()));
                            node.set("actions", MAPPER.valueToTree(d.allowedActions()));
                            node.set("references", MAPPER.valueToTree(d.references()));
                            ArrayNode itemsNode = node.putArray("items");
                            for (PayrollItemView it : d.payrollItems()) {
                                ObjectNode in = itemsNode.addObject();
                                in.put("itemId", it.itemKey());
                                in.put("creditAccountId", it.destinationAccountReference());
                                in.put("amountPiastres", Long.toString(it.amountPiastres()));
                                in.put("state", it.state());
                                if (it.journalId() != null) in.put("journalId", it.journalId().toString());
                            }
                        } catch (PaymentException | AccessDeniedException ignored) {}
                    }
                }
            }
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT id, unit, business_date, attempt, expected, counted, variance, status
                    FROM payments.cash_count
                    WHERE run = ?
                    ORDER BY business_date DESC, attempt DESC LIMIT 20
                    """)) {
                ps.setObject(1, actor.runId());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        UUID unitId = (UUID) rs.getObject(2);
                        try {
                            payments.getCashUnit(rctx, unitId);
                            ObjectNode c = cashCounts.addObject();
                            c.put("cashCountId", rs.getObject(1).toString());
                            c.put("cashUnitId", unitId.toString());
                            c.put("businessDate", rs.getDate(3).toLocalDate().toString());
                            c.put("attempt", rs.getInt(4));
                            c.put("expectedPiastres", Long.toString(rs.getLong(5)));
                            c.put("countedPiastres", Long.toString(rs.getLong(6)));
                            c.put("variancePiastres", Long.toString(rs.getLong(7)));
                            c.put("status", rs.getString(8));
                        } catch (PaymentException | AccessDeniedException ignored) {}
                    }
                }
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id FROM ledger.period WHERE run = ? ORDER BY business_date ASC")) {
                ps.setObject(1, actor.runId());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        UUID pid = (UUID) rs.getObject(1);
                        try {
                            CloseStatus st = closer.getPeriodStatus(actor, pid, correlationId);
                            periods.add(MAPPER.valueToTree(st));
                        } catch (AccessDeniedException | AccountingException ignored) {}
                    }
                }
            }
        }
        return root;
    }

    // ---- Static Asset Hosting ----

    private void handleStatic(HttpExchange ex, String method, String path) throws IOException {
        if (!"GET".equals(method) && !"HEAD".equals(method)) {
            ex.sendResponseHeaders(405, -1);
            return;
        }
        if (webRoot == null || !Files.isDirectory(webRoot)) {
            byte[] msg = "D2 API server running (no static web bundle configured)".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
            ex.sendResponseHeaders(200, msg.length);
            if ("GET".equals(method)) ex.getResponseBody().write(msg);
            return;
        }
        String rel = path.equals("/") ? "index.html" : path.replaceFirst("^/+", "");
        Path target = webRoot.resolve(rel).normalize();
        if (!target.startsWith(webRoot) || !Files.isRegularFile(target)) {
            target = webRoot.resolve("index.html");
        }
        if (!Files.isRegularFile(target)) {
            ex.sendResponseHeaders(404, -1);
            return;
        }
        byte[] bytes = Files.readAllBytes(target);
        String ct = contentType(target.getFileName().toString());
        ex.getResponseHeaders().set("Content-Type", ct);
        InstitutionalServer.applySecurityHeaders(ex.getResponseHeaders(), ct.startsWith("text/html"));
        ex.sendResponseHeaders(200, bytes.length);
        if ("GET".equals(method)) ex.getResponseBody().write(bytes);
    }

    // ---- Auth, Parsing, Mapping Helpers ----

    private AuthContext authenticate(HttpExchange ex, boolean isWrite) throws SQLException {
        String authHeader = ex.getRequestHeaders().getFirst("Authorization");
        if (authHeader != null && authHeader.startsWith("Bearer ")) {
            String token = authHeader.substring("Bearer ".length()).trim();
            KeycloakVerifier.VerifiedToken verified = keycloak.verifyAccessToken(token);
            return new AuthContext(sessions.resolveSubject(verified.subject(), verified.clientId()), verified.expiresAt());
        }
        String cookie = readCookie(ex.getRequestHeaders(), SESSION_COOKIE);
        if (cookie != null) {
            if (isWrite) InstitutionalServer.enforceCookieOrigin(ex, origin, true);
            SessionStore.AuthenticatedActor actor = sessions.findSession(cookie)
                    .orElseThrow(() -> new KeycloakVerifier.AuthException("Invalid or expired session"));
            return new AuthContext(actor, null);
        }
        throw new KeycloakVerifier.AuthException("Authentication required");
    }

    private String resolveAccountReference(UUID runId, String refOrUuid) throws SQLException {
        try {
            UUID acctId = UUID.fromString(refOrUuid);
            try (Connection conn = dataSource.getConnection();
                 PreparedStatement ps = conn.prepareStatement(
                         "SELECT reference FROM accounts.account WHERE run = ? AND id = ?")) {
                ps.setObject(1, runId);
                ps.setObject(2, acctId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return rs.getString(1);
                }
            }
        } catch (IllegalArgumentException notUuid) {
            // Treat as account reference directly.
        }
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

    private static String requireIdempotencyKey(HttpExchange ex) {
        String key = ex.getRequestHeaders().getFirst("Idempotency-Key");
        if (key == null || !key.matches("^[a-zA-Z0-9._:-]{1,128}$")) {
            throw new IllegalArgumentException("Missing or invalid Idempotency-Key");
        }
        return key;
    }

    private static <T> T readJson(HttpExchange ex, Class<T> type) throws IOException {
        try (InputStream in = ex.getRequestBody()) {
            byte[] buf = in.readNBytes(MAX_BODY_BYTES + 1);
            if (buf.length > MAX_BODY_BYTES) throw new IllegalArgumentException("Payload too large");
            return MAPPER.readValue(buf, type);
        }
    }

    private static void sendJson(HttpExchange ex, int status, Object body) throws IOException {
        byte[] bytes = MAPPER.writeValueAsBytes(body);
        Headers h = ex.getResponseHeaders();
        h.set("Content-Type", "application/json; charset=utf-8");
        h.set("Cache-Control", "no-store");
        InstitutionalServer.applySecurityHeaders(h, false);
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
    }

    private static void sendError(
            HttpExchange ex, int status, String code, UUID correlationId, boolean retryable, List<String> fields)
            throws IOException {
        sendJson(ex, status, new ApiError(code, correlationId.toString(), retryable, fields));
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

    private static Map<String, String> parseQuery(String raw) {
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

    private static String urlDecode(String s) {
        return URLDecoder.decode(s, StandardCharsets.UTF_8);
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
        String webDirEnv = System.getenv("BANK_WEB_DIR");
        Path webDir = (webDirEnv != null && !webDirEnv.isBlank()) ? Path.of(webDirEnv) : null;
        int port = Integer.parseInt(System.getenv().getOrDefault("BANK_HTTP_PORT", "0"));
        boolean pauseAfterRoll = "true".equalsIgnoreCase(System.getenv("BANK_CLOSE_PAUSE_AFTER_ROLL"));
        long sealDelayMs = Long.parseLong(System.getenv().getOrDefault("BANK_CLOSE_SEAL_DELAY_MS", "0"));

        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setURL(dbUrl);
        ds.setUser(dbUser);
        ds.setPassword(dbPassword);

        DayServer server = new DayServer(ds, issuer, keyDir, webDir, port, pauseAfterRoll, sealDelayMs);
        Runtime.getRuntime().addShutdownHook(new Thread(server::close));
        server.start();
        String portFile = System.getenv("BANK_PORT_FILE");
        if (portFile != null && !portFile.isBlank()) {
            Files.writeString(Path.of(portFile), Integer.toString(server.port()) + "\n", StandardCharsets.UTF_8);
        }
        System.out.println("BANK_DAY_SERVER_READY " + server.origin());
        System.out.flush();
        Thread.sleep(Long.MAX_VALUE);
    }

    private static String requireEnv(String name) {
        String val = System.getenv(name);
        if (val == null || val.isBlank()) throw new IllegalStateException("Missing env " + name);
        return val;
    }
}
