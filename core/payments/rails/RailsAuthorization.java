package bank.payments.rails;

import bank.access.AccessDecision;
import bank.access.AccessDenialCode;
import bank.access.AccessDeniedException;
import bank.access.AccessPolicy;
import bank.access.AccessRequest;
import bank.access.AccessService;
import bank.access.GrantBudget;
import bank.access.ScopedPrincipal;
import bank.accounting.Book;
import bank.payments.rails.RailsModels.RailsContext;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Authorization, account lookup, EG01 simulated-adapter guard, and EG07 closed-account secrecy helper
 * for P1 payment rails. Delegates all authority decisions to F3 AccessService.
 */
final class RailsAuthorization {

    static final ZoneId CAIRO_ZONE = ZoneId.of("Africa/Cairo");

    // Canonical P1 action names (aligned with AccessPolicy privileged-role restrictions).
    static final String ACTION_ISSUE_CARD = "ISSUE_CARD_PAYMENT_INSTRUMENT";
    static final String ACTION_MANAGE_CARD = "MANAGE_CARD_PAYMENT";
    static final String ACTION_AUTHORIZE_CARD = "AUTHORIZE_CARD_HOLD";
    static final String ACTION_CAPTURE_CARD = "CAPTURE_CARD_HOLD";
    static final String ACTION_RELEASE_CARD = "RELEASE_CARD_HOLD";
    static final String ACTION_SETTLE_CARD = "SETTLE_CARD_PAYMENT";
    static final String ACTION_REVERSE_CARD = "APPROVE_CARD_REVERSAL";
    static final String ACTION_REFUND_CARD = "APPROVE_CARD_REFUND";

    static final String ACTION_LOAD_ATM = "OPERATE_ATM_CASH";
    static final String ACTION_VIEW_ACCOUNT = "VIEW_ACCOUNT";
    static final String ACTION_RESERVE_ATM = "RESERVE_ATM_CASH";
    static final String ACTION_DISPENSE_ATM = "DISPENSE_ATM_CASH";
    static final String ACTION_RESOLVE_ATM = "RESOLVE_ATM_CASH";

    static final String ACTION_CONFIGURE_RAIL = "CONFIGURE_PAYMENT_RAIL";
    static final String ACTION_SUBMIT_EXTERNAL = "SUBMIT_EXTERNAL_PAYMENT";
    static final String ACTION_SETTLE_PEER = "SETTLE_PAYMENT";
    static final String ACTION_ACCEPT_INCOMING = "SUBMIT_INCOMING_PAYMENT";
    static final String ACTION_REJECT_INCOMING = "APPROVE_PAYMENT_REVERSAL";
    static final String ACTION_SUBMIT_RETURN = "SUBMIT_PAYMENT_RETURN";
    static final String ACTION_RECONCILE_PEER = "RECONCILE_PEER_PAYMENT";

    static final String ACTION_CREATE_SCHEDULE = "SUBMIT_SCHEDULED_PAYMENT";
    static final String ACTION_EXECUTE_SCHEDULE = "EXECUTE_SCHEDULED_PAYMENT";
    static final String ACTION_CANCEL_SCHEDULE = "CANCEL_SCHEDULED_PAYMENT";

    static final String PURPOSE_CARD_OPS = "PAYMENT_OPERATIONS";
    static final String PURPOSE_ATM_CASH = "BRANCH_CASH_OPERATIONS";
    static final String PURPOSE_PAYMENT_OPS = "PAYMENT_OPERATIONS";
    static final String PURPOSE_CUSTOMER_PAYMENTS = "CUSTOMER_PAYMENTS";
    static final String PURPOSE_ACCOUNT_READ = "ACCOUNT_READ";
    static final String PURPOSE_EXCEPTIONAL_DISCLOSURE = "EXCEPTIONAL_DISCLOSURE";

    record AccountInfo(
            UUID id,
            UUID branchId,
            String reference,
            String status,
            Book book,
            String currency,
            LocalDate opened,
            LocalDate closed) {
        boolean isActive() {
            return "ACTIVE".equals(status) && closed == null;
        }

        boolean isClosed() {
            return "CLOSED".equals(status) || closed != null;
        }
    }

    record OwnerInfo(UUID partyId, String partyKind) {}

    private final AccessService accessService;

    RailsAuthorization(AccessService accessService) {
        this.accessService = accessService;
    }

    AccessService accessService() {
        return accessService;
    }

    static bank.access.Book toAccessBook(Book book) {
        return book == null ? null : bank.access.Book.valueOf(book.name());
    }

    static String sha256Hex(String input) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static void requireSimulatedAdapter(String adapter, UUID correlationId) {
        if (adapter == null || !adapter.matches("^SIM-[A-Z0-9_-]{2,40}$")) {
            throw new RailsException(
                    RailsErrorCode.INVALID_ADAPTER,
                    correlationId,
                    "adapter",
                    "Only simulated SIM-* payment adapters are permitted (EG01)");
        }
    }

    AccessDecision requireGrant(
            Connection conn,
            RailsContext ctx,
            String action,
            String purpose,
            String resourceType,
            UUID resourceId,
            UUID branchId,
            Book book,
            Long amountPiastres) throws SQLException {
        AccessRequest req = AccessRequest.of(
                ctx.runId(),
                ctx.actorId(),
                action,
                purpose,
                ctx.policy(),
                resourceType,
                resourceId,
                branchId,
                toAccessBook(book),
                amountPiastres,
                ctx.asOf(),
                ctx.correlationId(),
                false);
        return accessService.requireCommandAuthority(conn, req);
    }

    /**
     * Atomically reserves any F3 daily_cap on the matched role grant (or ancestor delegation chain)
     * in controls.limit_bucket FOR UPDATE using the Africa/Cairo business day window.
     * Call ONLY when committing a NEW economic effect (never on idempotent replay).
     */
    void reserveDailyCapIfPresent(
            Connection conn,
            RailsContext ctx,
            AccessDecision decision,
            String action,
            String purpose,
            long amountPiastres) throws SQLException {
        if (amountPiastres <= 0) {
            return;
        }
        if (decision == null || decision.grantId() == null || decision.personId() == null) {
            throw new RailsException(RailsErrorCode.FORBIDDEN, ctx.correlationId(), "grant",
                    "Missing authority for daily cap reservation");
        }
        Instant windowStart = ctx.asOf().atZone(CAIRO_ZONE).toLocalDate().atStartOfDay(CAIRO_ZONE).toInstant();
        for (var budget : GrantBudget.limits(conn, ctx.runId(), decision.grantId(), decision.personId())) {
            reserveGrantBucket(conn, ctx, decision, action, purpose, amountPiastres, windowStart,
                    budget.scope(), budget.cap());
        }
    }

    private void reserveGrantBucket(
            Connection conn,
            RailsContext ctx,
            AccessDecision decision,
            String action,
            String purpose,
            long amountPiastres,
            Instant windowStart,
            String scope,
            long effectiveCap) throws SQLException {
        String rule = "GRANT_DAILY_CAP:" + action;
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO controls.limit_bucket (run, id, scope, rule, window_start, cap, consumed)
                VALUES (?, ?, ?, ?, ?, ?, 0)
                ON CONFLICT (run, scope, rule, window_start) DO NOTHING
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, UUID.randomUUID());
            ps.setString(3, scope);
            ps.setString(4, rule);
            ps.setTimestamp(5, Timestamp.from(windowStart));
            ps.setLong(6, effectiveCap);
            ps.executeUpdate();
        }
        UUID bucketId;
        long bucketCap;
        long consumed;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, cap, consumed
                FROM controls.limit_bucket
                WHERE run = ? AND scope = ? AND rule = ? AND window_start = ?
                FOR UPDATE
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setString(2, scope);
            ps.setString(3, rule);
            ps.setTimestamp(4, Timestamp.from(windowStart));
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                bucketId = rs.getObject("id", UUID.class);
                bucketCap = rs.getLong("cap");
                consumed = rs.getLong("consumed");
            }
        }
        long allowedCap = Math.min(bucketCap, effectiveCap);
        if (amountPiastres > allowedCap - consumed) {
            accessService.audit().recordDenial(conn, ctx.runId(), decision.actorId(), decision.personId(), null,
                    action, "LIMIT_BUCKET", bucketId, purpose, ctx.policy(),
                    AccessDenialCode.DAILY_CAP_EXCEEDED, ctx.asOf(), ctx.correlationId(),
                    Map.of("rule", rule, "cap", allowedCap, "consumed", consumed));
            throw new AccessDeniedException(AccessDenialCode.DAILY_CAP_EXCEEDED, ctx.correlationId(),
                    "amount", "Daily aggregate cap exceeded for grant and action");
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE controls.limit_bucket
                SET consumed = ?, cap = LEAST(cap, ?), version = version + 1, updated_at = now()
                WHERE run = ? AND id = ?
                """)) {
            ps.setLong(1, Math.addExact(consumed, amountPiastres));
            ps.setLong(2, effectiveCap);
            ps.setObject(3, ctx.runId());
            ps.setObject(4, bucketId);
            ps.executeUpdate();
        }
    }

    AccessDecision authorizeAccountRead(Connection conn, RailsContext ctx, AccountInfo account) throws SQLException {
        String purpose = account.isClosed() ? PURPOSE_EXCEPTIONAL_DISCLOSURE : PURPOSE_ACCOUNT_READ;
        return requireGrant(conn, ctx, ACTION_VIEW_ACCOUNT, purpose,
                "ACCOUNT", account.id(), account.branchId(), account.book(), null);
    }

    ScopedPrincipal requireActiveActor(
            Connection conn, RailsContext ctx, String action, String purpose, String resourceType, UUID resourceId)
            throws SQLException {
        Optional<ScopedPrincipal> opt = accessService.organization().resolveActorById(conn, ctx.runId(), ctx.actorId(), null);
        if (opt.isEmpty() || !opt.get().isActive()) {
            AccessDenialCode code = opt.isEmpty() ? AccessDenialCode.ACTOR_NOT_FOUND : AccessDenialCode.ACTOR_INACTIVE;
            accessService.audit().recordDenial(conn, ctx.runId(),
                    opt.map(ScopedPrincipal::actorId).orElse(null),
                    opt.map(ScopedPrincipal::personId).orElse(null),
                    opt.isEmpty() ? ctx.actorId().toString() : null,
                    action, resourceType, resourceId, purpose, ctx.policy(), code, ctx.asOf(), ctx.correlationId(),
                    Map.of("reason", "actor_unavailable"));
            throw new AccessDeniedException(code, ctx.correlationId(), "actor", "Actor not active in run");
        }
        return opt.get();
    }

    AccountInfo requireAccountById(Connection conn, UUID runId, UUID accountId, UUID correlationId, String field)
            throws SQLException {
        String sql = """
                SELECT id, branch, reference, status, book, currency, opened, closed
                FROM accounts.account
                WHERE run = ? AND id = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, accountId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new RailsException(RailsErrorCode.NOT_FOUND, correlationId, field, "Account not found in run");
                }
                Date closed = rs.getDate("closed");
                return new AccountInfo(
                        rs.getObject("id", UUID.class),
                        rs.getObject("branch", UUID.class),
                        rs.getString("reference"),
                        rs.getString("status"),
                        Book.valueOf(rs.getString("book")),
                        rs.getString("currency"),
                        rs.getDate("opened").toLocalDate(),
                        closed == null ? null : closed.toLocalDate());
            }
        }
    }

    AccountInfo requireActiveAccount(Connection conn, UUID runId, UUID accountId, UUID correlationId, String field)
            throws SQLException {
        AccountInfo info = requireAccountById(conn, runId, accountId, correlationId, field);
        if (!info.isActive()) {
            throw new RailsException(RailsErrorCode.ACCOUNT_INACTIVE, correlationId, field, "Account is not ACTIVE");
        }
        if (!"EGP".equals(info.currency())) {
            throw new RailsException(RailsErrorCode.INVALID_CURRENCY, correlationId, field, "Account currency must be EGP");
        }
        return info;
    }

    OwnerInfo requireActiveOwner(Connection conn, UUID runId, UUID accountId, Instant asOf, UUID correlationId)
            throws SQLException {
        String sql = """
                SELECT person, company
                FROM accounts.party_link
                WHERE run = ? AND account = ? AND capacity = 'OWNER'
                  AND effective <= ?
                  AND (until IS NULL OR until > ?)
                ORDER BY effective DESC
                LIMIT 1
                """;
        Timestamp ts = Timestamp.from(asOf);
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, accountId);
            ps.setTimestamp(3, ts);
            ps.setTimestamp(4, ts);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new RailsException(RailsErrorCode.ACCOUNT_INACTIVE, correlationId, "account",
                            "Account has no active OWNER party link");
                }
                UUID company = rs.getObject("company", UUID.class);
                if (company != null) {
                    return new OwnerInfo(company, "COMPANY");
                }
                UUID person = rs.getObject("person", UUID.class);
                if (person != null) {
                    return new OwnerInfo(person, "PERSON");
                }
                throw new RailsException(RailsErrorCode.ACCOUNT_INACTIVE, correlationId, "account",
                        "Account OWNER link has neither person nor company");
            }
        }
    }

    static void recordTransition(
            Connection conn,
            UUID runId,
            UUID instructionId,
            int revision,
            String previous,
            String next,
            String reason,
            Instant at,
            UUID actorId,
            UUID correlationId) throws SQLException {
        int nextSeq = 1;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COALESCE(MAX(seq), 0) + 1
                FROM payments.transition
                WHERE run = ? AND instruction = ?
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, instructionId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                nextSeq = rs.getInt(1);
            }
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO payments.transition
                    (run, id, instruction, seq, revision, previous, next, reason, at, actor, correlation)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, UUID.randomUUID());
            ps.setObject(3, instructionId);
            ps.setInt(4, nextSeq);
            ps.setInt(5, revision);
            ps.setString(6, previous);
            ps.setString(7, next);
            ps.setString(8, reason);
            ps.setTimestamp(9, Timestamp.from(at));
            ps.setObject(10, actorId);
            ps.setObject(11, correlationId);
            ps.executeUpdate();
        }
    }

    static void insertInstructionAndRevision(
            Connection conn,
            UUID runId,
            UUID instructionId,
            UUID revisionId,
            String kind,
            OwnerInfo owner,
            String clientInstructionId,
            String creationHash,
            String initialState,
            UUID parentInstructionId,
            UUID sourceAccountId,
            UUID targetAccountId,
            UUID cashUnitId,
            UUID branchId,
            long totalPiastres,
            String policy,
            String reason,
            Instant at,
            UUID actorId,
            UUID correlationId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO payments.instruction (
                    run, id, kind, initiating_party, initiating_party_kind,
                    client_instruction_id, creation_hash, maker, state,
                    current_revision, parent, scheduled, actor, correlation
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?, NULL, ?, ?)
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, instructionId);
            ps.setString(3, kind);
            ps.setObject(4, owner.partyId());
            ps.setString(5, owner.partyKind());
            ps.setString(6, clientInstructionId);
            ps.setString(7, creationHash);
            ps.setObject(8, actorId);
            ps.setString(9, initialState);
            ps.setObject(10, parentInstructionId);
            ps.setObject(11, actorId);
            ps.setObject(12, correlationId);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO payments.instruction_revision (
                    run, id, instruction, revision, source, target, cash_unit, branch,
                    total, currency, digest, policy, reason, submitted_at, actor, correlation
                ) VALUES (?, ?, ?, 1, ?, ?, ?, ?, ?, 'EGP', ?, ?, ?, ?, ?, ?)
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, revisionId);
            ps.setObject(3, instructionId);
            ps.setObject(4, sourceAccountId);
            ps.setObject(5, targetAccountId);
            ps.setObject(6, cashUnitId);
            ps.setObject(7, branchId);
            ps.setLong(8, totalPiastres);
            ps.setString(9, creationHash);
            ps.setString(10, policy);
            ps.setString(11, reason);
            ps.setTimestamp(12, Timestamp.from(at));
            ps.setObject(13, actorId);
            ps.setObject(14, correlationId);
            ps.executeUpdate();
        }
        recordTransition(conn, runId, instructionId, 1, null, initialState, reason, at, actorId, correlationId);
    }

    static void transitionInstructionState(
            Connection conn,
            UUID runId,
            UUID instructionId,
            String expectedPrev,
            String nextState,
            UUID postedJournalId,
            String reason,
            Instant at,
            UUID actorId,
            UUID correlationId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE payments.instruction
                SET state = ?,
                    posted_journal = COALESCE(posted_journal, ?),
                    version = version + 1,
                    updated_at = now(),
                    actor = ?,
                    correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setString(1, nextState);
            ps.setObject(2, postedJournalId);
            ps.setObject(3, actorId);
            ps.setObject(4, correlationId);
            ps.setObject(5, runId);
            ps.setObject(6, instructionId);
            ps.executeUpdate();
        }
        recordTransition(conn, runId, instructionId, 1, expectedPrev, nextState, reason, at, actorId, correlationId);
    }

    static boolean isTerminalInstructionState(String state) {
        return "POSTED".equals(state) || "PARTIAL".equals(state) || "REJECTED".equals(state)
                || "CANCELLED".equals(state) || "SETTLED".equals(state) || "FAILED".equals(state);
    }

    static String loadInstructionState(Connection conn, UUID runId, UUID instructionId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT state FROM payments.instruction WHERE run = ? AND id = ? FOR UPDATE
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, instructionId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    static void recordOutbox(
            Connection conn,
            UUID runId,
            UUID aggregateId,
            String kind,
            long aggregateVersion,
            String payloadJson,
            Instant occurredAt) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO integration.outbox
                    (run, id, aggregate, kind, aggregate_version, payload, occurred)
                VALUES (?, ?, ?, ?, ?, ?::jsonb, ?)
                ON CONFLICT (run, aggregate, aggregate_version, kind) DO NOTHING
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, UUID.randomUUID());
            ps.setObject(3, aggregateId);
            ps.setString(4, kind);
            ps.setLong(5, aggregateVersion);
            ps.setString(6, payloadJson);
            ps.setTimestamp(7, Timestamp.from(occurredAt));
            ps.executeUpdate();
        }
    }
}
