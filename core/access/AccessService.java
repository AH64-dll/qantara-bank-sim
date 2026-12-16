package bank.access;

import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Transaction-participating authorization, delegation, mandate, signatory approval,
 * case scoping and governance independence service for F3 and D1.
 *
 * Every database operation accepts a caller-owned {@link Connection} so D1 can compose
 * authorization, approval recording, and limit reservation atomically with payment/ledger writes.
 * When constructed with an autonomous {@link ConnectionSupplier}, denial audit events are committed
 * independently so denial evidence survives business transaction rollbacks.
 */
public final class AccessService {

    private static final ZoneId CAIRO_ZONE = ZoneId.of("Africa/Cairo");
    private static final String SQLSTATE_UNIQUE_VIOLATION = "23505";

    private final OrganizationService org;
    private final AuditRecorder audit;

    public AccessService() {
        this(new OrganizationService(), new AuditRecorder());
    }

    public AccessService(ConnectionSupplier autonomousAuditConnectionSupplier) {
        this(new OrganizationService(), new AuditRecorder(autonomousAuditConnectionSupplier));
    }

    public AccessService(OrganizationService org, AuditRecorder audit) {
        this.org = Objects.requireNonNull(org, "org");
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    public OrganizationService organization() {
        return org;
    }

    public AuditRecorder audit() {
        return audit;
    }

    /**
     * Resolves an OIDC subject within a simulation run to its active actor and stable person.
     */
    public ScopedPrincipal authenticateSubject(
            Connection conn,
            UUID runId,
            String subject,
            String sessionId,
            Instant at,
            UUID correlationId) throws SQLException {
        Optional<ScopedPrincipal> opt = org.resolveActorBySubject(conn, runId, subject, sessionId);
        if (opt.isEmpty()) {
            audit.recordDenial(conn, runId, null, null, "unmapped-subject",
                    "AUTHENTICATE", "ACTOR", runId, "SESSION_AUTH", AccessPolicy.POLICY_ORG_1,
                    AccessDenialCode.ACTOR_NOT_FOUND, at, correlationId, Map.of("reason", "subject_unmapped"));
            throw new AccessDeniedException(
                    AccessDenialCode.ACTOR_NOT_FOUND, correlationId, "subject", "Actor not found in run");
        }
        ScopedPrincipal principal = opt.get();
        if (!"ACTIVE".equals(principal.actorStatus())) {
            audit.recordDenial(conn, runId, principal.actorId(), principal.personId(), null,
                    "AUTHENTICATE", "ACTOR", principal.actorId(), "SESSION_AUTH", AccessPolicy.POLICY_ORG_1,
                    AccessDenialCode.ACTOR_INACTIVE, at, correlationId, Map.of("actorStatus", principal.actorStatus()));
            throw new AccessDeniedException(
                    AccessDenialCode.ACTOR_INACTIVE, correlationId, "actor", "Actor is not active");
        }
        if (principal.kind() == ActorKind.HUMAN && !"ACTIVE".equals(principal.personStatus())) {
            audit.recordDenial(conn, runId, principal.actorId(), principal.personId(), null,
                    "AUTHENTICATE", "PERSON", principal.personId(), "SESSION_AUTH", AccessPolicy.POLICY_ORG_1,
                    AccessDenialCode.PERSON_INACTIVE, at, correlationId, Map.of("personStatus", String.valueOf(principal.personStatus())));
            throw new AccessDeniedException(
                    AccessDenialCode.PERSON_INACTIVE, correlationId, "person", "Person is not active");
        }
        return principal;
    }

    /**
     * Verifies a Keycloak EdDSA/ES256/ES384 bearer token and resolves its subject against live PostgreSQL tables.
     */
    public ScopedPrincipal authenticateBearerToken(
            Connection conn,
            UUID runId,
            String bearerToken,
            OidcTokenVerifier verifier,
            Instant now,
            UUID correlationId) throws SQLException {
        VerifiedToken token;
        try {
            token = verifier.verify(bearerToken, now, correlationId);
        } catch (AccessDeniedException ex) {
            audit.recordDenial(conn, runId, null, null, "bearer-rejected",
                    "AUTHENTICATE", "SESSION", runId, "SESSION_AUTH", AccessPolicy.POLICY_ORG_1,
                    ex.code(), now, correlationId, Map.of("error", ex.getMessage()));
            throw ex;
        }
        return authenticateSubject(conn, runId, token.subject(), token.sessionId(), now, correlationId);
    }

    /**
     * Resolves a previously verified session from the verifier cache, always re-checking live PostgreSQL status.
     */
    public ScopedPrincipal authenticateCachedSession(
            Connection conn,
            UUID runId,
            String sessionId,
            OidcTokenVerifier verifier,
            Instant now,
            UUID correlationId) throws SQLException {
        VerifiedToken cached = verifier.getCachedSession(sessionId, now);
        if (cached == null) {
            audit.recordDenial(conn, runId, null, null, "session-missing",
                    "AUTHENTICATE", "SESSION", runId, "SESSION_AUTH", AccessPolicy.POLICY_ORG_1,
                    AccessDenialCode.UNAUTHENTICATED, now, correlationId, Map.of("reason", "session_expired_or_evicted"));
            throw new AccessDeniedException(
                    AccessDenialCode.UNAUTHENTICATED, correlationId, "session", "Session expired or unknown");
        }
        return authenticateSubject(conn, runId, cached.subject(), cached.sessionId(), now, correlationId);
    }

    /**
     * Issues a new top-level role grant after verifying canonical role, active distinct parties,
     * and overlapping authority conflict-of-interest rules.
     */
    public RoleGrantRecord issueRoleGrant(Connection conn, RoleGrantSpec spec) throws SQLException {
        Map<UUID, String> statuses = lockAndLoadPersonStatuses(
                conn, spec.runId(), spec.personId(), spec.issuerPersonId(), spec.reviewerPersonId());
        validateGrantSpecAndParties(conn, spec, statuses, "GRANT_ISSUE");
        checkGrantConflicts(conn, spec, "GRANT_ISSUE");

        String sql = """
                INSERT INTO organization.role_grant (
                    run, id, person, role, action, purpose, policy, effect,
                    scope_kind, branch, book, object_ref, ceiling, daily_cap,
                    can_delegate, delegation_ceiling, delegated_from,
                    effective, until, revoked, issuer, reviewer, correlation
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, ?, NULL, ?, ?, ?)
                """;
        insertGrantRow(conn, sql, spec, null);
        audit.recordInTransaction(conn, spec.runId(), null, spec.issuerPersonId(), null,
                "GRANT_ISSUE", "ROLE_GRANT", spec.grantId(), spec.purpose(), spec.policy(),
                "ALLOW", "GRANT_ISSUED", spec.effective(), spec.correlationId(),
                Map.of("role", spec.role(), "action", spec.action(), "scopeKind", spec.scopeKind().name()));
        return findRoleGrant(conn, spec.runId(), spec.grantId()).orElseThrow();
    }

    /**
     * Delegates an existing grant to another person with equal or narrower scope, time window and ceilings.
     */
    public RoleGrantRecord delegateRoleGrant(
            Connection conn, UUID parentGrantId, RoleGrantSpec childSpec) throws SQLException {
        Map<UUID, String> statuses = lockAndLoadPersonStatuses(
                conn, childSpec.runId(), childSpec.personId(), childSpec.issuerPersonId(), childSpec.reviewerPersonId());
        validateGrantSpecAndParties(conn, childSpec, statuses, "GRANT_DELEGATE");

        // Lock parent grant row to serialize concurrent revocation vs delegation.
        Optional<RoleGrantRecord> parentOpt = lockRoleGrant(conn, childSpec.runId(), parentGrantId);
        if (parentOpt.isEmpty()) {
            denyAndThrow(conn, childSpec.runId(), null, childSpec.issuerPersonId(), "GRANT_DELEGATE",
                    "ROLE_GRANT", parentGrantId, childSpec.purpose(), childSpec.policy(),
                    AccessDenialCode.INVALID_DELEGATION, childSpec.effective(), childSpec.correlationId(),
                    "delegatedFrom", "Parent grant not found in run");
        }
        RoleGrantRecord parent = parentOpt.get();

        // Verify entire ancestor chain is active and unrevoked at childSpec.effective().
        ChainStatus chainStatus = inspectDelegationChain(conn, childSpec.runId(), parentGrantId, childSpec.effective());
        if (!chainStatus.valid()) {
            AccessDenialCode code = chainStatus.revoked()
                    ? AccessDenialCode.PARENT_DELEGATION_INVALID
                    : AccessDenialCode.GRANT_EXPIRED;
            denyAndThrow(conn, childSpec.runId(), null, childSpec.issuerPersonId(), "GRANT_DELEGATE",
                    "ROLE_GRANT", parentGrantId, childSpec.purpose(), childSpec.policy(),
                    code, childSpec.effective(), childSpec.correlationId(),
                    "delegatedFrom", "Parent delegation chain is not active");
        }
        if (parent.effect() != GrantEffect.ALLOW || !parent.canDelegate()) {
            denyAndThrow(conn, childSpec.runId(), null, childSpec.issuerPersonId(), "GRANT_DELEGATE",
                    "ROLE_GRANT", parentGrantId, childSpec.purpose(), childSpec.policy(),
                    AccessDenialCode.INVALID_DELEGATION, childSpec.effective(), childSpec.correlationId(),
                    "delegatedFrom", "Parent grant is not delegable");
        }
        if (!parent.personId().equals(childSpec.issuerPersonId())) {
            denyAndThrow(conn, childSpec.runId(), null, childSpec.issuerPersonId(), "GRANT_DELEGATE",
                    "ROLE_GRANT", parentGrantId, childSpec.purpose(), childSpec.policy(),
                    AccessDenialCode.INVALID_DELEGATION, childSpec.effective(), childSpec.correlationId(),
                    "issuer", "Delegator must hold the parent grant");
        }
        if (!parent.action().equals(childSpec.action())
                || !parent.purpose().equals(childSpec.purpose())
                || !parent.policy().equals(childSpec.policy())) {
            denyAndThrow(conn, childSpec.runId(), null, childSpec.issuerPersonId(), "GRANT_DELEGATE",
                    "ROLE_GRANT", parentGrantId, childSpec.purpose(), childSpec.policy(),
                    AccessDenialCode.INVALID_DELEGATION, childSpec.effective(), childSpec.correlationId(),
                    "scope", "Delegated grant must match parent action, purpose and policy");
        }
        if (childSpec.effective().isBefore(parent.effective())
                || (parent.until() != null && (childSpec.until() == null || childSpec.until().isAfter(parent.until())))) {
            denyAndThrow(conn, childSpec.runId(), null, childSpec.issuerPersonId(), "GRANT_DELEGATE",
                    "ROLE_GRANT", parentGrantId, childSpec.purpose(), childSpec.policy(),
                    AccessDenialCode.INVALID_DELEGATION, childSpec.effective(), childSpec.correlationId(),
                    "window", "Delegated time window exceeds parent grant");
        }
        if (!AccessPolicy.isScopeNarrowerOrEqual(parent, childSpec)) {
            denyAndThrow(conn, childSpec.runId(), null, childSpec.issuerPersonId(), "GRANT_DELEGATE",
                    "ROLE_GRANT", parentGrantId, childSpec.purpose(), childSpec.policy(),
                    AccessDenialCode.INVALID_DELEGATION, childSpec.effective(), childSpec.correlationId(),
                    "scope", "Delegated scope cannot widen parent scope");
        }
        Long parentEffCeiling = parent.delegationCeilingPiastres() != null
                ? parent.delegationCeilingPiastres()
                : parent.ceilingPiastres();
        if (parentEffCeiling != null
                && (childSpec.ceilingPiastres() == null || childSpec.ceilingPiastres() > parentEffCeiling)) {
            denyAndThrow(conn, childSpec.runId(), null, childSpec.issuerPersonId(), "GRANT_DELEGATE",
                    "ROLE_GRANT", parentGrantId, childSpec.purpose(), childSpec.policy(),
                    AccessDenialCode.INVALID_DELEGATION, childSpec.effective(), childSpec.correlationId(),
                    "ceiling", "Delegated ceiling exceeds parent delegation ceiling");
        }
        if (parent.dailyCapPiastres() != null
                && (childSpec.dailyCapPiastres() == null || childSpec.dailyCapPiastres() > parent.dailyCapPiastres())) {
            denyAndThrow(conn, childSpec.runId(), null, childSpec.issuerPersonId(), "GRANT_DELEGATE",
                    "ROLE_GRANT", parentGrantId, childSpec.purpose(), childSpec.policy(),
                    AccessDenialCode.INVALID_DELEGATION, childSpec.effective(), childSpec.correlationId(),
                    "dailyCap", "Delegated daily cap exceeds parent daily cap");
        }

        checkGrantConflicts(conn, childSpec, "GRANT_DELEGATE");

        String sql = """
                INSERT INTO organization.role_grant (
                    run, id, person, role, action, purpose, policy, effect,
                    scope_kind, branch, book, object_ref, ceiling, daily_cap,
                    can_delegate, delegation_ceiling, delegated_from,
                    effective, until, revoked, issuer, reviewer, correlation
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, ?, ?)
                """;
        insertGrantRow(conn, sql, childSpec, parentGrantId);
        audit.recordInTransaction(conn, childSpec.runId(), null, childSpec.issuerPersonId(), null,
                "GRANT_DELEGATE", "ROLE_GRANT", childSpec.grantId(), childSpec.purpose(), childSpec.policy(),
                "ALLOW", "GRANT_DELEGATED", childSpec.effective(), childSpec.correlationId(),
                Map.of("parentGrantId", parentGrantId.toString(), "role", childSpec.role()));
        return findRoleGrant(conn, childSpec.runId(), childSpec.grantId()).orElseThrow();
    }

    /**
     * Revokes a role grant. Because authorization always walks the live delegation chain,
     * revoking a parent grant immediately invalidates all descendant delegated grants.
     */
    public void revokeRoleGrant(
            Connection conn,
            UUID runId,
            UUID grantId,
            UUID revokerActorId,
            Instant revokedAt,
            UUID correlationId) throws SQLException {
        ScopedPrincipal revoker = requireActiveRevoker(
                conn, runId, revokerActorId, "GRANT_REVOKE", "ROLE_GRANT", grantId,
                "ACCESS_GOVERNANCE", revokedAt, correlationId);

        UUID reviewerPersonId = null;
        Instant alreadyRevoked = null;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT reviewer, revoked
                FROM organization.role_grant
                WHERE run = ? AND id = ?
                FOR NO KEY UPDATE
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, grantId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    reviewerPersonId = rs.getObject(1, UUID.class);
                    Timestamp ts = rs.getTimestamp(2);
                    alreadyRevoked = ts != null ? ts.toInstant() : null;
                }
            }
        }
        if (reviewerPersonId == null || !reviewerPersonId.equals(revoker.personId())) {
            denyAndThrow(conn, runId, revoker.actorId(), revoker.personId(), "GRANT_REVOKE",
                    "ROLE_GRANT", grantId, "ACCESS_GOVERNANCE", AccessPolicy.POLICY_ORG_1,
                    AccessDenialCode.NO_ACTIVE_GRANT, revokedAt, correlationId,
                    "actor", "Independent reviewer required");
        }
        if (alreadyRevoked != null) {
            denyAndThrow(conn, runId, revoker.actorId(), revoker.personId(), "GRANT_REVOKE",
                    "ROLE_GRANT", grantId, "ACCESS_GOVERNANCE", AccessPolicy.POLICY_ORG_1,
                    AccessDenialCode.GRANT_REVOKED, revokedAt, correlationId,
                    "grantId", "Grant not found or already revoked");
        }
        String sql = """
                UPDATE organization.role_grant
                SET revoked = ?, version = version + 1, updated_at = now()
                WHERE run = ? AND id = ? AND revoked IS NULL
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setTimestamp(1, Timestamp.from(revokedAt));
            ps.setObject(2, runId);
            ps.setObject(3, grantId);
            if (ps.executeUpdate() != 1) {
                denyAndThrow(conn, runId, revoker.actorId(), revoker.personId(), "GRANT_REVOKE",
                        "ROLE_GRANT", grantId, "ACCESS_GOVERNANCE", AccessPolicy.POLICY_ORG_1,
                        AccessDenialCode.GRANT_REVOKED, revokedAt, correlationId,
                        "grantId", "Grant not found or already revoked");
            }
        }
        audit.recordInTransaction(conn, runId,
                revoker.actorId(),
                revoker.personId(),
                null, "GRANT_REVOKE", "ROLE_GRANT", grantId,
                "ACCESS_GOVERNANCE", AccessPolicy.POLICY_ORG_1,
                "ALLOW", "GRANT_REVOKED", revokedAt, correlationId,
                Map.of("grantId", grantId.toString()));
    }

    public MandateRecord issueMandate(Connection conn, MandateSpec spec) throws SQLException {
        Map<UUID, String> statuses = lockAndLoadPersonStatuses(
                conn, spec.runId(), spec.personId(), spec.verifiedByPersonId());
        UUID auditPerson = statuses.containsKey(spec.personId()) ? spec.personId() : null;
        if (spec.personId().equals(spec.verifiedByPersonId())) {
            denyAndThrowWithSubject(conn, spec.runId(), null, auditPerson,
                    auditPerson == null ? spec.personId().toString() : null, "MANDATE_ISSUE",
                    "MANDATE", spec.mandateId(), "MANDATE_GOVERNANCE", spec.policy(),
                    AccessDenialCode.SELF_APPROVAL, spec.effective(), spec.correlationId(),
                    "verifiedBy", "Mandate verifier must be distinct from signatory");
        }
        requireActiveParty(conn, spec.runId(), statuses, spec.personId(), "MANDATE_ISSUE",
                "MANDATE", spec.mandateId(), "MANDATE_GOVERNANCE", spec.policy(),
                spec.effective(), spec.correlationId(), "person", "Signatory person is not active");
        requireActiveParty(conn, spec.runId(), statuses, spec.verifiedByPersonId(), "MANDATE_ISSUE",
                "MANDATE", spec.mandateId(), "MANDATE_GOVERNANCE", spec.policy(),
                spec.effective(), spec.correlationId(), "verifiedBy", "Mandate verifier person is not active");
        if (spec.until() != null && !spec.until().isAfter(spec.effective())) {
            denyAndThrow(conn, spec.runId(), null, spec.verifiedByPersonId(), "MANDATE_ISSUE",
                    "MANDATE", spec.mandateId(), "MANDATE_GOVERNANCE", spec.policy(),
                    AccessDenialCode.INVALID_INPUT, spec.effective(), spec.correlationId(),
                    "window", "Mandate expiry must be after effective time");
        }

        OrganizationService.OverlappingAuthority existing = OrganizationService.loadOverlappingAuthority(
                conn, spec.runId(), spec.personId(), spec.effective(), spec.until());
        if (AccessPolicy.hasUnknownRole(existing.roles())) {
            denyAndThrow(conn, spec.runId(), null, spec.personId(), "MANDATE_ISSUE",
                    "MANDATE", spec.mandateId(), "MANDATE_GOVERNANCE", spec.policy(),
                    AccessDenialCode.INVALID_INPUT, spec.effective(), spec.correlationId(),
                    "role", "Signatory holds an unknown or non-canonical role");
        }
        if (AccessPolicy.hasPrivilegedNonPaymentRole(existing.roles())
                || AccessPolicy.hasAnyRoleConflict(existing.roles())
                || AccessPolicy.isActionProhibitedForRoles(spec.action(), "CORPORATE_PAYMENTS", existing.roles())) {
            denyAndThrow(conn, spec.runId(), null, spec.personId(), "MANDATE_ISSUE",
                    "MANDATE", spec.mandateId(), "MANDATE_GOVERNANCE", spec.policy(),
                    AccessDenialCode.CONFLICT_OF_INTEREST, spec.effective(), spec.correlationId(),
                    "role", "Conflicting or privileged role prohibits signatory mandate");
        }

        String sql = """
                INSERT INTO organization.mandate (
                    run, id, company, person, account, book, action, policy,
                    min_amount, ceiling, quorum, daily_cap, effective, until, revoked,
                    verified_by, correlation
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, ?)
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, spec.runId());
            ps.setObject(2, spec.mandateId());
            ps.setObject(3, spec.companyId());
            ps.setObject(4, spec.personId());
            ps.setObject(5, spec.accountId());
            ps.setString(6, spec.book().name());
            ps.setString(7, spec.action());
            ps.setString(8, spec.policy());
            ps.setLong(9, spec.minAmountPiastres());
            ps.setLong(10, spec.ceilingPiastres());
            ps.setInt(11, spec.quorum());
            if (spec.dailyCapPiastres() != null) {
                ps.setLong(12, spec.dailyCapPiastres());
            } else {
                ps.setNull(12, Types.BIGINT);
            }
            ps.setTimestamp(13, Timestamp.from(spec.effective()));
            if (spec.until() != null) {
                ps.setTimestamp(14, Timestamp.from(spec.until()));
            } else {
                ps.setNull(14, Types.TIMESTAMP_WITH_TIMEZONE);
            }
            ps.setObject(15, spec.verifiedByPersonId());
            ps.setObject(16, spec.correlationId());
            ps.executeUpdate();
        }
        audit.recordInTransaction(conn, spec.runId(), null, spec.verifiedByPersonId(), null,
                "MANDATE_ISSUE", "MANDATE", spec.mandateId(), "MANDATE_GOVERNANCE", spec.policy(),
                "ALLOW", "MANDATE_ISSUED", spec.effective(), spec.correlationId(),
                Map.of("action", spec.action(), "book", spec.book().name(), "quorum", spec.quorum()));
        return findMandate(conn, spec.runId(), spec.mandateId()).orElseThrow();
    }

    public void revokeMandate(
            Connection conn,
            UUID runId,
            UUID mandateId,
            UUID revokerActorId,
            Instant revokedAt,
            UUID correlationId) throws SQLException {
        ScopedPrincipal revoker = requireActiveRevoker(
                conn, runId, revokerActorId, "MANDATE_REVOKE", "MANDATE", mandateId,
                "MANDATE_GOVERNANCE", revokedAt, correlationId);

        UUID verifiedByPersonId = null;
        Instant alreadyRevoked = null;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT verified_by, revoked
                FROM organization.mandate
                WHERE run = ? AND id = ?
                FOR NO KEY UPDATE
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, mandateId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    verifiedByPersonId = rs.getObject(1, UUID.class);
                    Timestamp ts = rs.getTimestamp(2);
                    alreadyRevoked = ts != null ? ts.toInstant() : null;
                }
            }
        }
        if (verifiedByPersonId == null || !verifiedByPersonId.equals(revoker.personId())) {
            denyAndThrow(conn, runId, revoker.actorId(), revoker.personId(), "MANDATE_REVOKE",
                    "MANDATE", mandateId, "MANDATE_GOVERNANCE", AccessPolicy.POLICY_ORG_1,
                    AccessDenialCode.NO_ACTIVE_GRANT, revokedAt, correlationId,
                    "actor", "Independent reviewer required");
        }
        if (alreadyRevoked != null) {
            denyAndThrow(conn, runId, revoker.actorId(), revoker.personId(), "MANDATE_REVOKE",
                    "MANDATE", mandateId, "MANDATE_GOVERNANCE", AccessPolicy.POLICY_ORG_1,
                    AccessDenialCode.MANDATE_REVOKED, revokedAt, correlationId,
                    "mandateId", "Mandate not found or already revoked");
        }
        String sql = """
                UPDATE organization.mandate
                SET revoked = ?, version = version + 1, updated_at = now()
                WHERE run = ? AND id = ? AND revoked IS NULL
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setTimestamp(1, Timestamp.from(revokedAt));
            ps.setObject(2, runId);
            ps.setObject(3, mandateId);
            if (ps.executeUpdate() != 1) {
                denyAndThrow(conn, runId, revoker.actorId(), revoker.personId(), "MANDATE_REVOKE",
                        "MANDATE", mandateId, "MANDATE_GOVERNANCE", AccessPolicy.POLICY_ORG_1,
                        AccessDenialCode.MANDATE_REVOKED, revokedAt, correlationId,
                        "mandateId", "Mandate not found or already revoked");
            }
        }
        audit.recordInTransaction(conn, runId,
                revoker.actorId(),
                revoker.personId(),
                null, "MANDATE_REVOKE", "MANDATE", mandateId,
                "MANDATE_GOVERNANCE", AccessPolicy.POLICY_ORG_1,
                "ALLOW", "MANDATE_REVOKED", revokedAt, correlationId,
                Map.of("mandateId", mandateId.toString()));
    }

    /**
     * Evaluates a default-deny live authorization request against PostgreSQL grants,
     * delegation ancestor chains, explicit denials, time windows, ceilings and conflicts.
     */
    public AccessDecision authorize(Connection conn, AccessRequest req) throws SQLException {
        return authorize(conn, req, true);
    }

    private AccessDecision authorize(Connection conn, AccessRequest req, boolean checkRemainingBudget) throws SQLException {
        lockAuthority(conn, req.runId(), req.actorId());
        Optional<ScopedPrincipal> optPrincipal = org.resolveActorById(conn, req.runId(), req.actorId(), null);
        if (optPrincipal.isEmpty()) {
            UUID auditId = audit.recordDenial(conn, req.runId(), null, null, req.actorId().toString(),
                    req.action(), req.resourceType(), req.resourceId(), req.purpose(), req.policy(),
                    AccessDenialCode.ACTOR_NOT_FOUND, req.asOf(), req.correlationId(),
                    Map.of("reason", "actor_missing_in_run"));
            return new AccessDecision(false, AccessDenialCode.ACTOR_NOT_FOUND, null, null,
                    req.actorId(), req.policy(), auditId, "Actor not found in run");
        }
        ScopedPrincipal principal = optPrincipal.get();
        if (!"ACTIVE".equals(principal.actorStatus())) {
            UUID auditId = audit.recordDenial(conn, req.runId(), principal.actorId(), principal.personId(), null,
                    req.action(), req.resourceType(), req.resourceId(), req.purpose(), req.policy(),
                    AccessDenialCode.ACTOR_INACTIVE, req.asOf(), req.correlationId(),
                    Map.of("actorStatus", principal.actorStatus()));
            return new AccessDecision(false, AccessDenialCode.ACTOR_INACTIVE, null, principal.personId(),
                    principal.actorId(), req.policy(), auditId, "Actor is not active");
        }
        if (principal.personId() == null) {
            UUID auditId = audit.recordDenial(conn, req.runId(), principal.actorId(), null, null,
                    req.action(), req.resourceType(), req.resourceId(), req.purpose(), req.policy(),
                    AccessDenialCode.NO_ACTIVE_GRANT, req.asOf(), req.correlationId(),
                    Map.of("reason", "non_human_actor_lacks_person_grant"));
            return new AccessDecision(false, AccessDenialCode.NO_ACTIVE_GRANT, null, null,
                    principal.actorId(), req.policy(), auditId, "Actor has no person identity for grant evaluation");
        }
        if (!"ACTIVE".equals(principal.personStatus())) {
            UUID auditId = audit.recordDenial(conn, req.runId(), principal.actorId(), principal.personId(), null,
                    req.action(), req.resourceType(), req.resourceId(), req.purpose(), req.policy(),
                    AccessDenialCode.PERSON_INACTIVE, req.asOf(), req.correlationId(),
                    Map.of("personStatus", String.valueOf(principal.personStatus())));
            return new AccessDecision(false, AccessDenialCode.PERSON_INACTIVE, null, principal.personId(),
                    principal.actorId(), req.policy(), auditId, "Person is not active");
        }

        // Evaluate active roles, canonical role validity and conflict-of-interest prohibitions at execution time.
        Set<String> activeRoles = loadActiveRolesForPerson(conn, req.runId(), principal.personId(), req.asOf());
        if (AccessPolicy.hasUnknownRole(activeRoles)) {
            UUID auditId = audit.recordDenial(conn, req.runId(), principal.actorId(), principal.personId(), null,
                    req.action(), req.resourceType(), req.resourceId(), req.purpose(), req.policy(),
                    AccessDenialCode.INVALID_INPUT, req.asOf(), req.correlationId(),
                    Map.of("reason", "unknown_or_noncanonical_role"));
            return new AccessDecision(false, AccessDenialCode.INVALID_INPUT, null, principal.personId(),
                    principal.actorId(), req.policy(), auditId, "Active authority includes an unknown or non-canonical role");
        }
        if (AccessPolicy.hasAnyRoleConflict(activeRoles)) {
            AccessDenialCode code = (activeRoles.contains("INTERNAL_AUDITOR") && activeRoles.contains("EXTERNAL_AUDITOR"))
                    ? AccessDenialCode.AUDIT_INDEPENDENCE_VIOLATION
                    : AccessDenialCode.CONFLICT_OF_INTEREST;
            UUID auditId = audit.recordDenial(conn, req.runId(), principal.actorId(), principal.personId(), null,
                    req.action(), req.resourceType(), req.resourceId(), req.purpose(), req.policy(),
                    code, req.asOf(), req.correlationId(),
                    Map.of("reason", "conflicting_active_roles"));
            return new AccessDecision(false, code, null, principal.personId(),
                    principal.actorId(), req.policy(), auditId, "Conflicting active roles prohibit execution");
        }
        if (AccessPolicy.isActionProhibitedForRoles(req.action(), req.purpose(), activeRoles)) {
            UUID auditId = audit.recordDenial(conn, req.runId(), principal.actorId(), principal.personId(), null,
                    req.action(), req.resourceType(), req.resourceId(), req.purpose(), req.policy(),
                    AccessDenialCode.CONFLICT_OF_INTEREST, req.asOf(), req.correlationId(),
                    Map.of("reason", "role_action_prohibition"));
            return new AccessDecision(false, AccessDenialCode.CONFLICT_OF_INTEREST, null, principal.personId(),
                    principal.actorId(), req.policy(), auditId, "Active role prohibits requested action or purpose");
        }

        if (req.auditedCompanyId() != null && activeRoles.contains("EXTERNAL_AUDITOR")) {
            LocalDate asOfDate = req.asOf().atZone(CAIRO_ZONE).toLocalDate();
            if (activeRoles.contains("INTERNAL_AUDITOR")) {
                UUID auditId = audit.recordDenial(conn, req.runId(), principal.actorId(), principal.personId(), null,
                        req.action(), req.resourceType(), req.resourceId(), req.purpose(), req.policy(),
                        AccessDenialCode.AUDIT_INDEPENDENCE_VIOLATION, req.asOf(), req.correlationId(),
                        Map.of("reason", "internal_and_external_auditor_conflict"));
                return new AccessDecision(false, AccessDenialCode.AUDIT_INDEPENDENCE_VIOLATION, null,
                        principal.personId(), principal.actorId(), req.policy(), auditId,
                        "Internal auditor cannot act as external auditor");
            }
            if (org.hasShareholderConflict(conn, req.runId(), principal.personId(), req.auditedCompanyId(), asOfDate)) {
                UUID auditId = audit.recordDenial(conn, req.runId(), principal.actorId(), principal.personId(), null,
                        req.action(), req.resourceType(), req.resourceId(), req.purpose(), req.policy(),
                        AccessDenialCode.CONFLICT_OF_INTEREST, req.asOf(), req.correlationId(),
                        Map.of("reason", "external_auditor_shareholder_conflict"));
                return new AccessDecision(false, AccessDenialCode.CONFLICT_OF_INTEREST, null,
                        principal.personId(), principal.actorId(), req.policy(), auditId,
                        "External auditor has direct or indirect shareholder conflict");
            }
        }

        List<EvaluatedGrant> candidates = loadCandidateGrants(
                conn, req.runId(), principal.personId(), req.action(), req.purpose(), req.policy(), req.asOf());

        // 1. Explicit DENY grants take precedence when active and matching scope.
        for (EvaluatedGrant eg : candidates) {
            if (eg.grant().effect() == GrantEffect.DENY
                    && eg.chainValid()
                    && AccessPolicy.grantMatchesScope(eg.grant(), req.resourceType(), req.resourceId(), req.branchId(), req.book())) {
                UUID auditId = audit.recordDenial(conn, req.runId(), principal.actorId(), principal.personId(), null,
                        req.action(), req.resourceType(), req.resourceId(), req.purpose(), req.policy(),
                        AccessDenialCode.EXPLICIT_DENY, req.asOf(), req.correlationId(),
                        Map.of("denyGrantId", eg.grant().id().toString()));
                return new AccessDecision(false, AccessDenialCode.EXPLICIT_DENY, eg.grant().id(),
                        principal.personId(), principal.actorId(), req.policy(), auditId,
                        "Explicit deny grant matched");
            }
        }

        // 2. Gather all valid ALLOW grants matching scope.
        List<EvaluatedGrant> matchingActiveAllows = new ArrayList<>();
        boolean sawRevoked = false;
        boolean sawParentInvalid = false;
        boolean sawExpired = false;
        boolean sawScopeMismatch = false;

        for (EvaluatedGrant eg : candidates) {
            if (eg.grant().effect() != GrantEffect.ALLOW) {
                continue;
            }
            boolean scopeMatches = AccessPolicy.grantMatchesScope(
                    eg.grant(), req.resourceType(), req.resourceId(), req.branchId(), req.book());
            if (!scopeMatches) {
                if (eg.chainValid()) {
                    sawScopeMismatch = true;
                }
                continue;
            }
            if (eg.chainValid()) {
                matchingActiveAllows.add(eg);
            } else if (eg.selfRevoked()) {
                sawRevoked = true;
            } else if (!eg.selfValid()) {
                sawExpired = true;
            } else if (eg.ancestorInvalid()) {
                sawParentInvalid = true;
            } else {
                sawExpired = true;
            }
        }

        if (matchingActiveAllows.isEmpty()) {
            AccessDenialCode code;
            String detail;
            if (sawParentInvalid) {
                code = AccessDenialCode.PARENT_DELEGATION_INVALID;
                detail = "Parent delegation is revoked, expired or inactive";
            } else if (sawRevoked) {
                code = AccessDenialCode.GRANT_REVOKED;
                detail = "Matching grant has been revoked";
            } else if (sawExpired) {
                code = AccessDenialCode.GRANT_EXPIRED;
                detail = "Matching grant is outside its effective interval";
            } else if (sawScopeMismatch) {
                code = AccessDenialCode.SCOPE_MISMATCH;
                detail = "Active grant does not cover requested branch, book or resource scope";
            } else {
                code = AccessDenialCode.NO_ACTIVE_GRANT;
                detail = "No active grant authorizes requested action";
            }
            UUID auditId = audit.recordDenial(conn, req.runId(), principal.actorId(), principal.personId(), null,
                    req.action(), req.resourceType(), req.resourceId(), req.purpose(), req.policy(),
                    code, req.asOf(), req.correlationId(), Map.of("detail", detail));
            return new AccessDecision(false, code, null, principal.personId(),
                    principal.actorId(), req.policy(), auditId, detail);
        }

        // 3. Enforce amount ceiling when required or present.
        RoleGrantRecord chosenGrant = null;
        boolean foundAnyWithLimit = false;
        for (EvaluatedGrant eg : matchingActiveAllows) {
            RoleGrantRecord g = eg.grant();
            if (req.amountPiastres() != null) {
                if (g.ceilingPiastres() == null) {
                    if (!req.requireLimit()) {
                        chosenGrant = g;
                        break;
                    }
                    continue;
                }
                foundAnyWithLimit = true;
                if (req.amountPiastres() <= g.ceilingPiastres()) {
                    chosenGrant = g;
                    break;
                }
            } else {
                if (req.requireLimit() && g.ceilingPiastres() == null) {
                    continue;
                }
                chosenGrant = g;
                break;
            }
        }

        if (chosenGrant == null) {
            AccessDenialCode code = (req.requireLimit() && !foundAnyWithLimit)
                    ? AccessDenialCode.MISSING_LIMIT
                    : AccessDenialCode.LIMIT_EXCEEDED;
            String detail = code == AccessDenialCode.MISSING_LIMIT
                    ? "Required amount limit is missing from active grants"
                    : "Requested amount exceeds active grant ceiling";
            UUID auditId = audit.recordDenial(conn, req.runId(), principal.actorId(), principal.personId(), null,
                    req.action(), req.resourceType(), req.resourceId(), req.purpose(), req.policy(),
                    code, req.asOf(), req.correlationId(), Map.of("detail", detail));
            return new AccessDecision(false, code, null, principal.personId(),
                    principal.actorId(), req.policy(), auditId, detail);
        }

        if (checkRemainingBudget && req.amountPiastres() != null) {
            for (var budget : GrantBudget.limits(conn, req.runId(), chosenGrant.id(), principal.personId())) {
                if (fitsGrantBudget(conn, req, budget)) continue;
                UUID auditId = audit.recordDenial(conn, req.runId(), principal.actorId(), principal.personId(), null,
                        req.action(), req.resourceType(), req.resourceId(), req.purpose(), req.policy(),
                        AccessDenialCode.DAILY_CAP_EXCEEDED, req.asOf(), req.correlationId(), Map.of());
                return new AccessDecision(false, AccessDenialCode.DAILY_CAP_EXCEEDED, null, principal.personId(),
                        principal.actorId(), req.policy(), auditId, "Grant daily cap exceeded");
            }
        }

        UUID auditId = audit.recordInTransaction(conn, req.runId(), principal.actorId(), principal.personId(), null,
                req.action(), req.resourceType(), req.resourceId(), req.purpose(), req.policy(),
                "ALLOW", "AUTHORIZED", req.asOf(), req.correlationId(),
                Map.of("grantId", chosenGrant.id().toString(), "role", chosenGrant.role()));
        return new AccessDecision(true, null, chosenGrant.id(), principal.personId(),
                principal.actorId(), req.policy(), auditId, "Authorized");
    }

    /** Authorizes a request or throws AccessDeniedException if denied. */
    public AccessDecision requireAuthorized(Connection conn, AccessRequest req) throws SQLException {
        return requireAllowed(req, authorize(conn, req));
    }

    /** Live authority and transaction ceiling only. New effects must reserve their budget atomically. */
    public AccessDecision requireCommandAuthority(Connection conn, AccessRequest req) throws SQLException {
        return requireAllowed(req, authorize(conn, req, false));
    }

    private static AccessDecision requireAllowed(AccessRequest req, AccessDecision decision) {
        if (!decision.allowed()) {
            throw new AccessDeniedException(
                    decision.denialCode(), req.correlationId(), "authorization", decision.detail());
        }
        return decision;
    }

    /**
     * Transaction-participating signatory approval check and recording for D1 and F3.
     * Enforces:
     * 1. Live active actor and person within the run.
     * 2. Stale revision rejection.
     * 3. Maker != Approver across ALL logins mapped to the same person.
     * 4. Duplicate person approval rejection across ALL logins.
     * 5. Role conflict checks (no platform admin / auditor / simulation controller approvals).
     * 6. Active, verified mandate matching company, account, exact book, action, policy, time window and amount bounds.
     * 7. Tiered quorum evaluation (e.g., 1 through 300,000 piastres, 2 above 300,000).
     * 8. Atomic concurrent daily cap reservation in controls.limit_bucket when quorum is reached.
     */
    public ApprovalOutcome recordApproval(Connection conn, ApprovalCommand cmd) throws SQLException {
        if (conn.getAutoCommit()) throw new SQLException("Approval requires an explicit transaction");
        lockAuthority(conn, cmd.runId(), cmd.actorId());
        Optional<ScopedPrincipal> optPrincipal = org.resolveActorById(conn, cmd.runId(), cmd.actorId(), null);
        if (optPrincipal.isEmpty()) {
            denyAndThrow(conn, cmd.runId(), null, null, cmd.action(),
                    "INSTRUCTION_REVISION", cmd.revisionId(), cmd.purpose(), cmd.policy(),
                    AccessDenialCode.ACTOR_NOT_FOUND, cmd.decidedAt(), cmd.correlationId(),
                    "actor", "Approver actor not found in run");
        }
        ScopedPrincipal principal = optPrincipal.get();
        if (!principal.isActive() || principal.personId() == null) {
            AccessDenialCode code = !"ACTIVE".equals(principal.actorStatus())
                    ? AccessDenialCode.ACTOR_INACTIVE
                    : AccessDenialCode.PERSON_INACTIVE;
            denyAndThrow(conn, cmd.runId(), principal.actorId(), principal.personId(), cmd.action(),
                    "INSTRUCTION_REVISION", cmd.revisionId(), cmd.purpose(), cmd.policy(),
                    code, cmd.decidedAt(), cmd.correlationId(),
                    "actor", "Approver actor or person is not active");
        }
        UUID approverPersonId = principal.personId();

        // Stale revision check.
        if (cmd.revisionNo() != cmd.expectedCurrentRevisionNo()) {
            denyAndThrow(conn, cmd.runId(), principal.actorId(), approverPersonId, cmd.action(),
                    "INSTRUCTION_REVISION", cmd.revisionId(), cmd.purpose(), cmd.policy(),
                    AccessDenialCode.STALE_REVISION, cmd.decidedAt(), cmd.correlationId(),
                    "revision", "Instruction revision is stale");
        }

        // Maker != Approver check across all logins of the same person.
        if (approverPersonId.equals(cmd.makerPersonId())) {
            denyAndThrow(conn, cmd.runId(), principal.actorId(), approverPersonId, cmd.action(),
                    "INSTRUCTION_REVISION", cmd.revisionId(), cmd.purpose(), cmd.policy(),
                    AccessDenialCode.SELF_APPROVAL, cmd.decidedAt(), cmd.correlationId(),
                    "approver", "Preparer cannot approve own instruction across any login");
        }

        // Conflict-of-interest check: privileged non-payment roles cannot approve any mandate
        // (including APPROVE_WIRE or custom mandate actions) and conflicting/unknown roles are denied.
        Set<String> activeRoles = loadActiveRolesForPerson(conn, cmd.runId(), approverPersonId, cmd.decidedAt());
        if (AccessPolicy.hasUnknownRole(activeRoles)) {
            denyAndThrow(conn, cmd.runId(), principal.actorId(), approverPersonId, cmd.action(),
                    "INSTRUCTION_REVISION", cmd.revisionId(), cmd.purpose(), cmd.policy(),
                    AccessDenialCode.INVALID_INPUT, cmd.decidedAt(), cmd.correlationId(),
                    "role", "Approver holds unknown or non-canonical role");
        }
        if (AccessPolicy.hasPrivilegedNonPaymentRole(activeRoles)
                || AccessPolicy.hasAnyRoleConflict(activeRoles)
                || AccessPolicy.isActionProhibitedForRoles(cmd.action(), cmd.purpose(), activeRoles)) {
            denyAndThrow(conn, cmd.runId(), principal.actorId(), approverPersonId, cmd.action(),
                    "INSTRUCTION_REVISION", cmd.revisionId(), cmd.purpose(), cmd.policy(),
                    AccessDenialCode.CONFLICT_OF_INTEREST, cmd.decidedAt(), cmd.correlationId(),
                    "role", "Conflicting or privileged role prohibits mandate approval");
        }

        // Duplicate person approval check across all logins before locking mandates.
        if (hasExistingApprovalForPerson(conn, cmd.runId(), cmd.revisionId(), approverPersonId)) {
            denyAndThrow(conn, cmd.runId(), principal.actorId(), approverPersonId, cmd.action(),
                    "INSTRUCTION_REVISION", cmd.revisionId(), cmd.purpose(), cmd.policy(),
                    AccessDenialCode.DUPLICATE_APPROVAL, cmd.decidedAt(), cmd.correlationId(),
                    "approver", "Person already recorded an approval decision on this revision");
        }

        // Lock all mandates for (run, company, account, action, policy) in stable ID order.
        List<MandateRecord> allMandates = loadAndLockAccountMandates(
                conn, cmd.runId(), cmd.companyId(), cmd.accountId(), cmd.action(), cmd.policy());

        MandateRecord matchedPersonMandate = null;
        boolean personHasMandateOtherBook = false;
        boolean personHasRevokedMandate = false;
        boolean personHasExpiredMandate = false;
        boolean personHasLowerCeilingMandate = false;

        int requiredQuorum = 0;
        Long effectiveDailyCap = null;

        for (MandateRecord m : allMandates) {
            boolean inTime = !cmd.decidedAt().isBefore(m.effective())
                    && (m.until() == null || cmd.decidedAt().isBefore(m.until()));
            boolean notRevoked = m.revoked() == null;
            boolean active = inTime && notRevoked;
            boolean bookMatches = m.book() == cmd.book();
            boolean amountMatches = cmd.amountPiastres() >= m.minAmountPiastres()
                    && cmd.amountPiastres() <= m.ceilingPiastres();

            if (active && bookMatches && amountMatches) {
                requiredQuorum = Math.max(requiredQuorum, m.quorum());
                if (m.dailyCapPiastres() != null) {
                    effectiveDailyCap = effectiveDailyCap == null
                            ? m.dailyCapPiastres()
                            : Math.min(effectiveDailyCap, m.dailyCapPiastres());
                }
            }

            if (m.personId().equals(approverPersonId)) {
                if (!bookMatches) {
                    if (active && amountMatches) {
                        personHasMandateOtherBook = true;
                    }
                    continue;
                }
                if (!notRevoked) {
                    personHasRevokedMandate = true;
                    continue;
                }
                if (!inTime) {
                    personHasExpiredMandate = true;
                    continue;
                }
                if (!amountMatches) {
                    personHasLowerCeilingMandate = true;
                    continue;
                }
                if (matchedPersonMandate == null || m.quorum() > matchedPersonMandate.quorum()) {
                    matchedPersonMandate = m;
                }
            }
        }

        if (matchedPersonMandate == null) {
            AccessDenialCode code;
            String detail;
            if (personHasRevokedMandate) {
                code = AccessDenialCode.MANDATE_REVOKED;
                detail = "Signatory mandate has been revoked";
            } else if (personHasExpiredMandate) {
                code = AccessDenialCode.MANDATE_EXPIRED;
                detail = "Signatory mandate is outside its effective interval";
            } else if (personHasLowerCeilingMandate) {
                code = AccessDenialCode.LIMIT_EXCEEDED;
                detail = "Amount is outside signatory mandate ceiling";
            } else if (personHasMandateOtherBook) {
                code = AccessDenialCode.BOOK_MISMATCH;
                detail = "Signatory mandate does not authorize requested accounting book";
            } else {
                code = AccessDenialCode.MANDATE_NOT_FOUND;
                detail = "No active verified mandate covers this signatory, account, book and action";
            }
            denyAndThrow(conn, cmd.runId(), principal.actorId(), approverPersonId, cmd.action(),
                    "INSTRUCTION_REVISION", cmd.revisionId(), cmd.purpose(), cmd.policy(),
                    code, cmd.decidedAt(), cmd.correlationId(), "mandate", detail);
        }

        requiredQuorum = Math.max(requiredQuorum, matchedPersonMandate.quorum());

        AccessDecision grant = requireAuthorized(conn, signatureRequest(cmd, cmd.actorId()));
        lockRound(conn, cmd, approverPersonId);
        // Record approval in organization.approval (DB unique constraint enforces no concurrent duplicate person).
        UUID approvalId = UUID.randomUUID();
        String insertApprovalSql = """
                INSERT INTO organization.approval (
                    run, id, instruction, revision, revision_no, person, actor, maker_person,
                    mandate, role_grant, decision, policy, decided, correlation
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (PreparedStatement ps = conn.prepareStatement(insertApprovalSql)) {
            ps.setObject(1, cmd.runId());
            ps.setObject(2, approvalId);
            ps.setObject(3, cmd.instructionId());
            ps.setObject(4, cmd.revisionId());
            ps.setInt(5, cmd.revisionNo());
            ps.setObject(6, approverPersonId);
            ps.setObject(7, principal.actorId());
            ps.setObject(8, cmd.makerPersonId());
            ps.setObject(9, matchedPersonMandate.id());
            ps.setObject(10, grant.grantId());
            ps.setString(11, cmd.decision().name());
            ps.setString(12, cmd.policy());
            ps.setTimestamp(13, Timestamp.from(cmd.decidedAt()));
            ps.setObject(14, cmd.correlationId());
            ps.executeUpdate();
        } catch (SQLException ex) {
            if (SQLSTATE_UNIQUE_VIOLATION.equals(ex.getSQLState())) {
                denyAndThrow(conn, cmd.runId(), principal.actorId(), approverPersonId, cmd.action(),
                        "INSTRUCTION_REVISION", cmd.revisionId(), cmd.purpose(), cmd.policy(),
                        AccessDenialCode.DUPLICATE_APPROVAL, cmd.decidedAt(), cmd.correlationId(),
                        "approver", "Concurrent duplicate approval by same person rejected");
            }
            throw ex;
        }

        List<AccessDecision> signatures = liveApprovals(conn, cmd, allMandates, grant);
        int approvalsCount = signatures.size();
        boolean quorumMet = cmd.decision() == ApprovalDecision.APPROVE && approvalsCount >= requiredQuorum;
        if (quorumMet || cmd.decision() == ApprovalDecision.REJECT) {
            try (var finish = conn.prepareStatement(
                    "UPDATE organization.approval_round SET terminal=true WHERE run=? AND revision=?")) {
                finish.setObject(1, cmd.runId());
                finish.setObject(2, cmd.revisionId());
                finish.executeUpdate();
            }
        }
        boolean dailyCapConsumed = false;

        if (quorumMet && effectiveDailyCap != null) {
            reserveDailyCap(conn, cmd, principal, approverPersonId, effectiveDailyCap,
                    "ACCOUNT:" + cmd.accountId() + ":" + cmd.book(), "MANDATE_DAILY_CAP:" + cmd.action());
            dailyCapConsumed = true;
        }

        if (quorumMet) {
            for (AccessDecision signature : signatures) {
                for (var budget : GrantBudget.limits(conn, cmd.runId(), signature.grantId(), signature.personId())) {
                    reserveDailyCap(conn, cmd, principal, approverPersonId, budget.cap(),
                            budget.scope(), "GRANT_DAILY_CAP:" + cmd.action());
                    dailyCapConsumed = true;
                }
            }
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("instructionId", cmd.instructionId().toString());
        details.put("revisionNo", cmd.revisionNo());
        details.put("decision", cmd.decision().name());
        details.put("mandateId", matchedPersonMandate.id().toString());
        details.put("approvalsCount", approvalsCount);
        details.put("requiredQuorum", requiredQuorum);
        details.put("quorumMet", quorumMet);
        details.put("dailyCapConsumed", dailyCapConsumed);

        UUID auditId = audit.recordInTransaction(conn, cmd.runId(), principal.actorId(), approverPersonId, null,
                cmd.action(), "INSTRUCTION_REVISION", cmd.revisionId(), cmd.purpose(), cmd.policy(),
                "ALLOW", quorumMet ? "APPROVAL_QUORUM_MET" : "APPROVAL_RECORDED",
                cmd.decidedAt(), cmd.correlationId(), details);

        return new ApprovalOutcome(
                approvalId,
                cmd.instructionId(),
                cmd.revisionId(),
                cmd.revisionNo(),
                approverPersonId,
                matchedPersonMandate.id(),
                cmd.decision(),
                approvalsCount,
                requiredQuorum,
                quorumMet,
                dailyCapConsumed,
                auditId
        );
    }

    /**
     * Authorizes access to a restricted case record (EG07, EG09).
     * Denies unrelated staff, cross-run cases, purpose mismatches, and AML-prohibited roles.
     */
    public AccessDecision authorizeCaseAccess(
            Connection conn,
            UUID runId,
            UUID actorId,
            UUID caseId,
            String action,
            String purpose,
            String policy,
            Instant asOf,
            UUID correlationId) throws SQLException {
        lockAuthority(conn, runId, actorId);
        Optional<ScopedPrincipal> optPrincipal = org.resolveActorById(conn, runId, actorId, null);
        if (optPrincipal.isEmpty() || !optPrincipal.get().isActive()) {
            AccessDenialCode code = optPrincipal.isEmpty()
                    ? AccessDenialCode.ACTOR_NOT_FOUND
                    : AccessDenialCode.ACTOR_INACTIVE;
            UUID auditId = audit.recordDenial(conn, runId,
                    optPrincipal.map(ScopedPrincipal::actorId).orElse(null),
                    optPrincipal.map(ScopedPrincipal::personId).orElse(null),
                    optPrincipal.isEmpty() ? actorId.toString() : null,
                    action, "CASE", caseId, purpose, policy, code, asOf, correlationId,
                    Map.of("reason", "actor_unavailable"));
            return new AccessDecision(false, code, null,
                    optPrincipal.map(ScopedPrincipal::personId).orElse(null),
                    actorId, policy, auditId, "Actor unavailable for case access");
        }
        ScopedPrincipal principal = optPrincipal.get();

        Optional<CaseRecord> optCase = org.findCase(conn, runId, caseId);
        if (optCase.isEmpty()) {
            UUID auditId = audit.recordDenial(conn, runId, principal.actorId(), principal.personId(), null,
                    action, "CASE", caseId, purpose, policy,
                    AccessDenialCode.CASE_ACCESS_DENIED, asOf, correlationId,
                    Map.of("reason", "case_not_found_in_run"));
            return new AccessDecision(false, AccessDenialCode.CASE_ACCESS_DENIED, null,
                    principal.personId(), principal.actorId(), policy, auditId,
                    "Case not found in run");
        }
        CaseRecord record = optCase.get();

        // Purpose must match the case's restricted purpose.
        if (!record.purpose().equals(purpose)) {
            UUID auditId = audit.recordDenial(conn, runId, principal.actorId(), principal.personId(), null,
                    action, "CASE", caseId, purpose, policy,
                    AccessDenialCode.CASE_ACCESS_DENIED, asOf, correlationId,
                    Map.of("reason", "case_purpose_mismatch"));
            return new AccessDecision(false, AccessDenialCode.CASE_ACCESS_DENIED, null,
                    principal.personId(), principal.actorId(), policy, auditId,
                    "Requested purpose does not match case purpose");
        }

        // Check active role validity, conflicts and prohibitions (e.g., support officer or access admin on AML cases).
        List<EvaluatedGrant> grants = List.of();
        if (principal.personId() != null) {
            Set<String> activeRoles = loadActiveRolesForPerson(conn, runId, principal.personId(), asOf);
            if (AccessPolicy.hasUnknownRole(activeRoles)) {
                UUID auditId = audit.recordDenial(conn, runId, principal.actorId(), principal.personId(), null,
                        action, "CASE", caseId, purpose, policy,
                        AccessDenialCode.INVALID_INPUT, asOf, correlationId,
                        Map.of("reason", "unknown_or_noncanonical_role"));
                return new AccessDecision(false, AccessDenialCode.INVALID_INPUT, null,
                        principal.personId(), principal.actorId(), policy, auditId,
                        "Active authority includes an unknown or non-canonical role");
            }
            if (AccessPolicy.hasAnyRoleConflict(activeRoles)) {
                UUID auditId = audit.recordDenial(conn, runId, principal.actorId(), principal.personId(), null,
                        action, "CASE", caseId, purpose, policy,
                        AccessDenialCode.CONFLICT_OF_INTEREST, asOf, correlationId,
                        Map.of("reason", "conflicting_active_roles"));
                return new AccessDecision(false, AccessDenialCode.CONFLICT_OF_INTEREST, null,
                        principal.personId(), principal.actorId(), policy, auditId,
                        "Conflicting active roles prohibit case access");
            }
            if (AccessPolicy.isActionProhibitedForRoles(action, record.purpose(), activeRoles)) {
                UUID auditId = audit.recordDenial(conn, runId, principal.actorId(), principal.personId(), null,
                        action, "CASE", caseId, purpose, policy,
                        AccessDenialCode.CASE_ACCESS_DENIED, asOf, correlationId,
                        Map.of("reason", "role_prohibited_from_restricted_case"));
                return new AccessDecision(false, AccessDenialCode.CASE_ACCESS_DENIED, null,
                        principal.personId(), principal.actorId(), policy, auditId,
                        "Active role is prohibited from accessing this restricted case");
            }

            // Explicit DENY grants (including INSTITUTION and CASE scopes) override both case ownership
            // and non-owner CASE-scoped ALLOW grants.
            grants = loadCandidateGrants(conn, runId, principal.personId(), action, purpose, policy, asOf);
            for (EvaluatedGrant eg : grants) {
                if (eg.grant().effect() == GrantEffect.DENY
                        && eg.chainValid()
                        && AccessPolicy.grantMatchesScope(eg.grant(), "CASE", caseId, null, null)) {
                    UUID auditId = audit.recordDenial(conn, runId, principal.actorId(), principal.personId(), null,
                            action, "CASE", caseId, purpose, policy,
                            AccessDenialCode.EXPLICIT_DENY, asOf, correlationId,
                            Map.of("denyGrantId", eg.grant().id().toString()));
                    return new AccessDecision(false, AccessDenialCode.EXPLICIT_DENY, eg.grant().id(),
                            principal.personId(), principal.actorId(), policy, auditId,
                            "Explicit deny overrides case access");
                }
            }
        }

        // Case owner (matching by stable person across logins, or exact actor for non-human) is permitted
        // when not explicitly denied.
        Optional<ScopedPrincipal> ownerPrincipal = org.resolveActorById(conn, runId, record.ownerActorId(), null);
        boolean isOwner = record.ownerActorId().equals(principal.actorId())
                || (principal.personId() != null
                    && ownerPrincipal.isPresent()
                    && principal.personId().equals(ownerPrincipal.get().personId()));

        if (isOwner) {
            UUID auditId = audit.recordInTransaction(conn, runId, principal.actorId(), principal.personId(), null,
                    action, "CASE", caseId, purpose, policy,
                    "ALLOW", "CASE_OWNER_AUTHORIZED", asOf, correlationId,
                    Map.of("category", record.category()));
            return new AccessDecision(true, null, null, principal.personId(),
                    principal.actorId(), policy, auditId, "Authorized as case owner");
        }

        // Otherwise, require an explicit active CASE-scoped ALLOW grant targeting this exact caseId.
        if (principal.personId() != null) {
            for (EvaluatedGrant eg : grants) {
                if (eg.grant().effect() == GrantEffect.ALLOW
                        && eg.chainValid()
                        && eg.grant().scopeKind() == ScopeKind.CASE
                        && caseId.equals(eg.grant().objectRef())) {
                    UUID auditId = audit.recordInTransaction(conn, runId, principal.actorId(), principal.personId(), null,
                            action, "CASE", caseId, purpose, policy,
                            "ALLOW", "CASE_GRANT_AUTHORIZED", asOf, correlationId,
                            Map.of("grantId", eg.grant().id().toString(), "category", record.category()));
                    return new AccessDecision(true, null, eg.grant().id(), principal.personId(),
                            principal.actorId(), policy, auditId, "Authorized via explicit case grant");
                }
            }
        }

        UUID auditId = audit.recordDenial(conn, runId, principal.actorId(), principal.personId(), null,
                action, "CASE", caseId, purpose, policy,
                AccessDenialCode.CASE_ACCESS_DENIED, asOf, correlationId,
                Map.of("reason", "unrelated_case_access_denied"));
        return new AccessDecision(false, AccessDenialCode.CASE_ACCESS_DENIED, null,
                principal.personId(), principal.actorId(), policy, auditId,
                "Unrelated principal denied access to restricted case");
    }

    /**
     * Verifies EG03 and EG05 Audit Committee composition and external auditor independence:
     * - At least 3 active NON_EXECUTIVE_DIRECTOR members on the Audit Committee at meetingDate.
     * - At least 2 distinct natural-person external auditors (resolving all logins to personId).
     * - No external auditor holds an INTERNAL_AUDITOR role/membership or direct/indirect bank shareholding.
     */
    public Set<UUID> verifyAuditCommitteeAndExternalAuditors(
            Connection conn,
            UUID runId,
            UUID auditCommitteeId,
            UUID bankCompanyId,
            LocalDate meetingDate,
            List<UUID> attendingAuditorActorIds,
            Instant asOf,
            UUID correlationId) throws SQLException {
        // 1. Verify at least 3 active non-executive directors on the Audit Committee.
        int nedCount = countActiveCommitteeMembersByRole(
                conn, runId, auditCommitteeId, "NON_EXECUTIVE_DIRECTOR", meetingDate);
        if (nedCount < 3) {
            denyAndThrow(conn, runId, null, null, "AUDIT_COMMITTEE_VERIFY",
                    "COMMITTEE", auditCommitteeId, "GOVERNANCE_OVERSIGHT", AccessPolicy.POLICY_ORG_1,
                    AccessDenialCode.QUORUM_NOT_MET, asOf, correlationId,
                    "committee", "Audit Committee requires at least 3 active non-executive directors");
        }

        // 2. Resolve all attending external auditor actors to distinct eligible natural persons.
        Set<UUID> distinctAuditors = new HashSet<>();
        for (UUID actorId : attendingAuditorActorIds) {
            Optional<ScopedPrincipal> opt = org.resolveActorById(conn, runId, actorId, null);
            if (opt.isEmpty() || !opt.get().isActive() || opt.get().personId() == null) {
                denyAndThrowWithSubject(conn, runId,
                        opt.map(ScopedPrincipal::actorId).orElse(null),
                        opt.map(ScopedPrincipal::personId).orElse(null),
                        opt.isEmpty() ? (actorId != null ? actorId.toString() : "missing-auditor") : null,
                        "EXTERNAL_AUDITOR_VERIFY",
                        "COMMITTEE", auditCommitteeId, "EXTERNAL_AUDIT", AccessPolicy.POLICY_ORG_1,
                        AccessDenialCode.AUDIT_INDEPENDENCE_VIOLATION, asOf, correlationId,
                        "auditor", "External auditor actor is missing or inactive");
            }
            ScopedPrincipal auditor = opt.get();
            UUID personId = auditor.personId();

            if (!distinctAuditors.add(personId)) {
                denyAndThrow(conn, runId, auditor.actorId(), personId, "EXTERNAL_AUDITOR_VERIFY",
                        "COMMITTEE", auditCommitteeId, "EXTERNAL_AUDIT", AccessPolicy.POLICY_ORG_1,
                        AccessDenialCode.AUDIT_INDEPENDENCE_VIOLATION, asOf, correlationId,
                        "auditor", "Duplicate external auditor identity detected across logins");
            }

            Set<String> activeRoles = loadActiveRolesForPerson(conn, runId, personId, asOf);
            if (activeRoles.contains("INTERNAL_AUDITOR")
                    || AccessPolicy.hasRoleConflict("EXTERNAL_AUDITOR", activeRoles)) {
                denyAndThrow(conn, runId, auditor.actorId(), personId, "EXTERNAL_AUDITOR_VERIFY",
                        "COMMITTEE", auditCommitteeId, "EXTERNAL_AUDIT", AccessPolicy.POLICY_ORG_1,
                        AccessDenialCode.AUDIT_INDEPENDENCE_VIOLATION, asOf, correlationId,
                        "auditor", "Conflicting role prevents serving as external auditor");
            }

            if (org.hasShareholderConflict(conn, runId, personId, bankCompanyId, meetingDate)) {
                denyAndThrow(conn, runId, auditor.actorId(), personId, "EXTERNAL_AUDITOR_VERIFY",
                        "COMMITTEE", auditCommitteeId, "EXTERNAL_AUDIT", AccessPolicy.POLICY_ORG_1,
                        AccessDenialCode.CONFLICT_OF_INTEREST, asOf, correlationId,
                        "auditor", "External auditor has direct or indirect shareholder conflict");
            }
        }

        if (distinctAuditors.size() < 2) {
            denyAndThrow(conn, runId, null, null, "EXTERNAL_AUDITOR_VERIFY",
                    "COMMITTEE", auditCommitteeId, "EXTERNAL_AUDIT", AccessPolicy.POLICY_ORG_1,
                    AccessDenialCode.AUDIT_INDEPENDENCE_VIOLATION, asOf, correlationId,
                    "auditors", "At least two distinct eligible external auditors are required");
        }

        audit.recordInTransaction(conn, runId, null, null, null,
                "AUDIT_COMMITTEE_VERIFY", "COMMITTEE", auditCommitteeId,
                "GOVERNANCE_OVERSIGHT", AccessPolicy.POLICY_ORG_1,
                "ALLOW", "AUDIT_INDEPENDENCE_VERIFIED", asOf, correlationId,
                Map.of("nonExecutiveDirectors", nedCount, "distinctExternalAuditors", distinctAuditors.size()));
        return Set.copyOf(distinctAuditors);
    }

    private static Instant cairoDay(Instant instant) {
        return instant.atZone(CAIRO_ZONE).toLocalDate().atStartOfDay(CAIRO_ZONE).toInstant();
    }

    // Authorization is read-only for retries. Committing commands reserve
    // the budget under a row lock in the same transaction as their effect.
    private static boolean fitsGrantBudget(Connection conn, AccessRequest req, GrantBudget budget)
            throws SQLException {
        long cap = budget.cap();
        if (req.amountPiastres() > cap) return false;
        try (var ps = conn.prepareStatement("""
                SELECT cap,consumed FROM controls.limit_bucket
                WHERE run=? AND scope=? AND rule=? AND window_start=?
                """)) {
            ps.setObject(1, req.runId());
            ps.setString(2, budget.scope());
            ps.setString(3, "GRANT_DAILY_CAP:" + req.action());
            ps.setTimestamp(4, Timestamp.from(cairoDay(req.asOf())));
            try (var rs = ps.executeQuery()) {
                return !rs.next() || req.amountPiastres() <= Math.min(cap, rs.getLong(1)) - rs.getLong(2);
            }
        }
    }

    private void reserveDailyCap(Connection conn, ApprovalCommand cmd, ScopedPrincipal principal,
            UUID approverPersonId, long effectiveDailyCap, String scope, String rule) throws SQLException {
        String upsertSql = """
                INSERT INTO controls.limit_bucket (run, id, scope, rule, window_start, cap, consumed)
                VALUES (?, ?, ?, ?, ?, ?, 0)
                ON CONFLICT (run, scope, rule, window_start) DO NOTHING
                """;
        try (PreparedStatement ps = conn.prepareStatement(upsertSql)) {
            ps.setObject(1, cmd.runId());
            ps.setObject(2, UUID.randomUUID());
            ps.setString(3, scope);
            ps.setString(4, rule);
            ps.setTimestamp(5, Timestamp.from(cairoDay(cmd.decidedAt())));
            ps.setLong(6, effectiveDailyCap);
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
            ps.setObject(1, cmd.runId());
            ps.setString(2, scope);
            ps.setString(3, rule);
            ps.setTimestamp(4, Timestamp.from(cairoDay(cmd.decidedAt())));
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("Limit bucket disappeared after upsert");
                }
                bucketId = rs.getObject(1, UUID.class);
                bucketCap = rs.getLong(2);
                consumed = rs.getLong(3);
            }
        }

        long allowedCap = Math.min(bucketCap, effectiveDailyCap);
        if (cmd.amountPiastres() > allowedCap - consumed) {
            denyAndThrow(conn, cmd.runId(), principal.actorId(), approverPersonId, cmd.action(),
                    "LIMIT_BUCKET", bucketId, cmd.purpose(), cmd.policy(),
                    AccessDenialCode.DAILY_CAP_EXCEEDED, cmd.decidedAt(), cmd.correlationId(),
                    "amount", "Daily aggregate cap exceeded for account and action");
        }

        String updateSql = """
                UPDATE controls.limit_bucket
                SET consumed = ?, cap = LEAST(cap, ?), version = version + 1, updated_at = now()
                WHERE run = ? AND id = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
            ps.setLong(1, Math.addExact(consumed, cmd.amountPiastres()));
            ps.setLong(2, effectiveDailyCap);
            ps.setObject(3, cmd.runId());
            ps.setObject(4, bucketId);
            ps.executeUpdate();
        }
    }

    private Map<UUID, String> lockAndLoadPersonStatuses(
            Connection conn, UUID runId, UUID granteePersonId, UUID... supportingPersonIds) throws SQLException {
        // Lock involved persons in deterministic ascending UUID order to avoid deadlocks.
        // Grantee takes FOR NO KEY UPDATE to serialize concurrent authority mutations;
        // issuers/reviewers take FOR SHARE so they cannot be suspended mid-issuance.
        List<UUID> sorted = new ArrayList<>();
        sorted.add(granteePersonId);
        for (UUID id : supportingPersonIds) {
            if (id != null && !sorted.contains(id)) {
                sorted.add(id);
            }
        }
        sorted.sort(UUID::compareTo);
        Map<UUID, String> statuses = new HashMap<>();
        for (UUID id : sorted) {
            String sql = id.equals(granteePersonId)
                    ? "SELECT status FROM organization.person WHERE run = ? AND id = ? FOR NO KEY UPDATE"
                    : "SELECT status FROM organization.person WHERE run = ? AND id = ? FOR SHARE";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setObject(1, runId);
                ps.setObject(2, id);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        statuses.put(id, rs.getString(1));
                    }
                }
            }
        }
        return statuses;
    }

    private void requireActiveParty(
            Connection conn,
            UUID runId,
            Map<UUID, String> statuses,
            UUID partyPersonId,
            String action,
            String resourceType,
            UUID resourceId,
            String purpose,
            String policy,
            Instant at,
            UUID correlationId,
            String safeField,
            String message) throws SQLException {
        String status = statuses.get(partyPersonId);
        if (!"ACTIVE".equals(status)) {
            boolean existsInRun = status != null;
            denyAndThrowWithSubject(conn, runId, null, existsInRun ? partyPersonId : null,
                    existsInRun ? null : partyPersonId.toString(),
                    action, resourceType, resourceId, purpose, policy,
                    AccessDenialCode.PERSON_INACTIVE, at, correlationId, safeField, message);
        }
    }

    private void validateGrantSpecAndParties(
            Connection conn, RoleGrantSpec spec, Map<UUID, String> statuses, String auditAction) throws SQLException {
        UUID auditIssuer = statuses.containsKey(spec.issuerPersonId()) ? spec.issuerPersonId() : null;
        if (spec.issuerPersonId().equals(spec.reviewerPersonId())
                || spec.personId().equals(spec.reviewerPersonId())
                || spec.personId().equals(spec.issuerPersonId())) {
            denyAndThrowWithSubject(conn, spec.runId(), null, auditIssuer,
                    auditIssuer == null ? spec.issuerPersonId().toString() : null, auditAction,
                    "ROLE_GRANT", spec.grantId(), spec.purpose(), spec.policy(),
                    AccessDenialCode.SELF_APPROVAL, spec.effective(), spec.correlationId(),
                    "reviewer", "Grantee, issuer and reviewer must be three distinct persons");
        }
        requireActiveParty(conn, spec.runId(), statuses, spec.personId(), auditAction,
                "ROLE_GRANT", spec.grantId(), spec.purpose(), spec.policy(),
                spec.effective(), spec.correlationId(), "person", "Grantee person is not active");
        requireActiveParty(conn, spec.runId(), statuses, spec.issuerPersonId(), auditAction,
                "ROLE_GRANT", spec.grantId(), spec.purpose(), spec.policy(),
                spec.effective(), spec.correlationId(), "issuer", "Issuer person is not active");
        requireActiveParty(conn, spec.runId(), statuses, spec.reviewerPersonId(), auditAction,
                "ROLE_GRANT", spec.grantId(), spec.purpose(), spec.policy(),
                spec.effective(), spec.correlationId(), "reviewer", "Reviewer person is not active");
        if (!AccessPolicy.isKnownRole(spec.role())) {
            denyAndThrow(conn, spec.runId(), null, spec.issuerPersonId(), auditAction,
                    "ROLE_GRANT", spec.grantId(), spec.purpose(), spec.policy(),
                    AccessDenialCode.INVALID_INPUT, spec.effective(), spec.correlationId(),
                    "role", "Unknown or non-canonical role");
        }
        if (spec.until() != null && !spec.until().isAfter(spec.effective())) {
            denyAndThrow(conn, spec.runId(), null, spec.issuerPersonId(), auditAction,
                    "ROLE_GRANT", spec.grantId(), spec.purpose(), spec.policy(),
                    AccessDenialCode.INVALID_INPUT, spec.effective(), spec.correlationId(),
                    "window", "Grant expiry must be after effective time");
        }
    }

    private ScopedPrincipal requireActiveRevoker(
            Connection conn,
            UUID runId,
            UUID revokerActorId,
            String action,
            String resourceType,
            UUID resourceId,
            String purpose,
            Instant revokedAt,
            UUID correlationId) throws SQLException {
        Optional<ScopedPrincipal> opt = resolveAndLockActor(conn, runId, revokerActorId);
        if (opt.isEmpty()) {
            String subjectRef = revokerActorId != null ? revokerActorId.toString() : "missing-revoker";
            denyAndThrowWithSubject(conn, runId, null, null, subjectRef, action,
                    resourceType, resourceId, purpose, AccessPolicy.POLICY_ORG_1,
                    AccessDenialCode.ACTOR_NOT_FOUND, revokedAt, correlationId,
                    "actor", "Revoker actor not found in run");
        }
        ScopedPrincipal revoker = opt.get();
        if (!"ACTIVE".equals(revoker.actorStatus())) {
            denyAndThrow(conn, runId, revoker.actorId(), revoker.personId(), action,
                    resourceType, resourceId, purpose, AccessPolicy.POLICY_ORG_1,
                    AccessDenialCode.ACTOR_INACTIVE, revokedAt, correlationId,
                    "actor", "Revoker actor is not active");
        }
        if (revoker.personId() == null || !"ACTIVE".equals(revoker.personStatus())) {
            denyAndThrow(conn, runId, revoker.actorId(), revoker.personId(), action,
                    resourceType, resourceId, purpose, AccessPolicy.POLICY_ORG_1,
                    AccessDenialCode.PERSON_INACTIVE, revokedAt, correlationId,
                    "actor", "Revoker person is not active");
        }
        return revoker;
    }

    private Optional<ScopedPrincipal> resolveAndLockActor(Connection conn, UUID runId, UUID actorId)
            throws SQLException {
        if (actorId == null) {
            return Optional.empty();
        }
        String sql = """
                SELECT a.run, a.id, a.subject, a.person, a.kind, a.status, p.status
                FROM organization.actor a
                LEFT JOIN organization.person p ON p.run = a.run AND p.id = a.person
                WHERE a.run = ? AND a.id = ?
                FOR SHARE OF a
                """;
        ScopedPrincipal principal;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, actorId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                principal = new ScopedPrincipal(
                        rs.getObject(1, UUID.class),
                        rs.getObject(2, UUID.class),
                        rs.getString(3),
                        rs.getObject(4, UUID.class),
                        ActorKind.valueOf(rs.getString(5)),
                        rs.getString(6),
                        rs.getString(7),
                        null);
            }
        }
        if (principal.personId() != null) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT status FROM organization.person WHERE run = ? AND id = ? FOR SHARE")) {
                ps.setObject(1, runId);
                ps.setObject(2, principal.personId());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        principal = new ScopedPrincipal(
                                principal.runId(), principal.actorId(), principal.subject(),
                                principal.personId(), principal.kind(), principal.actorStatus(),
                                rs.getString(1), null);
                    }
                }
            }
        }
        return Optional.of(principal);
    }

    private void checkGrantConflicts(Connection conn, RoleGrantSpec spec, String auditAction) throws SQLException {
        if (spec.effect() != GrantEffect.ALLOW) {
            return;
        }
        OrganizationService.OverlappingAuthority existing = OrganizationService.loadOverlappingAuthority(
                conn, spec.runId(), spec.personId(), spec.effective(), spec.until());
        if (AccessPolicy.hasUnknownRole(existing.roles())) {
            denyAndThrow(conn, spec.runId(), null, spec.personId(), auditAction,
                    "ROLE_GRANT", spec.grantId(), spec.purpose(), spec.policy(),
                    AccessDenialCode.INVALID_INPUT, spec.effective(), spec.correlationId(),
                    "role", "Grantee holds an unknown or non-canonical role");
        }
        if (AccessPolicy.hasRoleConflict(spec.role(), existing.roles())) {
            denyAndThrow(conn, spec.runId(), null, spec.personId(), auditAction,
                    "ROLE_GRANT", spec.grantId(), spec.purpose(), spec.policy(),
                    AccessDenialCode.CONFLICT_OF_INTEREST, spec.effective(), spec.correlationId(),
                    "role", "Requested role conflicts with overlapping authority held by the grantee");
        }
        if (AccessPolicy.isActionProhibitedForRoles(spec.action(), spec.purpose(), Set.of(spec.role()))
                || AccessPolicy.isActionProhibitedForRoles(spec.action(), spec.purpose(), existing.roles())) {
            denyAndThrow(conn, spec.runId(), null, spec.personId(), auditAction,
                    "ROLE_GRANT", spec.grantId(), spec.purpose(), spec.policy(),
                    AccessDenialCode.CONFLICT_OF_INTEREST, spec.effective(), spec.correlationId(),
                    "action", "Requested action/purpose is prohibited for grantee role");
        }
        for (OrganizationService.OverlappingGrantAction ga : existing.grantActions()) {
            if (AccessPolicy.isActionProhibitedForRoles(ga.action(), ga.purpose(), Set.of(spec.role()))) {
                denyAndThrow(conn, spec.runId(), null, spec.personId(), auditAction,
                        "ROLE_GRANT", spec.grantId(), spec.purpose(), spec.policy(),
                        AccessDenialCode.CONFLICT_OF_INTEREST, spec.effective(), spec.correlationId(),
                        "role", "Requested role conflicts with an overlapping grant action held by the grantee");
            }
        }
        if (AccessPolicy.isPrivilegedNonPaymentRole(spec.role()) && existing.hasOverlappingMandate()) {
            denyAndThrow(conn, spec.runId(), null, spec.personId(), auditAction,
                    "ROLE_GRANT", spec.grantId(), spec.purpose(), spec.policy(),
                    AccessDenialCode.CONFLICT_OF_INTEREST, spec.effective(), spec.correlationId(),
                    "role", "Privileged role conflicts with an overlapping signatory mandate");
        }
        if ("EXTERNAL_AUDITOR".equals(spec.role()) && spec.auditedCompanyId() != null) {
            LocalDate effDate = spec.effective().atZone(CAIRO_ZONE).toLocalDate();
            if (org.hasShareholderConflict(conn, spec.runId(), spec.personId(), spec.auditedCompanyId(), effDate)) {
                denyAndThrow(conn, spec.runId(), null, spec.personId(), auditAction,
                        "ROLE_GRANT", spec.grantId(), spec.purpose(), spec.policy(),
                        AccessDenialCode.CONFLICT_OF_INTEREST, spec.effective(), spec.correlationId(),
                        "role", "Shareholder cannot be granted EXTERNAL_AUDITOR role");
            }
        }
    }

    private Set<String> loadActiveRolesForPerson(
            Connection conn, UUID runId, UUID personId, Instant asOf) throws SQLException {
        String grantSql = """
                WITH RECURSIVE chain(root_id, cur_id, delegated_from, cur_valid, depth) AS (
                    SELECT g.id, g.id, g.delegated_from,
                           (g.effect = 'ALLOW'
                            AND g.effective <= ?
                            AND (g.until IS NULL OR ? < g.until)
                            AND g.revoked IS NULL
                            AND p.status = 'ACTIVE'),
                           0
                    FROM organization.role_grant g
                    JOIN organization.person p ON p.run = g.run AND p.id = g.person
                    WHERE g.run = ? AND g.person = ?
                    UNION ALL
                    SELECT c.root_id, parent.id, parent.delegated_from,
                           (c.cur_valid
                            AND parent.effect = 'ALLOW'
                            AND parent.effective <= ?
                            AND (parent.until IS NULL OR ? < parent.until)
                            AND parent.revoked IS NULL
                            AND pp.status = 'ACTIVE'),
                           c.depth + 1
                    FROM chain c
                    JOIN organization.role_grant parent
                      ON parent.run = ? AND parent.id = c.delegated_from
                    JOIN organization.person pp
                      ON pp.run = parent.run AND pp.id = parent.person
                    WHERE c.delegated_from IS NOT NULL AND c.depth < 64
                )
                SELECT DISTINCT g.role
                FROM organization.role_grant g
                JOIN (
                    SELECT root_id, BOOL_AND(cur_valid) AS all_valid
                    FROM chain
                    GROUP BY root_id
                ) v ON v.root_id = g.id
                WHERE g.run = ? AND g.person = ? AND v.all_valid
                """;
        Set<String> roles = new HashSet<>();
        Timestamp ts = Timestamp.from(asOf);
        try (PreparedStatement ps = conn.prepareStatement(grantSql)) {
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

        // Also include active committee membership roles (e.g., INTERNAL_AUDITOR / EXTERNAL_AUDITOR).
        String memberSql = """
                SELECT DISTINCT m.role
                FROM organization.membership m
                WHERE m.run = ? AND m.person = ? AND m.status = 'ACTIVE'
                  AND m.starts <= ? AND m.ends >= ?
                """;
        Date sqlDate = Date.valueOf(asOf.atZone(CAIRO_ZONE).toLocalDate());
        try (PreparedStatement ps = conn.prepareStatement(memberSql)) {
            ps.setObject(1, runId);
            ps.setObject(2, personId);
            ps.setDate(3, sqlDate);
            ps.setDate(4, sqlDate);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    roles.add(rs.getString(1));
                }
            }
        }
        return roles;
    }

    private List<EvaluatedGrant> loadCandidateGrants(
            Connection conn,
            UUID runId,
            UUID personId,
            String action,
            String purpose,
            String policy,
            Instant asOf) throws SQLException {
        String sql = """
                WITH RECURSIVE chain(
                    root_id, cur_id, delegated_from, depth,
                    node_valid, node_revoked, is_root
                ) AS (
                    SELECT g.id, g.id, g.delegated_from, 0,
                           (g.effective <= ?
                            AND (g.until IS NULL OR ? < g.until)
                            AND g.revoked IS NULL
                            AND p.status = 'ACTIVE'),
                           g.revoked IS NOT NULL,
                           true
                    FROM organization.role_grant g
                    JOIN organization.person p ON p.run = g.run AND p.id = g.person
                    WHERE g.run = ? AND g.person = ? AND g.action = ? AND g.purpose = ? AND g.policy = ?
                    UNION ALL
                    SELECT c.root_id, parent.id, parent.delegated_from, c.depth + 1,
                           (parent.effect = 'ALLOW'
                            AND parent.effective <= ?
                            AND (parent.until IS NULL OR ? < parent.until)
                            AND parent.revoked IS NULL
                            AND pp.status = 'ACTIVE'),
                           parent.revoked IS NOT NULL,
                           false
                    FROM chain c
                    JOIN organization.role_grant parent
                      ON parent.run = ? AND parent.id = c.delegated_from
                    JOIN organization.person pp
                      ON pp.run = parent.run AND pp.id = parent.person
                    WHERE c.delegated_from IS NOT NULL AND c.depth < 64
                ),
                summary AS (
                    SELECT root_id,
                           BOOL_AND(node_valid) AS chain_valid,
                           BOOL_OR(CASE WHEN is_root THEN node_valid ELSE false END) AS self_valid,
                           BOOL_OR(CASE WHEN is_root THEN node_revoked ELSE false END) AS self_revoked,
                           BOOL_OR(CASE WHEN NOT is_root THEN NOT node_valid ELSE false END) AS ancestor_invalid
                    FROM chain
                    GROUP BY root_id
                )
                SELECT g.run, g.id, g.person, g.role, g.action, g.purpose, g.policy, g.effect,
                       g.scope_kind, g.branch, g.book, g.object_ref, g.ceiling, g.daily_cap,
                       g.can_delegate, g.delegation_ceiling, g.delegated_from,
                       g.effective, g.until, g.revoked, g.issuer, g.reviewer, g.version,
                       s.chain_valid, s.self_valid, s.self_revoked, s.ancestor_invalid
                FROM organization.role_grant g
                JOIN summary s ON s.root_id = g.id
                WHERE g.run = ?
                ORDER BY g.effective DESC, g.id ASC
                """;
        List<EvaluatedGrant> out = new ArrayList<>();
        Timestamp ts = Timestamp.from(asOf);
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setTimestamp(1, ts);
            ps.setTimestamp(2, ts);
            ps.setObject(3, runId);
            ps.setObject(4, personId);
            ps.setString(5, action);
            ps.setString(6, purpose);
            ps.setString(7, policy);
            ps.setTimestamp(8, ts);
            ps.setTimestamp(9, ts);
            ps.setObject(10, runId);
            ps.setObject(11, runId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new EvaluatedGrant(
                            mapRoleGrant(rs),
                            rs.getBoolean(24),
                            rs.getBoolean(25),
                            rs.getBoolean(26),
                            rs.getBoolean(27)
                    ));
                }
            }
        }
        return out;
    }

    private ChainStatus inspectDelegationChain(
            Connection conn, UUID runId, UUID grantId, Instant asOf) throws SQLException {
        String sql = """
                WITH RECURSIVE chain(cur_id, delegated_from, depth, node_valid, node_revoked) AS (
                    SELECT g.id, g.delegated_from, 0,
                           (g.effect = 'ALLOW'
                            AND g.effective <= ?
                            AND (g.until IS NULL OR ? < g.until)
                            AND g.revoked IS NULL
                            AND p.status = 'ACTIVE'),
                           g.revoked IS NOT NULL
                    FROM organization.role_grant g
                    JOIN organization.person p ON p.run = g.run AND p.id = g.person
                    WHERE g.run = ? AND g.id = ?
                    UNION ALL
                    SELECT parent.id, parent.delegated_from, c.depth + 1,
                           (parent.effect = 'ALLOW'
                            AND parent.effective <= ?
                            AND (parent.until IS NULL OR ? < parent.until)
                            AND parent.revoked IS NULL
                            AND pp.status = 'ACTIVE'),
                           parent.revoked IS NOT NULL
                    FROM chain c
                    JOIN organization.role_grant parent
                      ON parent.run = ? AND parent.id = c.delegated_from
                    JOIN organization.person pp
                      ON pp.run = parent.run AND pp.id = parent.person
                    WHERE c.delegated_from IS NOT NULL AND c.depth < 64
                )
                SELECT BOOL_AND(node_valid), BOOL_OR(node_revoked) FROM chain
                """;
        Timestamp ts = Timestamp.from(asOf);
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setTimestamp(1, ts);
            ps.setTimestamp(2, ts);
            ps.setObject(3, runId);
            ps.setObject(4, grantId);
            ps.setTimestamp(5, ts);
            ps.setTimestamp(6, ts);
            ps.setObject(7, runId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return new ChainStatus(false, false);
                }
                return new ChainStatus(rs.getBoolean(1), rs.getBoolean(2));
            }
        }
    }

    private Optional<RoleGrantRecord> lockRoleGrant(Connection conn, UUID runId, UUID grantId)
            throws SQLException {
        String sql = """
                SELECT run, id, person, role, action, purpose, policy, effect,
                       scope_kind, branch, book, object_ref, ceiling, daily_cap,
                       can_delegate, delegation_ceiling, delegated_from,
                       effective, until, revoked, issuer, reviewer, version
                FROM organization.role_grant
                WHERE run = ? AND id = ?
                FOR NO KEY UPDATE
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, grantId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRoleGrant(rs)) : Optional.empty();
            }
        }
    }

    public Optional<RoleGrantRecord> findRoleGrant(Connection conn, UUID runId, UUID grantId)
            throws SQLException {
        String sql = """
                SELECT run, id, person, role, action, purpose, policy, effect,
                       scope_kind, branch, book, object_ref, ceiling, daily_cap,
                       can_delegate, delegation_ceiling, delegated_from,
                       effective, until, revoked, issuer, reviewer, version
                FROM organization.role_grant
                WHERE run = ? AND id = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, grantId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRoleGrant(rs)) : Optional.empty();
            }
        }
    }

    public Optional<MandateRecord> findMandate(Connection conn, UUID runId, UUID mandateId)
            throws SQLException {
        String sql = """
                SELECT run, id, company, person, account, book, action, policy,
                       min_amount, ceiling, quorum, daily_cap, effective, until, revoked,
                       verified_by, version
                FROM organization.mandate
                WHERE run = ? AND id = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, mandateId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapMandate(rs)) : Optional.empty();
            }
        }
    }

    private List<MandateRecord> loadAndLockAccountMandates(
            Connection conn, UUID runId, UUID companyId, UUID accountId, String action, String policy)
            throws SQLException {
        String sql = """
                SELECT run, id, company, person, account, book, action, policy,
                       min_amount, ceiling, quorum, daily_cap, effective, until, revoked,
                       verified_by, version
                FROM organization.mandate
                WHERE run = ? AND company = ? AND account = ? AND action = ? AND policy = ?
                ORDER BY id ASC
                FOR SHARE
                """;
        List<MandateRecord> list = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, companyId);
            ps.setObject(3, accountId);
            ps.setString(4, action);
            ps.setString(5, policy);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(mapMandate(rs));
                }
            }
        }
        return list;
    }

    private boolean hasExistingApprovalForPerson(
            Connection conn, UUID runId, UUID revisionId, UUID personId) throws SQLException {
        String sql = """
                SELECT 1 FROM organization.approval
                WHERE run = ? AND revision = ? AND person = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, revisionId);
            ps.setObject(3, personId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static void lockAuthority(Connection conn, UUID run, UUID actor) throws SQLException {
        // Lock the identity before reading the grant set. Issuers lock the
        // same grantee exclusively, so a new deny cannot slip into a decision.
        try (var ps = conn.prepareStatement("""
                SELECT a.id FROM organization.actor a
                JOIN organization.person p ON p.run=a.run AND p.id=a.person
                WHERE a.run=? AND a.id=? FOR SHARE OF a,p
                """)) {
            ps.setObject(1, run);
            ps.setObject(2, actor);
            ps.executeQuery().close();
        }
        try (var ps = conn.prepareStatement("""
                WITH RECURSIVE grants(id,parent) AS (
                    SELECT g.id,g.delegated_from FROM organization.role_grant g
                    JOIN organization.actor a ON a.run=g.run AND a.person=g.person
                    WHERE a.run=? AND a.id=?
                    UNION
                    SELECT g.id,g.delegated_from FROM organization.role_grant g
                    JOIN grants c ON c.parent=g.id WHERE g.run=?
                )
                SELECT g.id FROM organization.role_grant g
                JOIN organization.person p ON p.run=g.run AND p.id=g.person
                JOIN grants c ON c.id=g.id WHERE g.run=? ORDER BY g.id FOR SHARE OF g,p
                """)) {
            ps.setObject(1, run);
            ps.setObject(2, actor);
            ps.setObject(3, run);
            ps.setObject(4, run);
            ps.executeQuery().close();
        }
        try (var ps = conn.prepareStatement("""
                SELECT m.id FROM organization.membership m
                JOIN organization.actor a ON a.run = m.run AND a.person = m.person
                WHERE a.run = ? AND a.id = ?
                ORDER BY m.id
                FOR SHARE OF m
                """)) {
            ps.setObject(1, run);
            ps.setObject(2, actor);
            ps.executeQuery().close();
        }
    }

    private static AccessRequest signatureRequest(ApprovalCommand cmd, UUID actor) {
        return AccessRequest.of(cmd.runId(), actor, cmd.action(), cmd.purpose(), cmd.policy(),
                "ACCOUNT", cmd.accountId(), null, cmd.book(), cmd.amountPiastres(),
                cmd.decidedAt(), cmd.correlationId(), true);
    }

    private void lockRound(Connection conn, ApprovalCommand cmd, UUID person) throws SQLException {
        try (var ps = conn.prepareStatement("""
                INSERT INTO organization.approval_round AS r(run,revision,terms)
                VALUES (?,?,jsonb_build_array(?,?,?,?,?,?,?,?,?,?))
                ON CONFLICT(run,revision) DO UPDATE SET terms=r.terms
                WHERE NOT r.terminal AND r.terms=excluded.terms
                """)) {
            ps.setObject(1, cmd.runId());
            ps.setObject(2, cmd.revisionId());
            ps.setObject(3, cmd.instructionId());
            ps.setInt(4, cmd.revisionNo());
            ps.setObject(5, cmd.makerPersonId());
            ps.setObject(6, cmd.companyId());
            ps.setObject(7, cmd.accountId());
            ps.setString(8, cmd.book().name());
            ps.setString(9, cmd.action());
            ps.setString(10, cmd.purpose());
            ps.setString(11, cmd.policy());
            ps.setLong(12, cmd.amountPiastres());
            if (ps.executeUpdate() != 1) {
                denyAndThrow(conn, cmd.runId(), cmd.actorId(), person, cmd.action(), "INSTRUCTION_REVISION",
                        cmd.revisionId(), cmd.purpose(), cmd.policy(), AccessDenialCode.STALE_REVISION,
                        cmd.decidedAt(), cmd.correlationId(), "revision", "Revision closed or terms changed");
            }
        }
    }

    private List<AccessDecision> liveApprovals(Connection conn, ApprovalCommand cmd,
            List<MandateRecord> mandates, AccessDecision grant) throws SQLException {
        List<AccessDecision> live = new ArrayList<>();
        try (var ps = conn.prepareStatement("""
                SELECT person, actor, mandate, role_grant FROM organization.approval
                WHERE run=? AND revision=? AND decision='APPROVE' AND decided<=? ORDER BY person
                """)) {
            ps.setObject(1, cmd.runId());
            ps.setObject(2, cmd.revisionId());
            ps.setTimestamp(3, Timestamp.from(cmd.decidedAt()));
            try (var rs = ps.executeQuery()) {
                while (rs.next()) {
                    UUID actor = rs.getObject("actor", UUID.class);
                    UUID person = rs.getObject("person", UUID.class);
                    UUID mandate = rs.getObject("mandate", UUID.class);
                    if (mandates.stream().noneMatch(m -> m.id().equals(mandate)
                            && m.personId().equals(person) && m.book() == cmd.book() && m.revoked() == null
                            && !cmd.decidedAt().isBefore(m.effective())
                            && (m.until() == null || cmd.decidedAt().isBefore(m.until()))
                            && cmd.amountPiastres() >= m.minAmountPiastres()
                            && cmd.amountPiastres() <= m.ceilingPiastres())) continue;
                    if (actor.equals(cmd.actorId())) {
                        live.add(grant);
                        continue;
                    }
                    AccessDecision current = authorize(conn, signatureRequest(cmd, actor));
                    Set<String> prevRoles = loadActiveRolesForPerson(conn, cmd.runId(), person, cmd.decidedAt());
                    if (current.allowed() && person.equals(current.personId())
                            && current.grantId().equals(rs.getObject("role_grant", UUID.class))
                            && !AccessPolicy.hasPrivilegedNonPaymentRole(prevRoles)
                            && !AccessPolicy.hasAnyRoleConflict(prevRoles)
                            && !AccessPolicy.hasUnknownRole(prevRoles)) {
                        live.add(current);
                    }
                }
            }
        }
        return live;
    }

    private int countActiveCommitteeMembersByRole(
            Connection conn, UUID runId, UUID committeeId, String role, LocalDate date) throws SQLException {
        String sql = """
                SELECT COUNT(DISTINCT m.person)
                FROM organization.membership m
                JOIN organization.person p ON p.run = m.run AND p.id = m.person
                WHERE m.run = ? AND m.committee = ? AND m.role = ?
                  AND m.status = 'ACTIVE' AND p.status = 'ACTIVE'
                  AND m.starts <= ? AND m.ends >= ?
                """;
        Date sqlDate = Date.valueOf(date);
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, committeeId);
            ps.setString(3, role);
            ps.setDate(4, sqlDate);
            ps.setDate(5, sqlDate);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private void insertGrantRow(Connection conn, String sql, RoleGrantSpec spec, UUID delegatedFrom)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            int i = 1;
            ps.setObject(i++, spec.runId());
            ps.setObject(i++, spec.grantId());
            ps.setObject(i++, spec.personId());
            ps.setString(i++, spec.role());
            ps.setString(i++, spec.action());
            ps.setString(i++, spec.purpose());
            ps.setString(i++, spec.policy());
            ps.setString(i++, spec.effect().name());
            ps.setString(i++, spec.scopeKind().name());
            if (spec.branchId() != null) {
                ps.setObject(i++, spec.branchId());
            } else {
                ps.setNull(i++, Types.OTHER);
            }
            if (spec.book() != null) {
                ps.setString(i++, spec.book().name());
            } else {
                ps.setNull(i++, Types.VARCHAR);
            }
            if (spec.objectRef() != null) {
                ps.setObject(i++, spec.objectRef());
            } else {
                ps.setNull(i++, Types.OTHER);
            }
            if (spec.ceilingPiastres() != null) {
                ps.setLong(i++, spec.ceilingPiastres());
            } else {
                ps.setNull(i++, Types.BIGINT);
            }
            if (spec.dailyCapPiastres() != null) {
                ps.setLong(i++, spec.dailyCapPiastres());
            } else {
                ps.setNull(i++, Types.BIGINT);
            }
            ps.setBoolean(i++, spec.canDelegate());
            if (spec.delegationCeilingPiastres() != null) {
                ps.setLong(i++, spec.delegationCeilingPiastres());
            } else {
                ps.setNull(i++, Types.BIGINT);
            }
            if (delegatedFrom != null) {
                ps.setObject(i++, delegatedFrom);
            }
            ps.setTimestamp(i++, Timestamp.from(spec.effective()));
            if (spec.until() != null) {
                ps.setTimestamp(i++, Timestamp.from(spec.until()));
            } else {
                ps.setNull(i++, Types.TIMESTAMP_WITH_TIMEZONE);
            }
            ps.setObject(i++, spec.issuerPersonId());
            ps.setObject(i++, spec.reviewerPersonId());
            ps.setObject(i++, spec.correlationId());
            ps.executeUpdate();
        }
    }

    private void denyAndThrow(
            Connection conn,
            UUID runId,
            UUID actorId,
            UUID personId,
            String action,
            String resourceType,
            UUID resourceId,
            String purpose,
            String policy,
            AccessDenialCode code,
            Instant at,
            UUID correlationId,
            String safeField,
            String message) throws SQLException {
        denyAndThrowWithSubject(conn, runId, actorId, personId, null, action, resourceType, resourceId,
                purpose, policy, code, at, correlationId, safeField, message);
    }

    private void denyAndThrowWithSubject(
            Connection conn,
            UUID runId,
            UUID actorId,
            UUID personId,
            String subjectRef,
            String action,
            String resourceType,
            UUID resourceId,
            String purpose,
            String policy,
            AccessDenialCode code,
            Instant at,
            UUID correlationId,
            String safeField,
            String message) throws SQLException {
        Map<String, Object> details = new HashMap<>();
        details.put("field", safeField);
        details.put("message", message);
        audit.recordDenial(conn, runId, actorId, personId, subjectRef,
                action, resourceType, resourceId, purpose, policy,
                code, at, correlationId, details);
        throw new AccessDeniedException(code, correlationId, safeField, message);
    }

    private static RoleGrantRecord mapRoleGrant(ResultSet rs) throws SQLException {
        String bookStr = rs.getString(11);
        long ceilVal = rs.getLong(13);
        Long ceiling = rs.wasNull() ? null : ceilVal;
        long capVal = rs.getLong(14);
        Long dailyCap = rs.wasNull() ? null : capVal;
        long delCeilVal = rs.getLong(16);
        Long delCeiling = rs.wasNull() ? null : delCeilVal;
        Timestamp untilTs = rs.getTimestamp(19);
        Timestamp revokedTs = rs.getTimestamp(20);
        return new RoleGrantRecord(
                rs.getObject(1, UUID.class),
                rs.getObject(2, UUID.class),
                rs.getObject(3, UUID.class),
                rs.getString(4),
                rs.getString(5),
                rs.getString(6),
                rs.getString(7),
                GrantEffect.valueOf(rs.getString(8)),
                ScopeKind.valueOf(rs.getString(9)),
                rs.getObject(10, UUID.class),
                bookStr != null ? Book.valueOf(bookStr) : null,
                rs.getObject(12, UUID.class),
                ceiling,
                dailyCap,
                rs.getBoolean(15),
                delCeiling,
                rs.getObject(17, UUID.class),
                rs.getTimestamp(18).toInstant(),
                untilTs != null ? untilTs.toInstant() : null,
                revokedTs != null ? revokedTs.toInstant() : null,
                rs.getObject(21, UUID.class),
                rs.getObject(22, UUID.class),
                rs.getLong(23)
        );
    }

    private static MandateRecord mapMandate(ResultSet rs) throws SQLException {
        long dailyCapVal = rs.getLong(12);
        Long dailyCap = rs.wasNull() ? null : dailyCapVal;
        Timestamp untilTs = rs.getTimestamp(14);
        Timestamp revokedTs = rs.getTimestamp(15);
        return new MandateRecord(
                rs.getObject(1, UUID.class),
                rs.getObject(2, UUID.class),
                rs.getObject(3, UUID.class),
                rs.getObject(4, UUID.class),
                rs.getObject(5, UUID.class),
                Book.valueOf(rs.getString(6)),
                rs.getString(7),
                rs.getString(8),
                rs.getLong(9),
                rs.getLong(10),
                rs.getInt(11),
                dailyCap,
                rs.getTimestamp(13).toInstant(),
                untilTs != null ? untilTs.toInstant() : null,
                revokedTs != null ? revokedTs.toInstant() : null,
                rs.getObject(16, UUID.class),
                rs.getLong(17)
        );
    }

    private record EvaluatedGrant(
            RoleGrantRecord grant,
            boolean chainValid,
            boolean selfValid,
            boolean selfRevoked,
            boolean ancestorInvalid) {}

    private record ChainStatus(boolean valid, boolean revoked) {}
}
