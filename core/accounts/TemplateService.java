package bank.accounts;

import bank.access.AccessDecision;
import bank.access.AccessDenialCode;
import bank.access.AccessDeniedException;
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
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Transaction-participating JDBC service for scoped, approved, immutable product template versions
 * (products.template_version and products.review). Enforces live F3 authorization and EG12
 * independent multi-function review (RISK, FINANCE, plus SHARIA for ISL book).
 */
public final class TemplateService {

    private final AccessService accessService;

    public TemplateService() {
        this(new AccessService());
    }

    public TemplateService(AccessService accessService) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
    }

    public TemplateVersionRecord createDraftTemplate(
            Connection conn,
            UUID runId,
            UUID templateId,
            String code,
            int revision,
            Book book,
            TemplateTerms terms,
            String rule,
            LocalDate validFrom,
            LocalDate validTo,
            UUID actorId,
            Instant asOf,
            UUID correlationId) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(templateId, "templateId");
        Objects.requireNonNull(book, "book");
        Objects.requireNonNull(terms, "terms");
        Objects.requireNonNull(validFrom, "validFrom");
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(asOf, "asOf");
        Objects.requireNonNull(correlationId, "correlationId");

        AccountJdbcSupport.requireActiveTransaction(conn, correlationId);
        AccountJdbcSupport.requireNonBlank(code, "code", correlationId);
        AccountJdbcSupport.requireNonBlank(rule, "rule", correlationId);
        if (revision <= 0) {
            throw new AccountException(
                    AccountErrorCode.INVALID_REQUEST, correlationId, "revision", "revision must be positive");
        }
        if (validTo != null && validTo.isBefore(validFrom)) {
            throw new AccountException(
                    AccountErrorCode.INVALID_REQUEST, correlationId, "validTo", "validTo cannot precede validFrom");
        }
        terms.validateForBook(book, code.trim(), correlationId);

        AccessDecision decision = accessService.requireAuthorized(conn, AccessRequest.of(
                runId,
                actorId,
                AccountPolicy.ACTION_CREATE_TEMPLATE,
                AccountPolicy.PURPOSE_PRODUCT_GOVERNANCE,
                AccountPolicy.POLICY_ORG_1,
                "TEMPLATE",
                templateId,
                null,
                AccountJdbcSupport.toAccessBook(book),
                null,
                asOf,
                correlationId,
                false));

        String termsJson = terms.toJson();
        String sql = """
                INSERT INTO products.template_version (
                    run, id, code, revision, book, terms, rule, valid_from, valid_to, status, actor, correlation
                ) VALUES (?, ?, ?, ?, ?, CAST(? AS jsonb), ?, ?, ?, 'DRAFT', ?, ?)
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, templateId);
            ps.setString(3, code.trim());
            ps.setInt(4, revision);
            ps.setString(5, book.name());
            ps.setString(6, termsJson);
            ps.setString(7, rule.trim());
            ps.setDate(8, Date.valueOf(validFrom));
            if (validTo != null) {
                ps.setDate(9, Date.valueOf(validTo));
            } else {
                ps.setNull(9, Types.DATE);
            }
            ps.setObject(10, actorId);
            ps.setObject(11, correlationId);
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw AccountException.fromSql(ex, correlationId, "createDraftTemplate");
        }

        accessService.audit().recordInTransaction(
                conn,
                runId,
                decision.actorId(),
                decision.personId(),
                null,
                AccountPolicy.ACTION_CREATE_TEMPLATE,
                "TEMPLATE",
                templateId,
                AccountPolicy.PURPOSE_PRODUCT_GOVERNANCE,
                AccountPolicy.POLICY_ORG_1,
                "ALLOW",
                "TEMPLATE_DRAFT_CREATED",
                asOf,
                correlationId,
                Map.of("code", code.trim(), "revision", revision, "book", book.name(), "rule", rule.trim()));

        return findTemplate(conn, runId, templateId, correlationId)
                .orElseThrow(() -> new AccountException(
                        AccountErrorCode.TEMPLATE_NOT_FOUND, correlationId, "templateId", "Template missing after insert"));
    }

    public TemplateReviewRecord recordReview(
            Connection conn,
            UUID runId,
            UUID reviewId,
            UUID templateId,
            ReviewFunction functionCode,
            ReviewDecision reviewDecision,
            Instant expires,
            UUID reviewerActorId,
            Instant asOf,
            UUID correlationId) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(reviewId, "reviewId");
        Objects.requireNonNull(templateId, "templateId");
        Objects.requireNonNull(functionCode, "functionCode");
        Objects.requireNonNull(reviewDecision, "reviewDecision");
        Objects.requireNonNull(reviewerActorId, "reviewerActorId");
        Objects.requireNonNull(asOf, "asOf");
        Objects.requireNonNull(correlationId, "correlationId");

        AccountJdbcSupport.requireActiveTransaction(conn, correlationId);

        TemplateVersionRecord template = lockTemplate(conn, runId, templateId, false, correlationId);
        if (template.status() != TemplateStatus.DRAFT) {
            throw new AccountException(
                    AccountErrorCode.TEMPLATE_IMMUTABLE,
                    correlationId,
                    "templateId",
                    "Template reviews can only be recorded while template is DRAFT (current=" + template.status() + ")");
        }

        AccessDecision auth = accessService.requireAuthorized(conn, AccessRequest.of(
                runId,
                reviewerActorId,
                AccountPolicy.ACTION_REVIEW_TEMPLATE,
                AccountPolicy.PURPOSE_PRODUCT_GOVERNANCE,
                AccountPolicy.POLICY_ORG_1,
                "TEMPLATE",
                templateId,
                null,
                AccountJdbcSupport.toAccessBook(template.book()),
                null,
                asOf,
                correlationId,
                false));

        UUID creatorPersonId = resolveActorPersonId(conn, runId, template.actorId());
        if (creatorPersonId != null && creatorPersonId.equals(auth.personId())) {
            accessService.audit().recordDenial(
                    conn,
                    runId,
                    auth.actorId(),
                    auth.personId(),
                    null,
                    AccountPolicy.ACTION_REVIEW_TEMPLATE,
                    "TEMPLATE",
                    templateId,
                    AccountPolicy.PURPOSE_PRODUCT_GOVERNANCE,
                    AccountPolicy.POLICY_ORG_1,
                    AccessDenialCode.SELF_APPROVAL,
                    asOf,
                    correlationId,
                    Map.of("reason", "template_creator_self_review", "functionCode", functionCode.name()));
            throw new AccessDeniedException(
                    AccessDenialCode.SELF_APPROVAL,
                    correlationId,
                    "reviewerActorId",
                    "Template creator cannot review own template across any login");
        }

        String sql = """
                INSERT INTO products.review (
                    run, id, template, function_code, reviewer, decision, expires, actor, correlation
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, reviewId);
            ps.setObject(3, templateId);
            ps.setString(4, functionCode.name());
            ps.setObject(5, auth.personId());
            ps.setString(6, reviewDecision.name());
            if (expires != null) {
                ps.setTimestamp(7, Timestamp.from(expires));
            } else {
                ps.setNull(7, Types.TIMESTAMP_WITH_TIMEZONE);
            }
            ps.setObject(8, auth.actorId());
            ps.setObject(9, correlationId);
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw AccountException.fromSql(ex, correlationId, "recordReview");
        }

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("reviewId", reviewId.toString());
        details.put("functionCode", functionCode.name());
        details.put("decision", reviewDecision.name());
        details.put("book", template.book().name());
        if (expires != null) {
            details.put("expires", expires.toString());
        }
        accessService.audit().recordInTransaction(
                conn,
                runId,
                auth.actorId(),
                auth.personId(),
                null,
                AccountPolicy.ACTION_REVIEW_TEMPLATE,
                "TEMPLATE",
                templateId,
                AccountPolicy.PURPOSE_PRODUCT_GOVERNANCE,
                AccountPolicy.POLICY_ORG_1,
                "ALLOW",
                "TEMPLATE_REVIEW_RECORDED",
                asOf,
                correlationId,
                details);

        return findReview(conn, runId, reviewId, correlationId)
                .orElseThrow(() -> new AccountException(
                        AccountErrorCode.DATABASE_ERROR, correlationId, "reviewId", "Review missing after insert"));
    }

    public TemplateVersionRecord approveTemplate(
            Connection conn,
            UUID runId,
            UUID templateId,
            long expectedVersion,
            UUID approverActorId,
            Instant asOf,
            UUID correlationId) throws SQLException {
        return transitionDraftToApprovedOrEffective(
                conn, runId, templateId, expectedVersion, TemplateStatus.APPROVED,
                AccountPolicy.ACTION_APPROVE_TEMPLATE, approverActorId, asOf, correlationId);
    }

    public TemplateVersionRecord activateTemplate(
            Connection conn,
            UUID runId,
            UUID templateId,
            long expectedVersion,
            UUID activatorActorId,
            Instant asOf,
            UUID correlationId) throws SQLException {
        return transitionDraftToApprovedOrEffective(
                conn, runId, templateId, expectedVersion, TemplateStatus.EFFECTIVE,
                AccountPolicy.ACTION_ACTIVATE_TEMPLATE, activatorActorId, asOf, correlationId);
    }

    /**
     * Convenience helper that creates a DRAFT template, records independent RISK, FINANCE,
     * and (for ISL) SHARIA reviews, and activates the template into immutable EFFECTIVE state
     * inside the caller's single JDBC transaction. Every step enforces live F3 authorization.
     */
    public TemplateVersionRecord createApprovedTemplate(
            Connection conn,
            UUID runId,
            UUID templateId,
            String code,
            int revision,
            Book book,
            TemplateTerms terms,
            String rule,
            LocalDate validFrom,
            LocalDate validTo,
            UUID creatorActorId,
            UUID riskReviewerActorId,
            UUID financeReviewerActorId,
            UUID shariaReviewerActorId,
            Instant shariaReviewExpires,
            UUID approverActorId,
            Instant asOf,
            UUID correlationId) throws SQLException {
        TemplateVersionRecord draft = createDraftTemplate(
                conn, runId, templateId, code, revision, book, terms, rule, validFrom, validTo,
                creatorActorId, asOf, correlationId);

        recordReview(conn, runId, UUID.randomUUID(), templateId, ReviewFunction.RISK,
                ReviewDecision.APPROVE, null, riskReviewerActorId, asOf, correlationId);
        recordReview(conn, runId, UUID.randomUUID(), templateId, ReviewFunction.FINANCE,
                ReviewDecision.APPROVE, null, financeReviewerActorId, asOf, correlationId);

        if (book == Book.ISL) {
            if (shariaReviewerActorId == null) {
                throw new AccountException(
                        AccountErrorCode.REVIEW_MISSING,
                        correlationId,
                        "shariaReviewerActorId",
                        "ISL product template requires an independent SHARIA reviewer under EG12");
            }
            recordReview(conn, runId, UUID.randomUUID(), templateId, ReviewFunction.SHARIA,
                    ReviewDecision.APPROVE, shariaReviewExpires, shariaReviewerActorId, asOf, correlationId);
        }

        return activateTemplate(conn, runId, templateId, draft.version(), approverActorId, asOf, correlationId);
    }

    public TemplateVersionRecord withdrawTemplate(
            Connection conn,
            UUID runId,
            UUID templateId,
            long expectedVersion,
            UUID actorId,
            Instant asOf,
            UUID correlationId) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(templateId, "templateId");
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(asOf, "asOf");
        Objects.requireNonNull(correlationId, "correlationId");

        AccountJdbcSupport.requireActiveTransaction(conn, correlationId);

        TemplateVersionRecord current = lockTemplate(conn, runId, templateId, true, correlationId);
        checkExpectedVersion(current, expectedVersion, correlationId);

        AccessDecision auth = accessService.requireAuthorized(conn, AccessRequest.of(
                runId,
                actorId,
                AccountPolicy.ACTION_WITHDRAW_TEMPLATE,
                AccountPolicy.PURPOSE_PRODUCT_GOVERNANCE,
                AccountPolicy.POLICY_ORG_1,
                "TEMPLATE",
                templateId,
                null,
                AccountJdbcSupport.toAccessBook(current.book()),
                null,
                asOf,
                correlationId,
                false));

        if (!current.status().allowsNewAccounts()) {
            throw new AccountException(
                    AccountErrorCode.INVALID_REQUEST,
                    correlationId,
                    "status",
                    "Only APPROVED or EFFECTIVE templates can be withdrawn (current=" + current.status() + ")");
        }

        TemplateVersionRecord updated = updateTemplateStatus(conn, runId, templateId, TemplateStatus.WITHDRAWN, correlationId);
        accessService.audit().recordInTransaction(
                conn,
                runId,
                auth.actorId(),
                auth.personId(),
                null,
                AccountPolicy.ACTION_WITHDRAW_TEMPLATE,
                "TEMPLATE",
                templateId,
                AccountPolicy.PURPOSE_PRODUCT_GOVERNANCE,
                AccountPolicy.POLICY_ORG_1,
                "ALLOW",
                "TEMPLATE_WITHDRAWN",
                asOf,
                correlationId,
                Map.of("previousStatus", current.status().name(), "newStatus", updated.status().name(), "version", updated.version()));
        return updated;
    }

    public TemplateVersionRecord retireTemplate(
            Connection conn,
            UUID runId,
            UUID templateId,
            long expectedVersion,
            UUID actorId,
            Instant asOf,
            UUID correlationId) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(templateId, "templateId");
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(asOf, "asOf");
        Objects.requireNonNull(correlationId, "correlationId");

        AccountJdbcSupport.requireActiveTransaction(conn, correlationId);

        TemplateVersionRecord current = lockTemplate(conn, runId, templateId, true, correlationId);
        checkExpectedVersion(current, expectedVersion, correlationId);

        AccessDecision auth = accessService.requireAuthorized(conn, AccessRequest.of(
                runId,
                actorId,
                AccountPolicy.ACTION_RETIRE_TEMPLATE,
                AccountPolicy.PURPOSE_PRODUCT_GOVERNANCE,
                AccountPolicy.POLICY_ORG_1,
                "TEMPLATE",
                templateId,
                null,
                AccountJdbcSupport.toAccessBook(current.book()),
                null,
                asOf,
                correlationId,
                false));

        if (current.status() != TemplateStatus.WITHDRAWN
                && current.status() != TemplateStatus.EFFECTIVE
                && current.status() != TemplateStatus.APPROVED) {
            throw new AccountException(
                    AccountErrorCode.INVALID_REQUEST,
                    correlationId,
                    "status",
                    "Template in status " + current.status() + " cannot be retired");
        }

        if (hasOpenAccountsUsingTemplate(conn, runId, templateId)) {
            throw new AccountException(
                    AccountErrorCode.TEMPLATE_IN_USE,
                    correlationId,
                    "templateId",
                    "Template cannot be retired while non-closed accounts reference it");
        }

        TemplateVersionRecord updated = updateTemplateStatus(conn, runId, templateId, TemplateStatus.RETIRED, correlationId);
        accessService.audit().recordInTransaction(
                conn,
                runId,
                auth.actorId(),
                auth.personId(),
                null,
                AccountPolicy.ACTION_RETIRE_TEMPLATE,
                "TEMPLATE",
                templateId,
                AccountPolicy.PURPOSE_PRODUCT_GOVERNANCE,
                AccountPolicy.POLICY_ORG_1,
                "ALLOW",
                "TEMPLATE_RETIRED",
                asOf,
                correlationId,
                Map.of("previousStatus", current.status().name(), "newStatus", updated.status().name(), "version", updated.version()));
        return updated;
    }

    public Optional<TemplateVersionRecord> findTemplate(
            Connection conn, UUID runId, UUID templateId, UUID correlationId) throws SQLException {
        String sql = """
                SELECT run, id, code, revision, book, terms::text, rule, valid_from, valid_to,
                       status, version, created_at, updated_at, actor, correlation
                FROM products.template_version
                WHERE run = ? AND id = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, templateId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapTemplate(rs, correlationId)) : Optional.empty();
            }
        }
    }

    public Optional<TemplateVersionRecord> findTemplateByCodeBookRevision(
            Connection conn, UUID runId, String code, Book book, int revision, UUID correlationId) throws SQLException {
        String sql = """
                SELECT run, id, code, revision, book, terms::text, rule, valid_from, valid_to,
                       status, version, created_at, updated_at, actor, correlation
                FROM products.template_version
                WHERE run = ? AND code = ? AND book = ? AND revision = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setString(2, code);
            ps.setString(3, book.name());
            ps.setInt(4, revision);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapTemplate(rs, correlationId)) : Optional.empty();
            }
        }
    }

    public List<TemplateReviewRecord> listReviews(Connection conn, UUID runId, UUID templateId) throws SQLException {
        String sql = """
                SELECT run, id, template, function_code, reviewer, decision, expires, created_at, actor, correlation
                FROM products.review
                WHERE run = ? AND template = ?
                ORDER BY created_at ASC, id ASC
                """;
        List<TemplateReviewRecord> rows = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, templateId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(mapReview(rs));
                }
            }
        }
        return rows;
    }

    /**
     * Validates that a template version is approved/effective, matches the requested book and
     * customer segment, covers the opened date and branch, and holds active unexpired required reviews.
     */
    TemplateVersionRecord validateTemplateForAccountOpening(
            Connection conn,
            UUID runId,
            UUID templateId,
            Book expectedBook,
            OwnerType expectedOwnerType,
            UUID branchId,
            LocalDate openedDate,
            Instant asOf,
            UUID correlationId) throws SQLException {
        TemplateVersionRecord template = findTemplate(conn, runId, templateId, correlationId)
                .orElseThrow(() -> new AccountException(
                        AccountErrorCode.TEMPLATE_NOT_FOUND, correlationId, "templateId", "Template not found in run"));

        if (!template.status().allowsNewAccounts()) {
            throw new AccountException(
                    AccountErrorCode.TEMPLATE_NOT_APPROVED,
                    correlationId,
                    "templateId",
                    "Template is not APPROVED or EFFECTIVE (status=" + template.status() + ")");
        }
        if (template.book() != expectedBook) {
            throw new AccountException(
                    AccountErrorCode.TEMPLATE_BOOK_MISMATCH,
                    correlationId,
                    "book",
                    "Account book " + expectedBook + " does not match template book " + template.book());
        }
        if (!template.isValidOn(openedDate)) {
            throw new AccountException(
                    AccountErrorCode.TEMPLATE_EXPIRED,
                    correlationId,
                    "opened",
                    "Account opened date " + openedDate + " is outside template validity window");
        }
        if (template.terms().ownerType() != expectedOwnerType) {
            throw new AccountException(
                    AccountErrorCode.TEMPLATE_SEGMENT_MISMATCH,
                    correlationId,
                    "templateId",
                    "Template ownerType " + template.terms().ownerType() + " does not match " + expectedOwnerType);
        }
        if (!template.terms().isBranchEligible(branchId)) {
            throw new AccountException(
                    AccountErrorCode.TEMPLATE_BRANCH_INELIGIBLE,
                    correlationId,
                    "branchId",
                    "Branch is not eligible under template version terms");
        }

        verifyRequiredReviews(conn, runId, template, asOf, correlationId);
        return template;
    }

    private TemplateVersionRecord transitionDraftToApprovedOrEffective(
            Connection conn,
            UUID runId,
            UUID templateId,
            long expectedVersion,
            TemplateStatus targetStatus,
            String action,
            UUID actorId,
            Instant asOf,
            UUID correlationId) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(templateId, "templateId");
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(asOf, "asOf");
        Objects.requireNonNull(correlationId, "correlationId");

        AccountJdbcSupport.requireActiveTransaction(conn, correlationId);

        TemplateVersionRecord current = lockTemplate(conn, runId, templateId, true, correlationId);
        checkExpectedVersion(current, expectedVersion, correlationId);

        AccessDecision auth = accessService.requireAuthorized(conn, AccessRequest.of(
                runId,
                actorId,
                action,
                AccountPolicy.PURPOSE_PRODUCT_GOVERNANCE,
                AccountPolicy.POLICY_ORG_1,
                "TEMPLATE",
                templateId,
                null,
                AccountJdbcSupport.toAccessBook(current.book()),
                null,
                asOf,
                correlationId,
                false));

        if (targetStatus == TemplateStatus.APPROVED && current.status() != TemplateStatus.DRAFT) {
            throw new AccountException(
                    AccountErrorCode.INVALID_REQUEST,
                    correlationId,
                    "status",
                    "Only DRAFT templates can be approved (current=" + current.status() + ")");
        }
        if (targetStatus == TemplateStatus.EFFECTIVE
                && current.status() != TemplateStatus.DRAFT
                && current.status() != TemplateStatus.APPROVED) {
            throw new AccountException(
                    AccountErrorCode.INVALID_REQUEST,
                    correlationId,
                    "status",
                    "Only DRAFT or APPROVED templates can be activated (current=" + current.status() + ")");
        }

        UUID creatorPersonId = resolveActorPersonId(conn, runId, current.actorId());
        if (creatorPersonId != null && creatorPersonId.equals(auth.personId())) {
            accessService.audit().recordDenial(
                    conn,
                    runId,
                    auth.actorId(),
                    auth.personId(),
                    null,
                    action,
                    "TEMPLATE",
                    templateId,
                    AccountPolicy.PURPOSE_PRODUCT_GOVERNANCE,
                    AccountPolicy.POLICY_ORG_1,
                    AccessDenialCode.SELF_APPROVAL,
                    asOf,
                    correlationId,
                    Map.of("reason", "template_creator_self_approval"));
            throw new AccessDeniedException(
                    AccessDenialCode.SELF_APPROVAL,
                    correlationId,
                    "approverActorId",
                    "Template creator cannot approve or activate own template across any login");
        }

        verifyRequiredReviews(conn, runId, current, asOf, correlationId);

        TemplateVersionRecord updated = updateTemplateStatus(conn, runId, templateId, targetStatus, correlationId);
        accessService.audit().recordInTransaction(
                conn,
                runId,
                auth.actorId(),
                auth.personId(),
                null,
                action,
                "TEMPLATE",
                templateId,
                AccountPolicy.PURPOSE_PRODUCT_GOVERNANCE,
                AccountPolicy.POLICY_ORG_1,
                "ALLOW",
                targetStatus == TemplateStatus.EFFECTIVE ? "TEMPLATE_ACTIVATED" : "TEMPLATE_APPROVED",
                asOf,
                correlationId,
                Map.of(
                        "previousStatus", current.status().name(),
                        "newStatus", updated.status().name(),
                        "book", updated.book().name(),
                        "version", updated.version()));
        return updated;
    }

    private void verifyRequiredReviews(
            Connection conn,
            UUID runId,
            TemplateVersionRecord template,
            Instant asOf,
            UUID correlationId) throws SQLException {
        List<TemplateReviewRecord> reviews = listReviews(conn, runId, template.id());
        Map<ReviewFunction, List<TemplateReviewRecord>> byFunction = new EnumMap<>(ReviewFunction.class);
        for (TemplateReviewRecord r : reviews) {
            if (r.decision() == ReviewDecision.REJECT) {
                throw new AccountException(
                        AccountErrorCode.REVIEW_REJECTED,
                        correlationId,
                        "reviews",
                        "Template has a REJECT review for function " + r.functionCode());
            }
            byFunction.computeIfAbsent(r.functionCode(), k -> new ArrayList<>()).add(r);
        }

        List<ReviewFunction> required = template.book() == Book.ISL
                ? List.of(ReviewFunction.RISK, ReviewFunction.FINANCE, ReviewFunction.SHARIA)
                : List.of(ReviewFunction.RISK, ReviewFunction.FINANCE);

        Set<UUID> distinctReviewers = new HashSet<>();
        for (ReviewFunction fn : required) {
            List<TemplateReviewRecord> fnReviews = byFunction.getOrDefault(fn, List.of());
            if (fnReviews.isEmpty()) {
                throw new AccountException(
                        AccountErrorCode.REVIEW_MISSING,
                        correlationId,
                        "reviews",
                        "Missing required independent " + fn + " approval for template");
            }
            TemplateReviewRecord validApproval = null;
            for (TemplateReviewRecord r : fnReviews) {
                if (!r.isExpiredAt(asOf)) {
                    validApproval = r;
                    break;
                }
            }
            if (validApproval == null) {
                throw new AccountException(
                        AccountErrorCode.REVIEW_EXPIRED,
                        correlationId,
                        "reviews",
                        "Required " + fn + " review approval has expired");
            }
            if (!distinctReviewers.add(validApproval.reviewerPersonId())) {
                throw new AccountException(
                        AccountErrorCode.INVALID_REQUEST,
                        correlationId,
                        "reviews",
                        "Independent review functions must be approved by distinct reviewers");
            }
        }
    }

    private TemplateVersionRecord lockTemplate(
            Connection conn, UUID runId, UUID templateId, boolean exclusive, UUID correlationId) throws SQLException {
        String sql = """
                SELECT run, id, code, revision, book, terms::text, rule, valid_from, valid_to,
                       status, version, created_at, updated_at, actor, correlation
                FROM products.template_version
                WHERE run = ? AND id = ?
                """ + (exclusive ? " FOR UPDATE" : " FOR SHARE");
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, templateId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new AccountException(
                            AccountErrorCode.TEMPLATE_NOT_FOUND, correlationId, "templateId", "Template not found in run");
                }
                return mapTemplate(rs, correlationId);
            }
        }
    }

    private TemplateVersionRecord updateTemplateStatus(
            Connection conn, UUID runId, UUID templateId, TemplateStatus newStatus, UUID correlationId) throws SQLException {
        String sql = """
                UPDATE products.template_version
                SET status = ?, version = version + 1, updated_at = now()
                WHERE run = ? AND id = ?
                RETURNING run, id, code, revision, book, terms::text, rule, valid_from, valid_to,
                          status, version, created_at, updated_at, actor, correlation
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, newStatus.name());
            ps.setObject(2, runId);
            ps.setObject(3, templateId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new AccountException(
                            AccountErrorCode.TEMPLATE_NOT_FOUND, correlationId, "templateId", "Template not found during update");
                }
                return mapTemplate(rs, correlationId);
            }
        } catch (SQLException ex) {
            throw AccountException.fromSql(ex, correlationId, "updateTemplateStatus");
        }
    }

    private boolean hasOpenAccountsUsingTemplate(Connection conn, UUID runId, UUID templateId) throws SQLException {
        String sql = """
                SELECT 1
                FROM accounts.account
                WHERE run = ? AND template = ? AND status <> 'CLOSED'
                LIMIT 1
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, templateId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private Optional<TemplateReviewRecord> findReview(
            Connection conn, UUID runId, UUID reviewId, UUID correlationId) throws SQLException {
        String sql = """
                SELECT run, id, template, function_code, reviewer, decision, expires, created_at, actor, correlation
                FROM products.review
                WHERE run = ? AND id = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, reviewId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapReview(rs)) : Optional.empty();
            }
        }
    }

    private UUID resolveActorPersonId(Connection conn, UUID runId, UUID actorId) throws SQLException {
        Optional<ScopedPrincipal> principal = accessService.organization().resolveActorById(conn, runId, actorId, null);
        return principal.map(ScopedPrincipal::personId).orElse(null);
    }

    private static void checkExpectedVersion(TemplateVersionRecord current, long expectedVersion, UUID correlationId) {
        if (current.version() != expectedVersion) {
            throw new AccountException(
                    AccountErrorCode.STALE_VERSION,
                    correlationId,
                    "version",
                    "Template version mismatch: expected " + expectedVersion + " but found " + current.version());
        }
    }

    private static TemplateVersionRecord mapTemplate(ResultSet rs, UUID correlationId) throws SQLException {
        String rawTerms = rs.getString(6);
        Date validTo = rs.getDate(9);
        return new TemplateVersionRecord(
                rs.getObject(1, UUID.class),
                rs.getObject(2, UUID.class),
                rs.getString(3),
                rs.getInt(4),
                Book.valueOf(rs.getString(5)),
                TemplateTerms.fromJson(rawTerms, correlationId),
                rawTerms,
                rs.getString(7),
                rs.getDate(8).toLocalDate(),
                validTo != null ? validTo.toLocalDate() : null,
                TemplateStatus.valueOf(rs.getString(10)),
                rs.getLong(11),
                rs.getTimestamp(12).toInstant(),
                rs.getTimestamp(13).toInstant(),
                rs.getObject(14, UUID.class),
                rs.getObject(15, UUID.class));
    }

    private static TemplateReviewRecord mapReview(ResultSet rs) throws SQLException {
        Timestamp expires = rs.getTimestamp(7);
        return new TemplateReviewRecord(
                rs.getObject(1, UUID.class),
                rs.getObject(2, UUID.class),
                rs.getObject(3, UUID.class),
                ReviewFunction.valueOf(rs.getString(4)),
                rs.getObject(5, UUID.class),
                ReviewDecision.valueOf(rs.getString(6)),
                expires != null ? expires.toInstant() : null,
                rs.getTimestamp(8).toInstant(),
                rs.getObject(9, UUID.class),
                rs.getObject(10, UUID.class));
    }
}
