package bank.products.common;

import bank.access.AccessDecision;
import bank.access.AccessDenialCode;
import bank.access.AccessDeniedException;
import bank.access.AccessRequest;
import bank.access.AccessService;
import bank.access.GrantBudget;
import bank.access.ScopedPrincipal;
import bank.accounting.AccountingException;
import bank.accounting.Book;
import bank.accounting.PeriodRecord;
import bank.accounting.PeriodService;
import bank.products.common.ProductModels.ContractView;
import bank.products.common.ProductModels.ProductContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Shared EG12 product governance, F3 authorization + daily cap reservation, and
 * contract/account helper used across conventional, Islamic, and collections services.
 */
public final class ProductGovernance {

    public static final ZoneId CAIRO_ZONE = ZoneId.of("Africa/Cairo");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    // Canonical P2 actions (all matched by AccessPolicy privileged non-payment prohibitions).
    public static final String ACTION_ORIGINATE_CONTRACT = "SUBMIT_PRODUCT_CONTRACT";
    public static final String ACTION_APPROVE_CONTRACT = "APPROVE_PRODUCT_CONTRACT";
    public static final String ACTION_SERVICE_CONTRACT = "POST_CONTRACT_JOURNAL";
    public static final String ACTION_ACQUIRE_ASSET = "SUBMIT_ASSET_PAYMENT";
    public static final String ACTION_AMEND_CONTRACT = "APPROVE_CONTRACT_AMENDMENT";
    public static final String ACTION_ADJUST_ALLOWANCE = "APPROVE_ALLOWANCE_JOURNAL";
    public static final String ACTION_APPROVE_WRITEOFF = "APPROVE_WRITEOFF_JOURNAL";
    public static final String ACTION_RECORD_RECOVERY = "POST_RECOVERY_JOURNAL";
    public static final String ACTION_MANAGE_EXPOSURE = "APPROVE_EXPOSURE_LIMIT";
    public static final String ACTION_APPROVE_INSIDER_EXCEPTION = "APPROVE_INSIDER_EXCEPTION";

    public static final String PURPOSE_PRODUCT_ORIGINATION = "PAYMENT_OPERATIONS";
    public static final String PURPOSE_PRODUCT_SERVICING = "PAYMENT_OPERATIONS";
    public static final String PURPOSE_CREDIT_RISK = "CREDIT_GOVERNANCE";

    public record AccountInfo(UUID id, UUID branchId, Book book, String status, LocalDate closed, String templateCode) {
        public boolean isActive() {
            return "ACTIVE".equals(status) && closed == null;
        }
    }

    public record TemplateInfo(
            UUID id,
            String code,
            int revision,
            Book book,
            String status,
            LocalDate validFrom,
            LocalDate validTo,
            String termsJson,
            String rule) {}

    private final AccessService accessService;

    public ProductGovernance(AccessService accessService) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
    }

    public AccessService accessService() {
        return accessService;
    }

    public AccessDecision requireGrant(
            Connection conn,
            ProductContext ctx,
            String action,
            String purpose,
            String resourceType,
            UUID resourceId,
            UUID branchId,
            Book book,
            Long amountPiastres) throws SQLException {
        return accessService.requireCommandAuthority(conn, AccessRequest.of(
                ctx.runId(), ctx.actorId(), action, purpose, ctx.policy(),
                resourceType, resourceId, branchId,
                book == null ? null : bank.access.Book.valueOf(book.name()),
                amountPiastres, ctx.asOf(), ctx.correlationId(), false));
    }

    public void reserveDailyCapIfPresent(
            Connection conn,
            ProductContext ctx,
            AccessDecision decision,
            String action,
            String purpose,
            long amountPiastres) throws SQLException {
        if (amountPiastres <= 0) {
            return;
        }
        if (decision == null || decision.grantId() == null || decision.personId() == null) {
            throw new ProductException(ProductErrorCode.FORBIDDEN, ctx.correlationId(), "grant",
                    "Missing authority for daily cap reservation");
        }
        Instant windowStart = ctx.asOf().atZone(CAIRO_ZONE).toLocalDate().atStartOfDay(CAIRO_ZONE).toInstant();
        String rule = "GRANT_DAILY_CAP:" + action;
        for (var budget : GrantBudget.limits(conn, ctx.runId(), decision.grantId(), decision.personId())) {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO controls.limit_bucket (run, id, scope, rule, window_start, cap, consumed)
                    VALUES (?, ?, ?, ?, ?, ?, 0)
                    ON CONFLICT (run, scope, rule, window_start) DO NOTHING
                    """)) {
                ps.setObject(1, ctx.runId());
                ps.setObject(2, UUID.randomUUID());
                ps.setString(3, budget.scope());
                ps.setString(4, rule);
                ps.setTimestamp(5, Timestamp.from(windowStart));
                ps.setLong(6, budget.cap());
                ps.executeUpdate();
            }
            UUID bucketId;
            long bucketCap;
            long consumed;
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT id, cap, consumed FROM controls.limit_bucket
                    WHERE run = ? AND scope = ? AND rule = ? AND window_start = ?
                    FOR UPDATE
                    """)) {
                ps.setObject(1, ctx.runId());
                ps.setString(2, budget.scope());
                ps.setString(3, rule);
                ps.setTimestamp(4, Timestamp.from(windowStart));
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    bucketId = rs.getObject("id", UUID.class);
                    bucketCap = rs.getLong("cap");
                    consumed = rs.getLong("consumed");
                }
            }
            long allowedCap = Math.min(bucketCap, budget.cap());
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
                ps.setLong(2, budget.cap());
                ps.setObject(3, ctx.runId());
                ps.setObject(4, bucketId);
                ps.executeUpdate();
            }
        }
    }

    /**
     * Enforces EG12 template governance for NEW contract origination:
     * - Template exists in the required book with matching productCode.
     * - Status is EFFECTIVE (rejects DRAFT, WITHDRAWN, RETIRED, REJECTED).
     * - Contract start date falls inside [valid_from, valid_to].
     * - All required independent reviews (RISK, FINANCE, plus SHARIA for ISL) exist as APPROVE
     *   with distinct reviewers AND have not expired at ctx.asOf().
     * - Branch is explicitly eligible under template terms (fails closed).
     * - Bilingual disclosures (en and ar) are present in template terms.
     */
    public TemplateInfo requireEligibleTemplateForOrigination(
            Connection conn,
            ProductContext ctx,
            UUID templateId,
            String expectedProductCode,
            Book expectedBook,
            UUID branchId,
            LocalDate startDate) throws SQLException {
        return requireEligibleTemplateForOrigination(
                conn, ctx, templateId, expectedProductCode, expectedBook, branchId, startDate, null);
    }

    public TemplateInfo requireEligibleTemplateForOrigination(
            Connection conn,
            ProductContext ctx,
            UUID templateId,
            String expectedProductCode,
            Book expectedBook,
            UUID branchId,
            LocalDate startDate,
            Long amountPiastres) throws SQLException {
        TemplateInfo tpl;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, code, revision, book, status, valid_from, valid_to, terms::text, rule
                FROM products.template_version
                WHERE run = ? AND id = ?
                FOR SHARE
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, templateId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new ProductException(ProductErrorCode.NOT_FOUND, ctx.correlationId(),
                            "templateId", "Product template not found in run");
                }
                Date validTo = rs.getDate("valid_to");
                tpl = new TemplateInfo(
                        rs.getObject("id", UUID.class),
                        rs.getString("code"),
                        rs.getInt("revision"),
                        Book.valueOf(rs.getString("book")),
                        rs.getString("status"),
                        rs.getDate("valid_from").toLocalDate(),
                        validTo == null ? null : validTo.toLocalDate(),
                        rs.getString("terms"),
                        rs.getString("rule"));
            }
        }
        if (!expectedProductCode.equals(tpl.code())) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "templateId",
                    "Template code " + tpl.code() + " does not match product " + expectedProductCode);
        }
        if (tpl.book() != expectedBook) {
            throw new ProductException(ProductErrorCode.INVALID_BOOK, ctx.correlationId(), "book",
                    "Template book " + tpl.book() + " does not match required book " + expectedBook);
        }
        if (!"EFFECTIVE".equals(tpl.status())) {
            throw new ProductException(ProductErrorCode.TEMPLATE_NOT_EFFECTIVE, ctx.correlationId(), "templateId",
                    "Template status is " + tpl.status() + "; new contracts require EFFECTIVE status (EG12)");
        }
        if (startDate.isBefore(tpl.validFrom()) || (tpl.validTo() != null && startDate.isAfter(tpl.validTo()))) {
            throw new ProductException(ProductErrorCode.TEMPLATE_EXPIRED, ctx.correlationId(), "templateId",
                    "Template validity [" + tpl.validFrom() + ".." + tpl.validTo() + "] does not cover " + startDate);
        }

        // Verify unexpired independent reviews (RISK, FINANCE, plus SHARIA for ISL).
        Set<UUID> riskReviewers = new HashSet<>();
        Set<UUID> financeReviewers = new HashSet<>();
        Set<UUID> shariaReviewers = new HashSet<>();
        boolean sawExpiredReview = false;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT function_code, reviewer, decision, expires
                FROM products.review
                WHERE run = ? AND template = ?
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, templateId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String fn = rs.getString("function_code");
                    UUID rev = rs.getObject("reviewer", UUID.class);
                    String dec = rs.getString("decision");
                    Timestamp expTs = rs.getTimestamp("expires");
                    if ("REJECT".equals(dec)) {
                        throw new ProductException(ProductErrorCode.TEMPLATE_NOT_EFFECTIVE, ctx.correlationId(),
                                "templateId", "Template has a REJECT review decision");
                    }
                    if (!"APPROVE".equals(dec)) {
                        continue;
                    }
                    if (expTs != null && !ctx.asOf().isBefore(expTs.toInstant())) {
                        sawExpiredReview = true;
                        continue;
                    }
                    switch (fn) {
                        case "RISK" -> riskReviewers.add(rev);
                        case "FINANCE" -> financeReviewers.add(rev);
                        case "SHARIA" -> shariaReviewers.add(rev);
                        default -> {}
                    }
                }
            }
        }
        boolean independentValid = false;
        for (UUID r : riskReviewers) {
            for (UUID f : financeReviewers) {
                if (f.equals(r)) continue;
                if (expectedBook == Book.CONV) {
                    independentValid = true;
                    break;
                }
                for (UUID s : shariaReviewers) {
                    if (!s.equals(r) && !s.equals(f)) {
                        independentValid = true;
                        break;
                    }
                }
                if (independentValid) break;
            }
            if (independentValid) break;
        }
        if (!independentValid) {
            throw new ProductException(
                    sawExpiredReview ? ProductErrorCode.REVIEW_EXPIRED : ProductErrorCode.TEMPLATE_NOT_EFFECTIVE,
                    ctx.correlationId(),
                    "templateId",
                    sawExpiredReview
                            ? "Required EG12 product review approval has expired at " + ctx.asOf()
                            : "Template lacks distinct active EG12 RISK/FINANCE" + (expectedBook == Book.ISL ? "/SHARIA" : "") + " approvals");
        }

        // Branch eligibility, bilingual disclosure keys, and optional amount bounds from terms JSON (EG12).
        try {
            JsonNode terms = MAPPER.readTree(tpl.termsJson());
            boolean allBranches = terms.path("allBranchesEligible").asBoolean(false);
            if (!allBranches) {
                boolean found = false;
                JsonNode arr = terms.path("eligibleBranchIds");
                if (arr.isArray()) {
                    for (JsonNode n : arr) {
                        if (branchId.toString().equals(n.asText())) {
                            found = true;
                            break;
                        }
                    }
                }
                if (!found) {
                    throw new ProductException(ProductErrorCode.BRANCH_INELIGIBLE, ctx.correlationId(), "branchId",
                            "Branch " + branchId + " is not authorized for template " + tpl.code() + " (EG12)");
                }
            }

            JsonNode disclosures = terms.path("disclosures");
            String enDisc = disclosures.path("en").asText("");
            String arDisc = disclosures.path("ar").asText("");
            if (!disclosures.isObject() || enDisc.isBlank() || arDisc.isBlank()) {
                throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "disclosures",
                        "Template terms must carry non-blank Arabic (ar) and English (en) disclosure keys (PRODUCTS.md)");
            }

            if (amountPiastres != null) {
                if (terms.has("minAmountPiastres") && amountPiastres < terms.get("minAmountPiastres").asLong()) {
                    throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "amount",
                            "Amount " + amountPiastres + " is below template minimum " + terms.get("minAmountPiastres").asLong());
                }
                if (terms.has("maxAmountPiastres") && amountPiastres > terms.get("maxAmountPiastres").asLong()) {
                    throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "amount",
                            "Amount " + amountPiastres + " exceeds template maximum " + terms.get("maxAmountPiastres").asLong());
                }
            }
        } catch (ProductException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "terms",
                    "Invalid template terms JSON", ex);
        }

        return tpl;
    }

    public AccountInfo requireActiveAccount(Connection conn, UUID runId, UUID accountId, Book expectedBook, UUID correlationId)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT a.id, a.branch, a.book, a.status, a.closed, t.code AS template_code
                FROM accounts.account a
                JOIN products.template_version t ON t.run = a.run AND t.id = a.template
                WHERE a.run = ? AND a.id = ?
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, accountId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new ProductException(ProductErrorCode.NOT_FOUND, correlationId, "accountId", "Account not found");
                }
                Date closed = rs.getDate("closed");
                AccountInfo info = new AccountInfo(
                        rs.getObject("id", UUID.class),
                        rs.getObject("branch", UUID.class),
                        Book.valueOf(rs.getString("book")),
                        rs.getString("status"),
                        closed == null ? null : closed.toLocalDate(),
                        rs.getString("template_code"));
                if (!info.isActive()) {
                    throw new ProductException(ProductErrorCode.INVALID_STATE, correlationId, "accountId", "Account is not ACTIVE");
                }
                if (expectedBook != null && info.book() != expectedBook) {
                    throw new ProductException(ProductErrorCode.INVALID_BOOK, correlationId, "book",
                            "Account book " + info.book() + " does not match required book " + expectedBook);
                }
                return info;
            }
        }
    }

    public void requireAccountOwner(
            Connection conn,
            UUID runId,
            UUID accountId,
            UUID obligorPersonId,
            UUID obligorCompanyId,
            Instant asOf,
            UUID correlationId) throws SQLException {
        if ((obligorPersonId == null) == (obligorCompanyId == null)) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, correlationId, "obligor",
                    "Exactly one of obligorPersonId or obligorCompanyId is required");
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT 1
                FROM accounts.party_link
                WHERE run = ? AND account = ? AND capacity = 'OWNER'
                  AND effective <= ? AND (until IS NULL OR until > ?)
                  AND ((?::uuid IS NOT NULL AND person = ?) OR (?::uuid IS NOT NULL AND company = ?))
                LIMIT 1
                """)) {
            Timestamp ts = Timestamp.from(asOf);
            ps.setObject(1, runId);
            ps.setObject(2, accountId);
            ps.setTimestamp(3, ts);
            ps.setTimestamp(4, ts);
            ps.setObject(5, obligorPersonId);
            ps.setObject(6, obligorPersonId);
            ps.setObject(7, obligorCompanyId);
            ps.setObject(8, obligorCompanyId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new ProductException(ProductErrorCode.ACCOUNT_OWNER_MISMATCH, correlationId, "accountId",
                            "Account " + accountId + " is not actively owned by the specified obligor");
                }
            }
        }
    }

    public static void verifyReplayContractMatches(
            ContractView existing,
            String expectedProductCode,
            Book expectedBook,
            UUID expectedTemplateId,
            UUID expectedAccountId,
            UUID expectedObligorPersonId,
            UUID expectedObligorCompanyId,
            String expectedTermsDigest,
            UUID correlationId) {
        if (!Objects.equals(existing.productCode(), expectedProductCode)
                || existing.book() != expectedBook
                || !Objects.equals(existing.templateId(), expectedTemplateId)
                || !Objects.equals(existing.accountId(), expectedAccountId)
                || !Objects.equals(existing.obligorPersonId(), expectedObligorPersonId)
                || !Objects.equals(existing.obligorCompanyId(), expectedObligorCompanyId)
                || !Objects.equals(existing.termsDigest(), expectedTermsDigest)) {
            throw new ProductException(ProductErrorCode.CONFLICT, correlationId, "contractRef",
                    "Contract reference " + existing.contractRef() + " already exists with different parameters");
        }
    }

    public PeriodRecord requireOpenPeriod(Connection conn, ProductContext ctx) {
        return PeriodService.getOpenPeriod(conn, ctx.runId())
                .orElseThrow(() -> new ProductException(ProductErrorCode.PERIOD_NOT_OPEN, ctx.correlationId(),
                        "period", "No OPEN ledger period in run"));
    }

    public ScopedPrincipal requireHumanActor(Connection conn, ProductContext ctx) throws SQLException {
        Optional<ScopedPrincipal> opt = accessService.organization().resolveActorById(conn, ctx.runId(), ctx.actorId(), null);
        if (opt.isEmpty() || !opt.get().isActive() || opt.get().personId() == null) {
            throw new ProductException(ProductErrorCode.FORBIDDEN, ctx.correlationId(), "actor",
                    "Active human actor required");
        }
        return opt.get();
    }

    public static ContractView requireContract(Connection conn, UUID runId, UUID contractId, UUID correlationId, boolean lock)
            throws SQLException {
        String sql = SELECT_CONTRACT + " WHERE run = ? AND id = ?" + (lock ? " FOR UPDATE" : "");
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, contractId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new ProductException(ProductErrorCode.NOT_FOUND, correlationId, "contractId", "Contract not found");
                }
                return mapContract(rs);
            }
        }
    }

    public static Optional<ContractView> findContractByRef(Connection conn, UUID runId, String contractRef) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SELECT_CONTRACT + " WHERE run = ? AND contract_ref = ?")) {
            ps.setObject(1, runId);
            ps.setString(2, contractRef);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapContract(rs)) : Optional.empty();
            }
        }
    }

    private static final String SELECT_CONTRACT = """
            SELECT id, run, contract_ref, template, account, book, branch, product_code,
                   obligor_person, obligor_company, principal, limit_amount, rate, basis,
                   starts, ends, state, terms_digest, accrued_income, deferred_profit,
                   allowance_balance, written_off_principal, days_past_due, is_insider_exception,
                   reserved_limit, created_by, version
            FROM products.contract
            """;

    public static ContractView mapContract(ResultSet rs) throws SQLException {
        Date ends = rs.getDate("ends");
        return new ContractView(
                rs.getObject("id", UUID.class),
                rs.getObject("run", UUID.class),
                rs.getString("contract_ref"),
                rs.getObject("template", UUID.class),
                rs.getObject("account", UUID.class),
                Book.valueOf(rs.getString("book")),
                rs.getObject("branch", UUID.class),
                rs.getString("product_code"),
                rs.getObject("obligor_person", UUID.class),
                rs.getObject("obligor_company", UUID.class),
                rs.getLong("principal"),
                rs.getLong("limit_amount"),
                rs.getBigDecimal("rate"),
                rs.getString("basis"),
                rs.getDate("starts").toLocalDate(),
                ends == null ? null : ends.toLocalDate(),
                rs.getString("state"),
                rs.getString("terms_digest"),
                rs.getLong("accrued_income"),
                rs.getLong("deferred_profit"),
                rs.getLong("allowance_balance"),
                rs.getLong("written_off_principal"),
                rs.getInt("days_past_due"),
                rs.getBoolean("is_insider_exception"),
                rs.getLong("reserved_limit"),
                rs.getObject("created_by", UUID.class),
                rs.getLong("version"));
    }

    public static String sha256Hex(String input) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    public static ProductException mapAccounting(AccountingException ex, UUID correlationId) {
        ProductErrorCode code = switch (ex.errorCode()) {
            case INSUFFICIENT_FUNDS -> ProductErrorCode.INSUFFICIENT_FUNDS;
            case OVERDRAFT_EXCEEDED -> ProductErrorCode.OVERDRAFT_EXCEEDED;
            case PERIOD_NOT_FOUND, PERIOD_CLOSED -> ProductErrorCode.PERIOD_NOT_OPEN;
            case EFFECT_CONFLICT -> ProductErrorCode.CONFLICT;
            default -> ProductErrorCode.INVALID_STATE;
        };
        return new ProductException(code, correlationId, "accounting", ex.getMessage(), ex);
    }
}
