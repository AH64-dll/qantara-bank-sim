package bank.payments.day;

import bank.access.AccessDecision;
import bank.access.AccessDenialCode;
import bank.access.AccessDeniedException;
import bank.access.AccessPolicy;
import bank.access.AccessRequest;
import bank.access.AccessService;
import bank.access.ScopedPrincipal;
import bank.accounting.Book;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Package-private authorization, account-contract lookup (JDBC against agreed 030/031 tables),
 * mandate pre-check (for CommandStore replay re-authorization), role-grant daily cap checks,
 * and EG07/EG09 secrecy helpers.
 */
final class PaymentAuthorization {

    static final ZoneId CAIRO_ZONE = ZoneId.of("Africa/Cairo");

    // Canonical action & purpose constants documented in acceptance/D1/payments/INTEGRATION_NOTES.md
    static final String ACTION_OPEN_CASH_UNIT = "OPEN_CASH_UNIT";
    static final String ACTION_VIEW_CASH_UNIT = "VIEW_CASH_UNIT";
    static final String ACTION_OPENING_CASH = "OPENING_CASH";
    static final String ACTION_CASH_DEPOSIT = "CASH_DEPOSIT";
    static final String ACTION_CASH_WITHDRAWAL = "CASH_WITHDRAWAL";
    static final String ACTION_RECORD_CASH_COUNT = "RECORD_CASH_COUNT";
    static final String ACTION_REVIEW_CASH_COUNT = "REVIEW_CASH_COUNT";
    static final String ACTION_SUBMIT_PAYROLL = "SUBMIT_PAYROLL";
    static final String ACTION_EDIT_PAYROLL = "EDIT_PAYROLL";
    static final String ACTION_APPROVE_PAYROLL = "APPROVE_PAYROLL";
    static final String ACTION_SUBMIT_TRANSFER = "SUBMIT_TRANSFER";
    static final String ACTION_APPROVE_TRANSFER = "APPROVE_TRANSFER";
    static final String ACTION_REQUEST_REVERSAL = "REQUEST_REVERSAL";
    static final String ACTION_APPROVE_REVERSAL = "APPROVE_REVERSAL";
    static final String ACTION_CANCEL_INSTRUCTION = "CANCEL_INSTRUCTION";
    static final String ACTION_PLACE_HOLD = "PLACE_HOLD";
    static final String ACTION_CAPTURE_HOLD = "CAPTURE_HOLD";
    static final String ACTION_RELEASE_HOLD = "RELEASE_HOLD";
    static final String ACTION_VIEW_INSTRUCTION = "VIEW_INSTRUCTION";
    static final String ACTION_VIEW_ACCOUNT = "VIEW_ACCOUNT";

    static final String PURPOSE_BRANCH_CASH = "BRANCH_CASH_OPERATIONS";
    static final String PURPOSE_CORPORATE_PAYMENTS = "CORPORATE_PAYMENTS";
    static final String PURPOSE_CUSTOMER_PAYMENTS = "CUSTOMER_PAYMENTS";
    static final String PURPOSE_PAYMENT_OPS = "PAYMENT_OPERATIONS";
    static final String PURPOSE_PAYMENT_READ = "PAYMENT_READ";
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
            LocalDate closed,
            UUID templateId) {
        boolean isActive() {
            return "ACTIVE".equals(status) && closed == null;
        }

        boolean isClosed() {
            return "CLOSED".equals(status) || closed != null;
        }
    }

    record PartyOwner(UUID partyId, String partyKind) {
        boolean isCompany() {
            return "COMPANY".equals(partyKind);
        }

        boolean isPerson() {
            return "PERSON".equals(partyKind);
        }
    }

    private final AccessService accessService;

    PaymentAuthorization(AccessService accessService) {
        this.accessService = accessService;
    }

    static bank.access.Book toAccessBook(Book book) {
        return book == null ? null : bank.access.Book.valueOf(book.name());
    }

    static Instant cairoBusinessDayStart(LocalDate businessDate) {
        return businessDate.atStartOfDay(CAIRO_ZONE).toInstant();
    }

    ScopedPrincipal requireActiveHumanPrincipal(
            Connection conn, PaymentContext ctx, String action, String purpose, String resourceType, UUID resourceId)
            throws SQLException {
        Optional<ScopedPrincipal> opt = accessService.organization()
                .resolveActorById(conn, ctx.runId(), ctx.actorId(), null);
        if (opt.isEmpty()) {
            denyAndThrow(conn, ctx, null, null, ctx.actorId().toString(),
                    action, resourceType, resourceId, purpose, AccessDenialCode.ACTOR_NOT_FOUND,
                    "actor", "Actor not found in run");
        }
        ScopedPrincipal principal = opt.get();
        if (!"ACTIVE".equals(principal.actorStatus())) {
            denyAndThrow(conn, ctx, principal.actorId(), principal.personId(), null,
                    action, resourceType, resourceId, purpose, AccessDenialCode.ACTOR_INACTIVE,
                    "actor", "Actor is not active");
        }
        if (principal.personId() == null || !"ACTIVE".equals(principal.personStatus())) {
            denyAndThrow(conn, ctx, principal.actorId(), principal.personId(), null,
                    action, resourceType, resourceId, purpose, AccessDenialCode.PERSON_INACTIVE,
                    "person", "Human person identity is missing or inactive");
        }
        return principal;
    }

    UUID resolveActorPersonId(Connection conn, UUID runId, UUID actorId, UUID correlationId) throws SQLException {
        Optional<ScopedPrincipal> opt = accessService.organization().resolveActorById(conn, runId, actorId, null);
        if (opt.isEmpty() || opt.get().personId() == null) {
            throw new PaymentException(
                    PaymentErrorCode.NOT_FOUND,
                    correlationId,
                    "actor",
                    "Actor person identity not found in run");
        }
        return opt.get().personId();
    }

    AccessDecision requireGrant(
            Connection conn,
            PaymentContext ctx,
            String action,
            String purpose,
            String resourceType,
            UUID resourceId,
            UUID branchId,
            Book book,
            Long amountPiastres) throws SQLException {
        return accessService.requireAuthorized(conn, AccessRequest.of(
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
                false));
    }

    /**
     * Live read-only mandate & separation pre-check used inside CommandStore.authorize so
     * repeated approval retries re-verify live signatory authority without mutating organization.approval.
     */
    ScopedPrincipal preCheckMandateApproval(
            Connection conn,
            PaymentContext ctx,
            UUID revisionId,
            UUID makerPersonId,
            UUID companyId,
            UUID accountId,
            Book book,
            String action,
            String purpose,
            long amountPiastres) throws SQLException {
        ScopedPrincipal principal = requireActiveHumanPrincipal(
                conn, ctx, action, purpose, "INSTRUCTION_REVISION", revisionId);
        UUID approverPersonId = principal.personId();

        if (approverPersonId.equals(makerPersonId)) {
            denyAndThrow(conn, ctx, principal.actorId(), approverPersonId, null,
                    action, "INSTRUCTION_REVISION", revisionId, purpose, AccessDenialCode.SELF_APPROVAL,
                    "approver", "Preparer cannot approve own instruction across any login");
        }

        Set<String> activeRoles = loadActiveRolesForPerson(conn, ctx.runId(), approverPersonId, ctx.asOf());
        if (AccessPolicy.isActionProhibitedForRoles(action, purpose, activeRoles)) {
            denyAndThrow(conn, ctx, principal.actorId(), approverPersonId, null,
                    action, "INSTRUCTION_REVISION", revisionId, purpose, AccessDenialCode.CONFLICT_OF_INTEREST,
                    "role", "Conflicting role prohibits payment approval");
        }

        String sql = """
                SELECT book, min_amount, ceiling, effective, until, revoked
                FROM organization.mandate
                WHERE run = ? AND company = ? AND account = ? AND person = ? AND action = ? AND policy = ?
                ORDER BY id ASC
                """;
        boolean matched = false;
        boolean sawOtherBook = false;
        boolean sawRevoked = false;
        boolean sawExpired = false;
        boolean sawLimit = false;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, companyId);
            ps.setObject(3, accountId);
            ps.setObject(4, approverPersonId);
            ps.setString(5, action);
            ps.setString(6, ctx.policy());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Book mBook = Book.valueOf(rs.getString("book"));
                    long minAmt = rs.getLong("min_amount");
                    long ceiling = rs.getLong("ceiling");
                    Instant effective = rs.getTimestamp("effective").toInstant();
                    Timestamp untilTs = rs.getTimestamp("until");
                    Instant until = untilTs == null ? null : untilTs.toInstant();
                    Timestamp revokedTs = rs.getTimestamp("revoked");
                    Instant revoked = revokedTs == null ? null : revokedTs.toInstant();

                    boolean inTime = !ctx.asOf().isBefore(effective)
                            && (until == null || ctx.asOf().isBefore(until));
                    boolean notRevoked = revoked == null;
                    boolean amtOk = amountPiastres >= minAmt && amountPiastres <= ceiling;

                    if (mBook != book) {
                        if (inTime && notRevoked && amtOk) {
                            sawOtherBook = true;
                        }
                        continue;
                    }
                    if (!notRevoked) {
                        sawRevoked = true;
                        continue;
                    }
                    if (!inTime) {
                        sawExpired = true;
                        continue;
                    }
                    if (!amtOk) {
                        sawLimit = true;
                        continue;
                    }
                    matched = true;
                    break;
                }
            }
        }
        if (!matched) {
            AccessDenialCode code;
            String msg;
            if (sawRevoked) {
                code = AccessDenialCode.MANDATE_REVOKED;
                msg = "Signatory mandate has been revoked";
            } else if (sawExpired) {
                code = AccessDenialCode.MANDATE_EXPIRED;
                msg = "Signatory mandate is outside its effective interval";
            } else if (sawLimit) {
                code = AccessDenialCode.LIMIT_EXCEEDED;
                msg = "Amount is outside signatory mandate ceiling";
            } else if (sawOtherBook) {
                code = AccessDenialCode.BOOK_MISMATCH;
                msg = "Signatory mandate does not authorize requested accounting book";
            } else {
                code = AccessDenialCode.MANDATE_NOT_FOUND;
                msg = "No active verified mandate covers this signatory, account, book and action";
            }
            denyAndThrow(conn, ctx, principal.actorId(), approverPersonId, null,
                    action, "INSTRUCTION_REVISION", revisionId, purpose, code, "mandate", msg);
        }
        requireGrant(conn, ctx, action, purpose, "ACCOUNT", accountId, null, book, amountPiastres);
        return principal;
    }

    boolean hasActiveMandates(
            Connection conn, UUID runId, UUID companyId, UUID accountId, Book book,
            String action, String policy, Instant asOf) throws SQLException {
        String sql = """
                SELECT 1
                FROM organization.mandate
                WHERE run = ? AND company = ? AND account = ? AND book = ? AND action = ? AND policy = ?
                  AND effective <= ?
                  AND (until IS NULL OR until > ?)
                  AND revoked IS NULL
                LIMIT 1
                """;
        Timestamp ts = Timestamp.from(asOf);
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, companyId);
            ps.setObject(3, accountId);
            ps.setString(4, book.name());
            ps.setString(5, action);
            ps.setString(6, policy);
            ps.setTimestamp(7, ts);
            ps.setTimestamp(8, ts);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /**
     * Enforces any daily_cap defined on the authorized role grant (or any ancestor in its delegation chain)
     * by atomically reserving capacity in controls.limit_bucket FOR UPDATE.
     */
    void reserveRoleGrantDailyCapIfPresent(
            Connection conn,
            PaymentContext ctx,
            AccessDecision decision,
            String action,
            String purpose,
            Book book,
            long amountPiastres,
            Instant dailyWindowStart) throws SQLException {
        if (decision == null || decision.grantId() == null || decision.personId() == null) {
            return;
        }
        String chainSql = """
                WITH RECURSIVE chain(id, delegated_from, daily_cap, depth) AS (
                    SELECT g.id, g.delegated_from, g.daily_cap, 1
                    FROM organization.role_grant g
                    WHERE g.run = ? AND g.id = ?
                    UNION ALL
                    SELECT g.id, g.delegated_from, g.daily_cap, c.depth + 1
                    FROM organization.role_grant g
                    JOIN chain c ON g.run = ? AND g.id = c.delegated_from
                    WHERE c.depth < 64
                )
                SELECT MIN(daily_cap) AS eff_cap
                FROM chain
                WHERE daily_cap IS NOT NULL
                """;
        Long effectiveCap = null;
        try (PreparedStatement ps = conn.prepareStatement(chainSql)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, decision.grantId());
            ps.setObject(3, ctx.runId());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    long val = rs.getLong("eff_cap");
                    if (!rs.wasNull()) {
                        effectiveCap = val;
                    }
                }
            }
        }
        if (effectiveCap == null) {
            return;
        }

        String scope = "GRANT:" + decision.personId() + ":" + (book != null ? book.name() : "ALL");
        String rule = "GRANT_DAILY_CAP:" + action;
        String upsertSql = """
                INSERT INTO controls.limit_bucket (run, id, scope, rule, window_start, cap, consumed)
                VALUES (?, ?, ?, ?, ?, ?, 0)
                ON CONFLICT (run, scope, rule, window_start) DO NOTHING
                """;
        try (PreparedStatement ps = conn.prepareStatement(upsertSql)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, UUID.randomUUID());
            ps.setString(3, scope);
            ps.setString(4, rule);
            ps.setTimestamp(5, Timestamp.from(dailyWindowStart));
            ps.setLong(6, effectiveCap);
            ps.executeUpdate();
        }

        String lockSql = """
                SELECT id, cap, consumed
                FROM controls.limit_bucket
                WHERE run = ? AND scope = ? AND rule = ? AND window_start = ?
                FOR UPDATE
                """;
        UUID bucketId;
        long bucketCap;
        long consumed;
        try (PreparedStatement ps = conn.prepareStatement(lockSql)) {
            ps.setObject(1, ctx.runId());
            ps.setString(2, scope);
            ps.setString(3, rule);
            ps.setTimestamp(4, Timestamp.from(dailyWindowStart));
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                bucketId = rs.getObject("id", UUID.class);
                bucketCap = rs.getLong("cap");
                consumed = rs.getLong("consumed");
            }
        }

        long allowedCap = Math.min(bucketCap, effectiveCap);
        long nextConsumed;
        try {
            nextConsumed = Math.addExact(consumed, amountPiastres);
        } catch (ArithmeticException overflow) {
            nextConsumed = Long.MAX_VALUE;
        }
        if (nextConsumed > allowedCap) {
            denyAndThrow(conn, ctx, decision.actorId(), decision.personId(), null,
                    action, "LIMIT_BUCKET", bucketId, purpose, AccessDenialCode.DAILY_CAP_EXCEEDED,
                    "amount", "Daily aggregate cap exceeded for grant and action");
        }

        String updateSql = """
                UPDATE controls.limit_bucket
                SET consumed = ?, cap = LEAST(cap, ?), version = version + 1, updated_at = now()
                WHERE run = ? AND id = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
            ps.setLong(1, nextConsumed);
            ps.setLong(2, effectiveCap);
            ps.setObject(3, ctx.runId());
            ps.setObject(4, bucketId);
            ps.executeUpdate();
        }
    }

    void requireNotConflictingForPaymentAction(
            Connection conn,
            PaymentContext ctx,
            ScopedPrincipal principal,
            String action,
            String purpose,
            String resourceType,
            UUID resourceId) throws SQLException {
        Set<String> activeRoles = loadActiveRolesForPerson(conn, ctx.runId(), principal.personId(), ctx.asOf());
        if (AccessPolicy.isActionProhibitedForRoles(action, purpose, activeRoles)) {
            denyAndThrow(conn, ctx, principal.actorId(), principal.personId(), null,
                    action, resourceType, resourceId, purpose, AccessDenialCode.CONFLICT_OF_INTEREST,
                    "role", "Conflicting role prohibits payment or reversal action");
        }
        for (String role : activeRoles) {
            if (AccessPolicy.NON_PAYMENT_PRIVILEGED_ROLES.contains(role)) {
                denyAndThrow(conn, ctx, principal.actorId(), principal.personId(), null,
                        action, resourceType, resourceId, purpose, AccessDenialCode.CONFLICT_OF_INTEREST,
                        "role", "Non-payment privileged role cannot perform payment operations");
            }
        }
    }

    void denyAndThrow(
            Connection conn,
            PaymentContext ctx,
            UUID actorId,
            UUID personId,
            String subjectRef,
            String action,
            String resourceType,
            UUID resourceId,
            String purpose,
            AccessDenialCode code,
            String safeField,
            String detail) throws SQLException {
        accessService.audit().recordDenial(
                conn, ctx.runId(), actorId, personId, subjectRef,
                action, resourceType, resourceId, purpose, ctx.policy(),
                code, ctx.asOf(), ctx.correlationId(), Map.of("detail", detail));
        throw new AccessDeniedException(code, ctx.correlationId(), safeField, detail);
    }

    /**
     * Looks up an account by reference in the agreed 030/031 accounts.account table.
     */
    AccountInfo requireAccountByReference(Connection conn, UUID runId, String reference, UUID correlationId, String field)
            throws SQLException {
        String sql = """
                SELECT id, branch, reference, status, book, currency, opened, closed, template
                FROM accounts.account
                WHERE run = ? AND reference = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setString(2, reference);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new PaymentException(
                            PaymentErrorCode.NOT_FOUND,
                            correlationId,
                            field,
                            "Account reference not found in run");
                }
                return mapAccount(rs);
            }
        }
    }

    Optional<AccountInfo> findAccountById(Connection conn, UUID runId, UUID accountId) throws SQLException {
        if (accountId == null) {
            return Optional.empty();
        }
        String sql = """
                SELECT id, branch, reference, status, book, currency, opened, closed, template
                FROM accounts.account
                WHERE run = ? AND id = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, accountId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapAccount(rs)) : Optional.empty();
            }
        }
    }

    AccountInfo requireActiveAccountByReference(
            Connection conn, UUID runId, String reference, UUID correlationId, String field) throws SQLException {
        AccountInfo acct = requireAccountByReference(conn, runId, reference, correlationId, field);
        if (!acct.isActive()) {
            throw new PaymentException(
                    PaymentErrorCode.ACCOUNT_INACTIVE,
                    correlationId,
                    field,
                    "Account is not ACTIVE or has been closed");
        }
        if (!"EGP".equals(acct.currency())) {
            throw new PaymentException(
                    PaymentErrorCode.INVALID_CURRENCY,
                    correlationId,
                    field,
                    "Account currency must be EGP");
        }
        return acct;
    }

    AccountInfo requireActiveAccountById(Connection conn, UUID runId, UUID accountId, UUID correlationId, String field)
            throws SQLException {
        AccountInfo acct = findAccountById(conn, runId, accountId).orElseThrow(() ->
                new PaymentException(PaymentErrorCode.NOT_FOUND, correlationId, field, "Account not found in run"));
        if (!acct.isActive()) {
            throw new PaymentException(
                    PaymentErrorCode.ACCOUNT_INACTIVE,
                    correlationId,
                    field,
                    "Account is not ACTIVE or has been closed");
        }
        return acct;
    }

    /**
     * Resolves the active OWNER from the agreed 030/031 accounts.party_link table.
     */
    PartyOwner requireActiveOwner(Connection conn, UUID runId, UUID accountId, Instant asOf, UUID correlationId, String field)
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
                    throw new PaymentException(
                            PaymentErrorCode.ACCOUNT_INACTIVE,
                            correlationId,
                            field,
                            "Account has no active OWNER party link");
                }
                UUID personId = rs.getObject("person", UUID.class);
                UUID companyId = rs.getObject("company", UUID.class);
                if (companyId != null) {
                    return new PartyOwner(companyId, "COMPANY");
                }
                if (personId != null) {
                    return new PartyOwner(personId, "PERSON");
                }
                throw new PaymentException(
                        PaymentErrorCode.ACCOUNT_INACTIVE,
                        correlationId,
                        field,
                        "Account OWNER link has neither person nor company");
            }
        }
    }

    boolean isPersonAccountOwner(Connection conn, UUID runId, UUID accountId, UUID personId, Instant asOf)
            throws SQLException {
        if (accountId == null || personId == null) {
            return false;
        }
        String sql = """
                SELECT 1
                FROM accounts.party_link
                WHERE run = ? AND account = ? AND person = ? AND capacity = 'OWNER'
                  AND effective <= ?
                  AND (until IS NULL OR until > ?)
                LIMIT 1
                """;
        Timestamp ts = Timestamp.from(asOf);
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, accountId);
            ps.setObject(3, personId);
            ps.setTimestamp(4, ts);
            ps.setTimestamp(5, ts);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /**
     * Enforces EG07 post-closure secrecy: ordinary staff/customer reads on a closed account are denied
     * unless authorized under PURPOSE_EXCEPTIONAL_DISCLOSURE.
     */
    void authorizeAccountRead(Connection conn, PaymentContext ctx, AccountInfo account, String action)
            throws SQLException {
        if (account.isClosed()) {
            requireGrant(conn, ctx, action, PURPOSE_EXCEPTIONAL_DISCLOSURE,
                    "ACCOUNT", account.id(), account.branchId(), account.book(), null);
            return;
        }
        requireGrant(conn, ctx, action, PURPOSE_ACCOUNT_READ,
                "ACCOUNT", account.id(), account.branchId(), account.book(), null);
    }

    Set<String> loadActiveRolesForPerson(Connection conn, UUID runId, UUID personId, Instant asOf) throws SQLException {
        String sql = """
                WITH RECURSIVE chain(root_id, cur_id, delegated_from, cur_valid, depth) AS (
                    SELECT g.id, g.id, g.delegated_from,
                           (g.effect = 'ALLOW'
                            AND g.effective <= ?
                            AND (g.until IS NULL OR g.until > ?)
                            AND g.revoked IS NULL),
                           1
                    FROM organization.role_grant g
                    WHERE g.run = ? AND g.person = ?
                    UNION ALL
                    SELECT c.root_id, p.id, p.delegated_from,
                           (c.cur_valid
                            AND p.effect = 'ALLOW'
                            AND p.effective <= ?
                            AND (p.until IS NULL OR p.until > ?)
                            AND p.revoked IS NULL),
                           c.depth + 1
                    FROM chain c
                    JOIN organization.role_grant p ON p.run = ? AND p.id = c.delegated_from
                    WHERE c.delegated_from IS NOT NULL AND c.depth < 64
                )
                SELECT DISTINCT g.role
                FROM organization.role_grant g
                JOIN (
                    SELECT root_id, BOOL_AND(cur_valid) AS all_valid
                    FROM chain
                    GROUP BY root_id
                ) v ON v.root_id = g.id AND v.all_valid
                WHERE g.run = ? AND g.person = ?
                """;
        Set<String> roles = new HashSet<>();
        Timestamp ts = Timestamp.from(asOf);
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setTimestamp(1, ts);
            ps.setTimestamp(2, ts);
            ps.setObject(3, runId);
            ps.setObject(4, personId);
            ps.setTimestamp(5, ts);
            ps.setTimestamp(6, ts);
            ps.setObject(7, runId);
            ps.setObject(8, runId);
            ps.setObject(9, personId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    roles.add(rs.getString(1));
                }
            }
        }
        return roles;
    }

    private static AccountInfo mapAccount(ResultSet rs) throws SQLException {
        Date closedDate = rs.getDate("closed");
        return new AccountInfo(
                rs.getObject("id", UUID.class),
                rs.getObject("branch", UUID.class),
                rs.getString("reference"),
                rs.getString("status"),
                Book.valueOf(rs.getString("book")),
                rs.getString("currency"),
                rs.getDate("opened").toLocalDate(),
                closedDate == null ? null : closedDate.toLocalDate(),
                rs.getObject("template", UUID.class));
    }
}
