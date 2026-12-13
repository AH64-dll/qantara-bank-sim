package bank.accounts;

import bank.access.AccessDecision;
import bank.access.AccessRequest;
import bank.access.AccessService;
import bank.access.BeneficialOwner;
import bank.accounting.Book;
import java.math.BigDecimal;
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
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Transaction-participating JDBC service for synthetic parties, corporate ownership,
 * beneficial owner resolution (EG04, EG09) and account party links (accounts.party_link).
 * All state-changing operations enforce live F3 authorization and preserve immutable audit evidence.
 */
public final class PartyService {

    private final AccessService accessService;

    public PartyService() {
        this(new AccessService());
    }

    public PartyService(AccessService accessService) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
    }

    public UUID createPerson(
            Connection conn,
            UUID runId,
            UUID personId,
            String alias,
            String syntheticRef,
            UUID branchId,
            UUID actorId,
            Instant asOf,
            UUID correlationId) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(personId, "personId");
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(asOf, "asOf");
        Objects.requireNonNull(correlationId, "correlationId");

        AccountJdbcSupport.requireActiveTransaction(conn, correlationId);
        AccountJdbcSupport.requireNonBlank(alias, "alias", correlationId);
        AccountJdbcSupport.requireNonBlank(syntheticRef, "syntheticRef", correlationId);

        AccessDecision auth = accessService.requireAuthorized(conn, AccessRequest.of(
                runId,
                actorId,
                AccountPolicy.ACTION_CREATE_PERSON,
                AccountPolicy.PURPOSE_PARTY_ONBOARDING,
                AccountPolicy.POLICY_ORG_1,
                "PERSON",
                personId,
                branchId,
                null,
                null,
                asOf,
                correlationId,
                false));

        try {
            accessService.organization().createPerson(conn, runId, personId, alias.trim(), "ACTIVE", syntheticRef.trim());
        } catch (SQLException ex) {
            throw AccountException.fromSql(ex, correlationId, "createPerson");
        }

        accessService.audit().recordInTransaction(
                conn,
                runId,
                auth.actorId(),
                auth.personId(),
                null,
                AccountPolicy.ACTION_CREATE_PERSON,
                "PERSON",
                personId,
                AccountPolicy.PURPOSE_PARTY_ONBOARDING,
                AccountPolicy.POLICY_ORG_1,
                "ALLOW",
                "PERSON_CREATED",
                asOf,
                correlationId,
                Map.of("syntheticRef", syntheticRef.trim()));
        return personId;
    }

    public UUID createCompany(
            Connection conn,
            UUID runId,
            UUID companyId,
            String registryRef,
            String name,
            UUID branchId,
            UUID actorId,
            Instant asOf,
            UUID correlationId) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(companyId, "companyId");
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(asOf, "asOf");
        Objects.requireNonNull(correlationId, "correlationId");

        AccountJdbcSupport.requireActiveTransaction(conn, correlationId);
        AccountJdbcSupport.requireNonBlank(registryRef, "registryRef", correlationId);
        AccountJdbcSupport.requireNonBlank(name, "name", correlationId);

        AccessDecision auth = accessService.requireAuthorized(conn, AccessRequest.of(
                runId,
                actorId,
                AccountPolicy.ACTION_CREATE_COMPANY,
                AccountPolicy.PURPOSE_PARTY_ONBOARDING,
                AccountPolicy.POLICY_ORG_1,
                "COMPANY",
                companyId,
                branchId,
                null,
                null,
                asOf,
                correlationId,
                false));

        try {
            accessService.organization().createCompany(conn, runId, companyId, registryRef.trim(), name.trim(), "ACTIVE");
        } catch (SQLException ex) {
            throw AccountException.fromSql(ex, correlationId, "createCompany");
        }

        accessService.audit().recordInTransaction(
                conn,
                runId,
                auth.actorId(),
                auth.personId(),
                null,
                AccountPolicy.ACTION_CREATE_COMPANY,
                "COMPANY",
                companyId,
                AccountPolicy.PURPOSE_PARTY_ONBOARDING,
                AccountPolicy.POLICY_ORG_1,
                "ALLOW",
                "COMPANY_CREATED",
                asOf,
                correlationId,
                Map.of("registryRef", registryRef.trim()));
        return companyId;
    }

    public UUID recordPersonOwnership(
            Connection conn,
            UUID runId,
            UUID ownershipId,
            UUID companyId,
            UUID ownerPersonId,
            BigDecimal share,
            LocalDate effective,
            LocalDate until,
            UUID branchId,
            UUID actorId,
            Instant asOf,
            UUID correlationId) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(ownershipId, "ownershipId");
        Objects.requireNonNull(companyId, "companyId");
        Objects.requireNonNull(ownerPersonId, "ownerPersonId");
        Objects.requireNonNull(share, "share");
        Objects.requireNonNull(effective, "effective");
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(asOf, "asOf");
        Objects.requireNonNull(correlationId, "correlationId");

        AccountJdbcSupport.requireActiveTransaction(conn, correlationId);

        AccessDecision auth = accessService.requireAuthorized(conn, AccessRequest.of(
                runId,
                actorId,
                AccountPolicy.ACTION_RECORD_OWNERSHIP,
                AccountPolicy.PURPOSE_PARTY_ONBOARDING,
                AccountPolicy.POLICY_ORG_1,
                "COMPANY",
                companyId,
                branchId,
                null,
                null,
                asOf,
                correlationId,
                false));

        try {
            accessService.organization().recordPersonOwnership(
                    conn, runId, ownershipId, companyId, ownerPersonId, share, effective, until);
        } catch (SQLException ex) {
            throw AccountException.fromSql(ex, correlationId, "recordPersonOwnership");
        }

        accessService.audit().recordInTransaction(
                conn,
                runId,
                auth.actorId(),
                auth.personId(),
                null,
                AccountPolicy.ACTION_RECORD_OWNERSHIP,
                "COMPANY",
                companyId,
                AccountPolicy.PURPOSE_PARTY_ONBOARDING,
                AccountPolicy.POLICY_ORG_1,
                "ALLOW",
                "PERSON_OWNERSHIP_RECORDED",
                asOf,
                correlationId,
                Map.of("ownershipId", ownershipId.toString(), "ownerPersonId", ownerPersonId.toString(), "share", share.toPlainString()));
        return ownershipId;
    }

    public UUID recordCompanyOwnership(
            Connection conn,
            UUID runId,
            UUID ownershipId,
            UUID companyId,
            UUID parentCompanyId,
            BigDecimal share,
            LocalDate effective,
            LocalDate until,
            UUID branchId,
            UUID actorId,
            Instant asOf,
            UUID correlationId) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(ownershipId, "ownershipId");
        Objects.requireNonNull(companyId, "companyId");
        Objects.requireNonNull(parentCompanyId, "parentCompanyId");
        Objects.requireNonNull(share, "share");
        Objects.requireNonNull(effective, "effective");
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(asOf, "asOf");
        Objects.requireNonNull(correlationId, "correlationId");

        AccountJdbcSupport.requireActiveTransaction(conn, correlationId);

        AccessDecision auth = accessService.requireAuthorized(conn, AccessRequest.of(
                runId,
                actorId,
                AccountPolicy.ACTION_RECORD_OWNERSHIP,
                AccountPolicy.PURPOSE_PARTY_ONBOARDING,
                AccountPolicy.POLICY_ORG_1,
                "COMPANY",
                companyId,
                branchId,
                null,
                null,
                asOf,
                correlationId,
                false));

        try {
            accessService.organization().recordCompanyOwnership(
                    conn, runId, ownershipId, companyId, parentCompanyId, share, effective, until);
        } catch (SQLException ex) {
            throw AccountException.fromSql(ex, correlationId, "recordCompanyOwnership");
        }

        accessService.audit().recordInTransaction(
                conn,
                runId,
                auth.actorId(),
                auth.personId(),
                null,
                AccountPolicy.ACTION_RECORD_OWNERSHIP,
                "COMPANY",
                companyId,
                AccountPolicy.PURPOSE_PARTY_ONBOARDING,
                AccountPolicy.POLICY_ORG_1,
                "ALLOW",
                "COMPANY_OWNERSHIP_RECORDED",
                asOf,
                correlationId,
                Map.of("ownershipId", ownershipId.toString(), "parentCompanyId", parentCompanyId.toString(), "share", share.toPlainString()));
        return ownershipId;
    }

    /**
     * Resolves and verifies natural-person beneficial owners of a company at asOfDate (EG09, EG04).
     * Rejects companies with no natural-person beneficial owners, unresolved corporate parent layers,
     * or inactive beneficial owner persons.
     */
    public List<BeneficialOwner> resolveAndVerifyBeneficialOwners(
            Connection conn,
            UUID runId,
            UUID companyId,
            LocalDate asOfDate,
            UUID correlationId) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(companyId, "companyId");
        Objects.requireNonNull(asOfDate, "asOfDate");
        Objects.requireNonNull(correlationId, "correlationId");

        List<BeneficialOwner> resolved = accessService.organization()
                .resolveBeneficialOwners(conn, runId, companyId, asOfDate);
        if (resolved.isEmpty()) {
            throw new AccountException(
                    AccountErrorCode.BENEFICIAL_OWNER_MISSING,
                    correlationId,
                    "companyId",
                    "Company has no resolved natural-person beneficial owners on " + asOfDate);
        }

        if (hasUnresolvedCorporateOwnershipLayer(conn, runId, companyId, asOfDate)) {
            throw new AccountException(
                    AccountErrorCode.UNRESOLVED_BENEFICIAL_OWNERSHIP,
                    correlationId,
                    "companyId",
                    "Corporate ownership chain contains a parent company with no resolved owners on " + asOfDate);
        }

        for (BeneficialOwner bo : resolved) {
            String status = lookupPersonStatus(conn, runId, bo.personId())
                    .orElseThrow(() -> new AccountException(
                            AccountErrorCode.BENEFICIAL_OWNER_INACTIVE,
                            correlationId,
                            "beneficialOwners",
                            "Resolved beneficial owner person is missing in run"));
            if (!"ACTIVE".equals(status)) {
                throw new AccountException(
                        AccountErrorCode.BENEFICIAL_OWNER_INACTIVE,
                        correlationId,
                        "beneficialOwners",
                        "Resolved beneficial owner person is not ACTIVE (status=" + status + ")");
            }
        }
        return List.copyOf(resolved);
    }

    /**
     * Links an additional natural person (e.g., SIGNATORY, PREPARER, BENEFICIAL_OWNER, GUARDIAN)
     * to an existing non-closed account. Enforces live F3 authorization and preserves immutable audit evidence.
     */
    public PartyLinkRecord linkPersonToAccount(
            Connection conn,
            UUID runId,
            UUID linkId,
            UUID accountId,
            UUID personId,
            PartyCapacity capacity,
            Instant effective,
            UUID actorId,
            Instant asOf,
            UUID correlationId) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(linkId, "linkId");
        Objects.requireNonNull(accountId, "accountId");
        Objects.requireNonNull(personId, "personId");
        Objects.requireNonNull(capacity, "capacity");
        Objects.requireNonNull(effective, "effective");
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(asOf, "asOf");
        Objects.requireNonNull(correlationId, "correlationId");

        AccountJdbcSupport.requireActiveTransaction(conn, correlationId);
        if (capacity == PartyCapacity.OWNER) {
            throw new AccountException(
                    AccountErrorCode.INVALID_PARTY_LINK,
                    correlationId,
                    "capacity",
                    "Account OWNER link is established at account opening and cannot be added later");
        }

        AccountScope scope = lockAccountScope(conn, runId, accountId, correlationId);
        if (scope.status() == AccountStatus.CLOSED) {
            throw new AccountException(
                    AccountErrorCode.ACCOUNT_CLOSED,
                    correlationId,
                    "accountId",
                    "Cannot add party link to a CLOSED account");
        }

        AccessDecision auth = accessService.requireAuthorized(conn, AccessRequest.of(
                runId,
                actorId,
                AccountPolicy.ACTION_LINK_PARTY,
                AccountPolicy.PURPOSE_ACCOUNT_LIFECYCLE,
                AccountPolicy.POLICY_ORG_1,
                "ACCOUNT",
                accountId,
                scope.branchId(),
                AccountJdbcSupport.toAccessBook(scope.book()),
                null,
                asOf,
                correlationId,
                false));

        String personStatus = lookupPersonStatus(conn, runId, personId)
                .orElseThrow(() -> new AccountException(
                        AccountErrorCode.OWNER_NOT_FOUND, correlationId, "personId", "Person not found in run"));
        if (!"ACTIVE".equals(personStatus)) {
            throw new AccountException(
                    AccountErrorCode.OWNER_INACTIVE,
                    correlationId,
                    "personId",
                    "Person is not ACTIVE (status=" + personStatus + ")");
        }

        PartyLinkRecord created = insertPartyLink(
                conn, runId, linkId, accountId, personId, null, capacity, effective, actorId, correlationId);

        accessService.audit().recordInTransaction(
                conn,
                runId,
                auth.actorId(),
                auth.personId(),
                null,
                AccountPolicy.ACTION_LINK_PARTY,
                "ACCOUNT",
                accountId,
                AccountPolicy.PURPOSE_ACCOUNT_LIFECYCLE,
                AccountPolicy.POLICY_ORG_1,
                "ALLOW",
                "PARTY_LINKED",
                asOf,
                correlationId,
                Map.of("linkId", linkId.toString(), "personId", personId.toString(), "capacity", capacity.name()));
        return created;
    }

    /**
     * Ends an active non-OWNER party link on an account by setting its until timestamp.
     * Preserves immutable creation actor/correlation evidence and increments version.
     */
    public PartyLinkRecord endPartyLink(
            Connection conn,
            UUID runId,
            UUID linkId,
            long expectedVersion,
            Instant until,
            UUID actorId,
            Instant asOf,
            UUID correlationId) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(linkId, "linkId");
        Objects.requireNonNull(until, "until");
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(asOf, "asOf");
        Objects.requireNonNull(correlationId, "correlationId");

        AccountJdbcSupport.requireActiveTransaction(conn, correlationId);

        PartyLinkRecord link = lockPartyLink(conn, runId, linkId, correlationId);
        if (link.version() != expectedVersion) {
            throw new AccountException(
                    AccountErrorCode.STALE_VERSION,
                    correlationId,
                    "version",
                    "Party link version mismatch: expected " + expectedVersion + " but found " + link.version());
        }
        if (link.until() != null) {
            throw new AccountException(
                    AccountErrorCode.INVALID_PARTY_LINK,
                    correlationId,
                    "linkId",
                    "Party link has already ended");
        }
        if (!until.isAfter(link.effective())) {
            throw new AccountException(
                    AccountErrorCode.INVALID_PARTY_LINK,
                    correlationId,
                    "until",
                    "Party link end instant must be strictly after effective instant");
        }

        AccountScope scope = lockAccountScope(conn, runId, link.accountId(), correlationId);
        if (link.capacity() == PartyCapacity.OWNER && scope.status() != AccountStatus.CLOSED) {
            throw new AccountException(
                    AccountErrorCode.INVALID_PARTY_LINK,
                    correlationId,
                    "capacity",
                    "Cannot end OWNER party link while account is not CLOSED");
        }

        AccessDecision auth = accessService.requireAuthorized(conn, AccessRequest.of(
                runId,
                actorId,
                AccountPolicy.ACTION_REVOKE_PARTY_LINK,
                AccountPolicy.PURPOSE_ACCOUNT_LIFECYCLE,
                AccountPolicy.POLICY_ORG_1,
                "ACCOUNT",
                link.accountId(),
                scope.branchId(),
                AccountJdbcSupport.toAccessBook(scope.book()),
                null,
                asOf,
                correlationId,
                false));

        String sql = """
                UPDATE accounts.party_link
                SET until = ?, version = version + 1, updated_at = now()
                WHERE run = ? AND id = ?
                RETURNING run, id, account, person, company, capacity, effective, until,
                          version, created_at, updated_at, actor, correlation
                """;
        PartyLinkRecord updated;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setTimestamp(1, Timestamp.from(until));
            ps.setObject(2, runId);
            ps.setObject(3, linkId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                updated = mapPartyLink(rs);
            }
        } catch (SQLException ex) {
            throw AccountException.fromSql(ex, correlationId, "endPartyLink");
        }

        accessService.audit().recordInTransaction(
                conn,
                runId,
                auth.actorId(),
                auth.personId(),
                null,
                AccountPolicy.ACTION_REVOKE_PARTY_LINK,
                "ACCOUNT",
                link.accountId(),
                AccountPolicy.PURPOSE_ACCOUNT_LIFECYCLE,
                AccountPolicy.POLICY_ORG_1,
                "ALLOW",
                "PARTY_LINK_ENDED",
                asOf,
                correlationId,
                Map.of("linkId", linkId.toString(), "capacity", link.capacity().name(), "until", until.toString()));
        return updated;
    }

    public List<PartyLinkRecord> listActivePartyLinks(
            Connection conn, UUID runId, UUID accountId, Instant asOf) throws SQLException {
        String sql = """
                SELECT run, id, account, person, company, capacity, effective, until,
                       version, created_at, updated_at, actor, correlation
                FROM accounts.party_link
                WHERE run = ? AND account = ?
                  AND effective <= ?
                  AND (until IS NULL OR until > ?)
                ORDER BY effective ASC, id ASC
                """;
        List<PartyLinkRecord> list = new ArrayList<>();
        Timestamp ts = Timestamp.from(asOf);
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, accountId);
            ps.setTimestamp(3, ts);
            ps.setTimestamp(4, ts);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(mapPartyLink(rs));
                }
            }
        }
        return list;
    }

    public List<PartyLinkRecord> listAllPartyLinks(Connection conn, UUID runId, UUID accountId) throws SQLException {
        String sql = """
                SELECT run, id, account, person, company, capacity, effective, until,
                       version, created_at, updated_at, actor, correlation
                FROM accounts.party_link
                WHERE run = ? AND account = ?
                ORDER BY effective ASC, id ASC
                """;
        List<PartyLinkRecord> list = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, accountId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(mapPartyLink(rs));
                }
            }
        }
        return list;
    }

    PartyLinkRecord insertPartyLink(
            Connection conn,
            UUID runId,
            UUID linkId,
            UUID accountId,
            UUID personId,
            UUID companyId,
            PartyCapacity capacity,
            Instant effective,
            UUID actorId,
            UUID correlationId) throws SQLException {
        String sql = """
                INSERT INTO accounts.party_link (
                    run, id, account, person, company, capacity, effective, until, actor, correlation
                ) VALUES (?, ?, ?, ?, ?, ?, ?, NULL, ?, ?)
                RETURNING run, id, account, person, company, capacity, effective, until,
                          version, created_at, updated_at, actor, correlation
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, linkId);
            ps.setObject(3, accountId);
            if (personId != null) {
                ps.setObject(4, personId);
            } else {
                ps.setNull(4, Types.OTHER);
            }
            if (companyId != null) {
                ps.setObject(5, companyId);
            } else {
                ps.setNull(5, Types.OTHER);
            }
            ps.setString(6, capacity.name());
            ps.setTimestamp(7, Timestamp.from(effective));
            ps.setObject(8, actorId);
            ps.setObject(9, correlationId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return mapPartyLink(rs);
            }
        } catch (SQLException ex) {
            throw AccountException.fromSql(ex, correlationId, "insertPartyLink");
        }
    }

    Optional<String> lookupPersonStatus(Connection conn, UUID runId, UUID personId) throws SQLException {
        String sql = "SELECT status FROM organization.person WHERE run = ? AND id = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, personId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(rs.getString(1)) : Optional.empty();
            }
        }
    }

    Optional<String> lookupCompanyStatus(Connection conn, UUID runId, UUID companyId) throws SQLException {
        String sql = "SELECT status FROM organization.company WHERE run = ? AND id = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, companyId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(rs.getString(1)) : Optional.empty();
            }
        }
    }

    private boolean hasUnresolvedCorporateOwnershipLayer(
            Connection conn, UUID runId, UUID companyId, LocalDate asOfDate) throws SQLException {
        String sql = """
                WITH RECURSIVE corp_parents(parent_company, depth) AS (
                    SELECT o.parent, 1
                    FROM organization.ownership o
                    WHERE o.run = ?
                      AND o.company = ?
                      AND o.parent IS NOT NULL
                      AND o.effective <= ?
                      AND (o.until IS NULL OR o.until >= ?)
                    UNION
                    SELECT o.parent, cp.depth + 1
                    FROM organization.ownership o
                    JOIN corp_parents cp ON o.run = ? AND o.company = cp.parent_company
                    WHERE o.parent IS NOT NULL
                      AND cp.depth < 32
                      AND o.effective <= ?
                      AND (o.until IS NULL OR o.until >= ?)
                )
                SELECT 1
                FROM corp_parents cp
                WHERE NOT EXISTS (
                    SELECT 1
                    FROM organization.ownership child
                    WHERE child.run = ?
                      AND child.company = cp.parent_company
                      AND child.effective <= ?
                      AND (child.until IS NULL OR child.until >= ?)
                )
                LIMIT 1
                """;
        Date sqlDate = Date.valueOf(asOfDate);
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, companyId);
            ps.setDate(3, sqlDate);
            ps.setDate(4, sqlDate);
            ps.setObject(5, runId);
            ps.setDate(6, sqlDate);
            ps.setDate(7, sqlDate);
            ps.setObject(8, runId);
            ps.setDate(9, sqlDate);
            ps.setDate(10, sqlDate);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private AccountScope lockAccountScope(
            Connection conn, UUID runId, UUID accountId, UUID correlationId) throws SQLException {
        String sql = """
                SELECT branch, book, status
                FROM accounts.account
                WHERE run = ? AND id = ?
                FOR SHARE
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, accountId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new AccountException(
                            AccountErrorCode.ACCOUNT_NOT_FOUND, correlationId, "accountId", "Account not found in run");
                }
                return new AccountScope(
                        rs.getObject(1, UUID.class),
                        Book.valueOf(rs.getString(2)),
                        AccountStatus.valueOf(rs.getString(3)));
            }
        }
    }

    private PartyLinkRecord lockPartyLink(
            Connection conn, UUID runId, UUID linkId, UUID correlationId) throws SQLException {
        String sql = """
                SELECT run, id, account, person, company, capacity, effective, until,
                       version, created_at, updated_at, actor, correlation
                FROM accounts.party_link
                WHERE run = ? AND id = ?
                FOR UPDATE
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, linkId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new AccountException(
                            AccountErrorCode.PARTY_LINK_NOT_FOUND, correlationId, "linkId", "Party link not found in run");
                }
                return mapPartyLink(rs);
            }
        }
    }

    private static PartyLinkRecord mapPartyLink(ResultSet rs) throws SQLException {
        Timestamp until = rs.getTimestamp(8);
        return new PartyLinkRecord(
                rs.getObject(1, UUID.class),
                rs.getObject(2, UUID.class),
                rs.getObject(3, UUID.class),
                rs.getObject(4, UUID.class),
                rs.getObject(5, UUID.class),
                PartyCapacity.valueOf(rs.getString(6)),
                rs.getTimestamp(7).toInstant(),
                until != null ? until.toInstant() : null,
                rs.getLong(9),
                rs.getTimestamp(10).toInstant(),
                rs.getTimestamp(11).toInstant(),
                rs.getObject(12, UUID.class),
                rs.getObject(13, UUID.class));
    }

    private record AccountScope(UUID branchId, Book book, AccountStatus status) {}
}
