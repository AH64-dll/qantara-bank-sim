package bank.accounts;

import bank.access.AccessDecision;
import bank.access.AccessDenialCode;
import bank.access.AccessDeniedException;
import bank.access.AccessRequest;
import bank.access.AccessService;
import bank.access.BeneficialOwner;
import bank.accounting.AccountPosition;
import bank.accounting.Book;
import bank.accounting.PositionService;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Transaction-participating JDBC service for D1 current account lifecycle (AC01 individual
 * and AC02 SME/corporate current accounts).
 *
 * Enforces:
 * - Live F3 authorization for all mutations and authorized reads (ORG-1, EG07).
 * - Independent identity verification (maker != verifier across all logins, verifier != owner/BO).
 * - Active branch verification and template book/date/segment/branch/review eligibility (EG12).
 * - Natural-person beneficial owner resolution and linkage for company accounts (EG04, EG09).
 * - Atomic PositionService.createPosition inside the same caller-managed JDBC transaction.
 * - Account freeze/unfreeze and zero-only closure after holds and unresolved claims resolve.
 * - Immutable actor/correlation evidence on rows and append-only controls.audit_event.
 */
public final class AccountService {

    private final AccessService accessService;
    private final TemplateService templateService;
    private final PartyService partyService;

    public AccountService() {
        this(new AccessService());
    }

    public AccountService(AccessService accessService) {
        this(accessService, new TemplateService(accessService), new PartyService(accessService));
    }

    public AccountService(AccessService accessService, TemplateService templateService, PartyService partyService) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.templateService = Objects.requireNonNull(templateService, "templateService");
        this.partyService = Objects.requireNonNull(partyService, "partyService");
    }

    public TemplateService templates() {
        return templateService;
    }

    public PartyService parties() {
        return partyService;
    }

    /**
     * Opens an individual current account (AC01) and initializes its zero-balance position
     * in the same caller-managed JDBC transaction.
     */
    public OpenedAccount openIndividualAccount(
            Connection conn,
            UUID runId,
            UUID accountId,
            String reference,
            UUID branchId,
            Book book,
            UUID templateId,
            UUID ownerPersonId,
            LocalDate openedDate,
            UUID actorId,
            UUID verifierActorId,
            Instant asOf,
            UUID correlationId) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(accountId, "accountId");
        Objects.requireNonNull(branchId, "branchId");
        Objects.requireNonNull(book, "book");
        Objects.requireNonNull(templateId, "templateId");
        Objects.requireNonNull(ownerPersonId, "ownerPersonId");
        Objects.requireNonNull(openedDate, "openedDate");
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(verifierActorId, "verifierActorId");
        Objects.requireNonNull(asOf, "asOf");
        Objects.requireNonNull(correlationId, "correlationId");

        AccountJdbcSupport.requireActiveTransaction(conn, correlationId);
        AccountJdbcSupport.requireNonBlank(reference, "reference", correlationId);

        OpeningAuth auth = authorizeOpeningAndVerification(
                conn, runId, accountId, branchId, book, actorId, verifierActorId, asOf, correlationId);

        if (ownerPersonId.equals(auth.verifier().personId()) || ownerPersonId.equals(auth.officer().personId())) {
            accessService.audit().recordDenial(
                    conn,
                    runId,
                    auth.verifier().actorId(),
                    auth.verifier().personId(),
                    null,
                    AccountPolicy.ACTION_VERIFY_ACCOUNT_ONBOARDING,
                    "ACCOUNT",
                    accountId,
                    AccountPolicy.PURPOSE_KYC_VERIFICATION,
                    AccountPolicy.POLICY_ORG_1,
                    AccessDenialCode.CONFLICT_OF_INTEREST,
                    asOf,
                    correlationId,
                    Map.of("reason", "owner_cannot_open_or_verify_own_account"));
            throw new AccessDeniedException(
                    AccessDenialCode.CONFLICT_OF_INTEREST,
                    correlationId,
                    "ownerPersonId",
                    "Account owner cannot open or verify own account onboarding");
        }

        verifyActiveBranch(conn, runId, branchId, correlationId);
        String ownerStatus = partyService.lookupPersonStatus(conn, runId, ownerPersonId)
                .orElseThrow(() -> new AccountException(
                        AccountErrorCode.OWNER_NOT_FOUND, correlationId, "ownerPersonId", "Owner person not found in run"));
        if (!"ACTIVE".equals(ownerStatus)) {
            throw new AccountException(
                    AccountErrorCode.OWNER_INACTIVE,
                    correlationId,
                    "ownerPersonId",
                    "Owner person is not ACTIVE (status=" + ownerStatus + ")");
        }

        TemplateVersionRecord template = templateService.validateTemplateForAccountOpening(
                conn, runId, templateId, book, OwnerType.INDIVIDUAL, branchId, openedDate, asOf, correlationId);

        AccountRecord account = insertAccount(
                conn, runId, accountId, reference.trim(), branchId, book, template.id(), openedDate, actorId, correlationId);
        PartyLinkRecord ownerLink = partyService.insertPartyLink(
                conn, runId, UUID.randomUUID(), accountId, ownerPersonId, null, PartyCapacity.OWNER, asOf, actorId, correlationId);
        AccountPosition position = PositionService.createPosition(
                conn, runId, accountId, book, 0L, null, actorId, correlationId);

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("productCode", template.code());
        details.put("templateId", template.id().toString());
        details.put("branchId", branchId.toString());
        details.put("book", book.name());
        details.put("ownerType", OwnerType.INDIVIDUAL.name());
        details.put("ownerPersonId", ownerPersonId.toString());
        details.put("verifierPersonId", auth.verifier().personId().toString());
        accessService.audit().recordInTransaction(
                conn,
                runId,
                auth.officer().actorId(),
                auth.officer().personId(),
                null,
                AccountPolicy.ACTION_OPEN_ACCOUNT,
                "ACCOUNT",
                accountId,
                AccountPolicy.PURPOSE_ACCOUNT_ONBOARDING,
                AccountPolicy.POLICY_ORG_1,
                "ALLOW",
                "INDIVIDUAL_ACCOUNT_OPENED",
                asOf,
                correlationId,
                details);

        return new OpenedAccount(account, position, ownerLink, List.of());
    }

    /**
     * Opens an SME or corporate current account (AC02), verifies active branch, active company,
     * and resolved natural-person beneficial owners (EG04, EG09), records OWNER and BENEFICIAL_OWNER
     * party links, and initializes its zero-balance position in the same caller-managed JDBC transaction.
     */
    public OpenedAccount openCompanyAccount(
            Connection conn,
            UUID runId,
            UUID accountId,
            String reference,
            UUID branchId,
            Book book,
            UUID templateId,
            UUID companyId,
            LocalDate openedDate,
            UUID actorId,
            UUID verifierActorId,
            Instant asOf,
            UUID correlationId) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(accountId, "accountId");
        Objects.requireNonNull(branchId, "branchId");
        Objects.requireNonNull(book, "book");
        Objects.requireNonNull(templateId, "templateId");
        Objects.requireNonNull(companyId, "companyId");
        Objects.requireNonNull(openedDate, "openedDate");
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(verifierActorId, "verifierActorId");
        Objects.requireNonNull(asOf, "asOf");
        Objects.requireNonNull(correlationId, "correlationId");

        AccountJdbcSupport.requireActiveTransaction(conn, correlationId);
        AccountJdbcSupport.requireNonBlank(reference, "reference", correlationId);

        OpeningAuth auth = authorizeOpeningAndVerification(
                conn, runId, accountId, branchId, book, actorId, verifierActorId, asOf, correlationId);

        verifyActiveBranch(conn, runId, branchId, correlationId);
        String companyStatus = partyService.lookupCompanyStatus(conn, runId, companyId)
                .orElseThrow(() -> new AccountException(
                        AccountErrorCode.OWNER_NOT_FOUND, correlationId, "companyId", "Company not found in run"));
        if (!"ACTIVE".equals(companyStatus)) {
            throw new AccountException(
                    AccountErrorCode.OWNER_INACTIVE,
                    correlationId,
                    "companyId",
                    "Company is not ACTIVE (status=" + companyStatus + ")");
        }

        List<BeneficialOwner> beneficialOwners = partyService.resolveAndVerifyBeneficialOwners(
                conn, runId, companyId, openedDate, correlationId);

        for (BeneficialOwner bo : beneficialOwners) {
            if (bo.personId().equals(auth.officer().personId()) || bo.personId().equals(auth.verifier().personId())) {
                accessService.audit().recordDenial(
                        conn,
                        runId,
                        auth.verifier().actorId(),
                        auth.verifier().personId(),
                        null,
                        AccountPolicy.ACTION_VERIFY_ACCOUNT_ONBOARDING,
                        "ACCOUNT",
                        accountId,
                        AccountPolicy.PURPOSE_KYC_VERIFICATION,
                        AccountPolicy.POLICY_ORG_1,
                        AccessDenialCode.CONFLICT_OF_INTEREST,
                        asOf,
                        correlationId,
                        Map.of("reason", "beneficial_owner_conflict_with_officer_or_verifier"));
                throw new AccessDeniedException(
                        AccessDenialCode.CONFLICT_OF_INTEREST,
                        correlationId,
                        "companyId",
                        "Beneficial owner of company cannot open or verify its account onboarding");
            }
        }

        TemplateVersionRecord template = templateService.validateTemplateForAccountOpening(
                conn, runId, templateId, book, OwnerType.COMPANY, branchId, openedDate, asOf, correlationId);

        AccountRecord account = insertAccount(
                conn, runId, accountId, reference.trim(), branchId, book, template.id(), openedDate, actorId, correlationId);
        PartyLinkRecord ownerLink = partyService.insertPartyLink(
                conn, runId, UUID.randomUUID(), accountId, null, companyId, PartyCapacity.OWNER, asOf, actorId, correlationId);

        List<PartyLinkRecord> boLinks = new ArrayList<>(beneficialOwners.size());
        for (BeneficialOwner bo : beneficialOwners) {
            boLinks.add(partyService.insertPartyLink(
                    conn,
                    runId,
                    UUID.randomUUID(),
                    accountId,
                    bo.personId(),
                    null,
                    PartyCapacity.BENEFICIAL_OWNER,
                    asOf,
                    actorId,
                    correlationId));
        }

        AccountPosition position = PositionService.createPosition(
                conn, runId, accountId, book, 0L, null, actorId, correlationId);

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("productCode", template.code());
        details.put("templateId", template.id().toString());
        details.put("branchId", branchId.toString());
        details.put("book", book.name());
        details.put("ownerType", OwnerType.COMPANY.name());
        details.put("companyId", companyId.toString());
        details.put("beneficialOwnerCount", beneficialOwners.size());
        details.put("verifierPersonId", auth.verifier().personId().toString());
        accessService.audit().recordInTransaction(
                conn,
                runId,
                auth.officer().actorId(),
                auth.officer().personId(),
                null,
                AccountPolicy.ACTION_OPEN_ACCOUNT,
                "ACCOUNT",
                accountId,
                AccountPolicy.PURPOSE_ACCOUNT_ONBOARDING,
                AccountPolicy.POLICY_ORG_1,
                "ALLOW",
                "COMPANY_ACCOUNT_OPENED",
                asOf,
                correlationId,
                details);

        return new OpenedAccount(account, position, ownerLink, boLinks);
    }

    /**
     * Freezes an ACTIVE account (status -> FROZEN) while preserving existing holds and immutable
     * creation actor/correlation evidence. Requires live F3 authorization.
     */
    public AccountRecord freezeAccount(
            Connection conn,
            UUID runId,
            UUID accountId,
            long expectedVersion,
            String reason,
            UUID actorId,
            Instant asOf,
            UUID correlationId) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(accountId, "accountId");
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(asOf, "asOf");
        Objects.requireNonNull(correlationId, "correlationId");

        AccountJdbcSupport.requireActiveTransaction(conn, correlationId);
        AccountJdbcSupport.requireNonBlank(reason, "reason", correlationId);

        AccountRecord current = lockAccountForUpdate(conn, runId, accountId, correlationId);
        AccessDecision auth = accessService.requireAuthorized(conn, AccessRequest.of(
                runId,
                actorId,
                AccountPolicy.ACTION_FREEZE_ACCOUNT,
                AccountPolicy.PURPOSE_ACCOUNT_CONTROL,
                AccountPolicy.POLICY_ORG_1,
                "ACCOUNT",
                accountId,
                current.branchId(),
                AccountJdbcSupport.toAccessBook(current.book()),
                null,
                asOf,
                correlationId,
                false));

        checkExpectedVersion(current, expectedVersion, correlationId);
        if (current.status() == AccountStatus.CLOSED) {
            throw new AccountException(
                    AccountErrorCode.ACCOUNT_CLOSED, correlationId, "status", "Closed account cannot be frozen");
        }
        if (current.status() != AccountStatus.ACTIVE) {
            throw new AccountException(
                    AccountErrorCode.INVALID_ACCOUNT_STATE,
                    correlationId,
                    "status",
                    "Only ACTIVE accounts can be frozen (current=" + current.status() + ")");
        }

        AccountRecord updated = updateAccountStatus(conn, runId, accountId, AccountStatus.FROZEN, null, correlationId);
        accessService.audit().recordInTransaction(
                conn,
                runId,
                auth.actorId(),
                auth.personId(),
                null,
                AccountPolicy.ACTION_FREEZE_ACCOUNT,
                "ACCOUNT",
                accountId,
                AccountPolicy.PURPOSE_ACCOUNT_CONTROL,
                AccountPolicy.POLICY_ORG_1,
                "ALLOW",
                "ACCOUNT_FROZEN",
                asOf,
                correlationId,
                Map.of(
                        "previousStatus", current.status().name(),
                        "newStatus", updated.status().name(),
                        "version", updated.version(),
                        "reason", reason.trim()));
        return updated;
    }

    /**
     * Unfreezes a FROZEN account (status -> ACTIVE). Requires live F3 authorization.
     */
    public AccountRecord unfreezeAccount(
            Connection conn,
            UUID runId,
            UUID accountId,
            long expectedVersion,
            String reason,
            UUID actorId,
            Instant asOf,
            UUID correlationId) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(accountId, "accountId");
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(asOf, "asOf");
        Objects.requireNonNull(correlationId, "correlationId");

        AccountJdbcSupport.requireActiveTransaction(conn, correlationId);
        AccountJdbcSupport.requireNonBlank(reason, "reason", correlationId);

        AccountRecord current = lockAccountForUpdate(conn, runId, accountId, correlationId);
        AccessDecision auth = accessService.requireAuthorized(conn, AccessRequest.of(
                runId,
                actorId,
                AccountPolicy.ACTION_UNFREEZE_ACCOUNT,
                AccountPolicy.PURPOSE_ACCOUNT_CONTROL,
                AccountPolicy.POLICY_ORG_1,
                "ACCOUNT",
                accountId,
                current.branchId(),
                AccountJdbcSupport.toAccessBook(current.book()),
                null,
                asOf,
                correlationId,
                false));

        checkExpectedVersion(current, expectedVersion, correlationId);
        if (current.status() != AccountStatus.FROZEN) {
            throw new AccountException(
                    AccountErrorCode.INVALID_ACCOUNT_STATE,
                    correlationId,
                    "status",
                    "Only FROZEN accounts can be unfrozen (current=" + current.status() + ")");
        }

        AccountRecord updated = updateAccountStatus(conn, runId, accountId, AccountStatus.ACTIVE, null, correlationId);
        accessService.audit().recordInTransaction(
                conn,
                runId,
                auth.actorId(),
                auth.personId(),
                null,
                AccountPolicy.ACTION_UNFREEZE_ACCOUNT,
                "ACCOUNT",
                accountId,
                AccountPolicy.PURPOSE_ACCOUNT_CONTROL,
                AccountPolicy.POLICY_ORG_1,
                "ALLOW",
                "ACCOUNT_UNFROZEN",
                asOf,
                correlationId,
                Map.of(
                        "previousStatus", current.status().name(),
                        "newStatus", updated.status().name(),
                        "version", updated.version(),
                        "reason", reason.trim()));
        return updated;
    }

    /**
     * Closes an account only at zero booked balance, zero reserved balance, zero overdraft utilization,
     * zero ACTIVE holds, and zero unresolved claims/cases in controls.case_record.
     * Follows DATABASE.md lock order: accounts.account (FOR UPDATE) -> accounts.position (FOR UPDATE).
     */
    public AccountRecord closeAccount(
            Connection conn,
            UUID runId,
            UUID accountId,
            long expectedVersion,
            LocalDate closedDate,
            String reason,
            UUID actorId,
            Instant asOf,
            UUID correlationId) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(accountId, "accountId");
        Objects.requireNonNull(closedDate, "closedDate");
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(asOf, "asOf");
        Objects.requireNonNull(correlationId, "correlationId");

        AccountJdbcSupport.requireActiveTransaction(conn, correlationId);
        AccountJdbcSupport.requireNonBlank(reason, "reason", correlationId);

        // Lock account first, then position (DATABASE.md Write Protocol).
        AccountRecord current = lockAccountForUpdate(conn, runId, accountId, correlationId);
        AccessDecision auth = accessService.requireAuthorized(conn, AccessRequest.of(
                runId,
                actorId,
                AccountPolicy.ACTION_CLOSE_ACCOUNT,
                AccountPolicy.PURPOSE_ACCOUNT_LIFECYCLE,
                AccountPolicy.POLICY_ORG_1,
                "ACCOUNT",
                accountId,
                current.branchId(),
                AccountJdbcSupport.toAccessBook(current.book()),
                null,
                asOf,
                correlationId,
                false));

        checkExpectedVersion(current, expectedVersion, correlationId);
        if (current.status() == AccountStatus.CLOSED) {
            throw new AccountException(
                    AccountErrorCode.ACCOUNT_CLOSED, correlationId, "status", "Account is already CLOSED");
        }
        if (closedDate.isBefore(current.opened())) {
            throw new AccountException(
                    AccountErrorCode.INVALID_REQUEST,
                    correlationId,
                    "closedDate",
                    "Account closedDate cannot precede opened date " + current.opened());
        }

        PositionSnapshot pos = lockPositionForUpdate(conn, runId, accountId, correlationId);
        if (pos.booked() != 0L || pos.overdraftUtilized() != 0L) {
            throw new AccountException(
                    AccountErrorCode.NON_ZERO_BALANCE,
                    correlationId,
                    "position",
                    "Account can only close at zero balance and zero overdraft utilization");
        }
        if (pos.reserved() != 0L || hasActiveHolds(conn, runId, accountId)) {
            throw new AccountException(
                    AccountErrorCode.ACTIVE_HOLDS_EXIST,
                    correlationId,
                    "holds",
                    "Account cannot close while active holds or reservations exist");
        }
        if (hasUnresolvedClaims(conn, runId, accountId)) {
            throw new AccountException(
                    AccountErrorCode.UNRESOLVED_CLAIMS_EXIST,
                    correlationId,
                    "claims",
                    "Account cannot close while unresolved claims or cases exist");
        }

        AccountRecord updated = updateAccountStatus(conn, runId, accountId, AccountStatus.CLOSED, closedDate, correlationId);
        accessService.audit().recordInTransaction(
                conn,
                runId,
                auth.actorId(),
                auth.personId(),
                null,
                AccountPolicy.ACTION_CLOSE_ACCOUNT,
                "ACCOUNT",
                accountId,
                AccountPolicy.PURPOSE_ACCOUNT_LIFECYCLE,
                AccountPolicy.POLICY_ORG_1,
                "ALLOW",
                "ACCOUNT_CLOSED",
                asOf,
                correlationId,
                Map.of(
                        "previousStatus", current.status().name(),
                        "newStatus", updated.status().name(),
                        "closedDate", closedDate.toString(),
                        "version", updated.version(),
                        "reason", reason.trim()));
        return updated;
    }

    /**
     * Authorized read of an account enforcing EG07 banking secrecy beyond closure:
     * - ACTIVE/FROZEN accounts require live F3 READ_ACCOUNT authorization.
     * - CLOSED accounts deny ordinary servicing reads and require live F3 READ_CLOSED_ACCOUNT
     *   authorization with an approved exceptional disclosure purpose.
     */
    public AccountRecord getAccountAuthorized(
            Connection conn,
            UUID runId,
            UUID accountId,
            UUID actorId,
            String purpose,
            Instant asOf,
            UUID correlationId) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(accountId, "accountId");
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(asOf, "asOf");
        Objects.requireNonNull(correlationId, "correlationId");
        AccountJdbcSupport.requireNonBlank(purpose, "purpose", correlationId);

        AccountRecord account = findAccount(conn, runId, accountId)
                .orElseThrow(() -> new AccountException(
                        AccountErrorCode.ACCOUNT_NOT_FOUND, correlationId, "accountId", "Account not found in run"));

        if (account.status() == AccountStatus.CLOSED) {
            if (!AccountPolicy.CLOSED_ACCOUNT_DISCLOSURE_PURPOSES.contains(purpose)) {
                var principal = accessService.organization().resolveActorById(conn, runId, actorId, null);
                accessService.audit().recordDenial(
                        conn,
                        runId,
                        principal.map(p -> p.actorId()).orElse(null),
                        principal.map(p -> p.personId()).orElse(null),
                        principal.isEmpty() ? actorId.toString() : null,
                        AccountPolicy.ACTION_READ_CLOSED_ACCOUNT,
                        "ACCOUNT",
                        accountId,
                        purpose,
                        AccountPolicy.POLICY_ORG_1,
                        AccessDenialCode.SCOPE_MISMATCH,
                        asOf,
                        correlationId,
                        Map.of("reason", "eg07_closed_account_ordinary_access_denied"));
                throw new AccessDeniedException(
                        AccessDenialCode.SCOPE_MISMATCH,
                        correlationId,
                        "purpose",
                        "EG07 secrecy denies ordinary staff access to closed account without exceptional disclosure grounds");
            }
            accessService.requireAuthorized(conn, AccessRequest.of(
                    runId,
                    actorId,
                    AccountPolicy.ACTION_READ_CLOSED_ACCOUNT,
                    purpose,
                    AccountPolicy.POLICY_ORG_1,
                    "ACCOUNT",
                    accountId,
                    account.branchId(),
                    AccountJdbcSupport.toAccessBook(account.book()),
                    null,
                    asOf,
                    correlationId,
                    false));
            return account;
        }

        accessService.requireAuthorized(conn, AccessRequest.of(
                runId,
                actorId,
                AccountPolicy.ACTION_READ_ACCOUNT,
                purpose,
                AccountPolicy.POLICY_ORG_1,
                "ACCOUNT",
                accountId,
                account.branchId(),
                AccountJdbcSupport.toAccessBook(account.book()),
                null,
                asOf,
                correlationId,
                false));
        return account;
    }

    /** Run-scoped lookup helper for caller-authorized transaction composition (e.g., Payments). */
    public Optional<AccountRecord> findAccount(Connection conn, UUID runId, UUID accountId) throws SQLException {
        String sql = """
                SELECT run, id, reference, branch, book, currency, template, status,
                       opened, closed, version, created_at, updated_at, actor, correlation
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

    /** Run-scoped lookup helper by unique account reference. */
    public Optional<AccountRecord> findAccountByReference(Connection conn, UUID runId, String reference) throws SQLException {
        String sql = """
                SELECT run, id, reference, branch, book, currency, template, status,
                       opened, closed, version, created_at, updated_at, actor, correlation
                FROM accounts.account
                WHERE run = ? AND reference = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setString(2, reference);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapAccount(rs)) : Optional.empty();
            }
        }
    }

    private OpeningAuth authorizeOpeningAndVerification(
            Connection conn,
            UUID runId,
            UUID accountId,
            UUID branchId,
            Book book,
            UUID actorId,
            UUID verifierActorId,
            Instant asOf,
            UUID correlationId) throws SQLException {
        AccessDecision officer = accessService.requireAuthorized(conn, AccessRequest.of(
                runId,
                actorId,
                AccountPolicy.ACTION_OPEN_ACCOUNT,
                AccountPolicy.PURPOSE_ACCOUNT_ONBOARDING,
                AccountPolicy.POLICY_ORG_1,
                "ACCOUNT",
                accountId,
                branchId,
                AccountJdbcSupport.toAccessBook(book),
                null,
                asOf,
                correlationId,
                false));

        AccessDecision verifier = accessService.requireAuthorized(conn, AccessRequest.of(
                runId,
                verifierActorId,
                AccountPolicy.ACTION_VERIFY_ACCOUNT_ONBOARDING,
                AccountPolicy.PURPOSE_KYC_VERIFICATION,
                AccountPolicy.POLICY_ORG_1,
                "ACCOUNT",
                accountId,
                branchId,
                AccountJdbcSupport.toAccessBook(book),
                null,
                asOf,
                correlationId,
                false));

        if (officer.personId() != null && officer.personId().equals(verifier.personId())) {
            accessService.audit().recordDenial(
                    conn,
                    runId,
                    verifier.actorId(),
                    verifier.personId(),
                    null,
                    AccountPolicy.ACTION_VERIFY_ACCOUNT_ONBOARDING,
                    "ACCOUNT",
                    accountId,
                    AccountPolicy.PURPOSE_KYC_VERIFICATION,
                    AccountPolicy.POLICY_ORG_1,
                    AccessDenialCode.SELF_APPROVAL,
                    asOf,
                    correlationId,
                    Map.of("reason", "same_person_opening_and_verifying"));
            throw new AccessDeniedException(
                    AccessDenialCode.SELF_APPROVAL,
                    correlationId,
                    "verifierActorId",
                    "Account onboarding verifier must be distinct from opening officer across all logins");
        }
        return new OpeningAuth(officer, verifier);
    }

    private void verifyActiveBranch(Connection conn, UUID runId, UUID branchId, UUID correlationId) throws SQLException {
        String sql = "SELECT status FROM organization.branch WHERE run = ? AND id = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, branchId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new AccountException(
                            AccountErrorCode.BRANCH_NOT_FOUND, correlationId, "branchId", "Branch not found in run");
                }
                String status = rs.getString(1);
                if (!"ACTIVE".equals(status)) {
                    throw new AccountException(
                            AccountErrorCode.BRANCH_INACTIVE,
                            correlationId,
                            "branchId",
                            "Branch is not ACTIVE (status=" + status + ")");
                }
            }
        }
    }

    private AccountRecord insertAccount(
            Connection conn,
            UUID runId,
            UUID accountId,
            String reference,
            UUID branchId,
            Book book,
            UUID templateId,
            LocalDate openedDate,
            UUID actorId,
            UUID correlationId) throws SQLException {
        String sql = """
                INSERT INTO accounts.account (
                    run, id, reference, branch, book, currency, template, status, opened, closed, actor, correlation
                ) VALUES (?, ?, ?, ?, ?, 'EGP', ?, 'ACTIVE', ?, NULL, ?, ?)
                RETURNING run, id, reference, branch, book, currency, template, status,
                          opened, closed, version, created_at, updated_at, actor, correlation
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, accountId);
            ps.setString(3, reference);
            ps.setObject(4, branchId);
            ps.setString(5, book.name());
            ps.setObject(6, templateId);
            ps.setDate(7, Date.valueOf(openedDate));
            ps.setObject(8, actorId);
            ps.setObject(9, correlationId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return mapAccount(rs);
            }
        } catch (SQLException ex) {
            throw AccountException.fromSql(ex, correlationId, "insertAccount");
        }
    }

    private AccountRecord lockAccountForUpdate(
            Connection conn, UUID runId, UUID accountId, UUID correlationId) throws SQLException {
        String sql = """
                SELECT run, id, reference, branch, book, currency, template, status,
                       opened, closed, version, created_at, updated_at, actor, correlation
                FROM accounts.account
                WHERE run = ? AND id = ?
                FOR UPDATE
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, accountId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new AccountException(
                            AccountErrorCode.ACCOUNT_NOT_FOUND, correlationId, "accountId", "Account not found in run");
                }
                return mapAccount(rs);
            }
        }
    }

    private PositionSnapshot lockPositionForUpdate(
            Connection conn, UUID runId, UUID accountId, UUID correlationId) throws SQLException {
        String sql = """
                SELECT booked, reserved, overdraft_utilized
                FROM accounts.position
                WHERE run = ? AND account = ?
                FOR UPDATE
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, accountId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new AccountException(
                            AccountErrorCode.ACCOUNT_NOT_FOUND, correlationId, "position", "Account position missing in run");
                }
                return new PositionSnapshot(rs.getLong(1), rs.getLong(2), rs.getLong(3));
            }
        }
    }

    private boolean hasActiveHolds(Connection conn, UUID runId, UUID accountId) throws SQLException {
        String sql = """
                SELECT 1
                FROM accounts.hold
                WHERE run = ? AND account = ? AND state = 'ACTIVE'
                LIMIT 1
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, accountId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private boolean hasUnresolvedClaims(Connection conn, UUID runId, UUID accountId) throws SQLException {
        String sql = """
                SELECT 1
                FROM controls.case_record
                WHERE run = ? AND subject_ref = ? AND status <> 'CLOSED'
                LIMIT 1
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, accountId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private AccountRecord updateAccountStatus(
            Connection conn,
            UUID runId,
            UUID accountId,
            AccountStatus status,
            LocalDate closedDate,
            UUID correlationId) throws SQLException {
        String sql = """
                UPDATE accounts.account
                SET status = ?, closed = ?, version = version + 1, updated_at = now()
                WHERE run = ? AND id = ?
                RETURNING run, id, reference, branch, book, currency, template, status,
                          opened, closed, version, created_at, updated_at, actor, correlation
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, status.name());
            if (closedDate != null) {
                ps.setDate(2, Date.valueOf(closedDate));
            } else {
                ps.setNull(2, java.sql.Types.DATE);
            }
            ps.setObject(3, runId);
            ps.setObject(4, accountId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return mapAccount(rs);
            }
        } catch (SQLException ex) {
            throw AccountException.fromSql(ex, correlationId, "updateAccountStatus");
        }
    }

    private static void checkExpectedVersion(AccountRecord current, long expectedVersion, UUID correlationId) {
        if (current.version() != expectedVersion) {
            throw new AccountException(
                    AccountErrorCode.STALE_VERSION,
                    correlationId,
                    "version",
                    "Account version mismatch: expected " + expectedVersion + " but found " + current.version());
        }
    }

    private static AccountRecord mapAccount(ResultSet rs) throws SQLException {
        Date closed = rs.getDate(10);
        return new AccountRecord(
                rs.getObject(1, UUID.class),
                rs.getObject(2, UUID.class),
                rs.getString(3),
                rs.getObject(4, UUID.class),
                Book.valueOf(rs.getString(5)),
                rs.getString(6),
                rs.getObject(7, UUID.class),
                AccountStatus.valueOf(rs.getString(8)),
                rs.getDate(9).toLocalDate(),
                closed != null ? closed.toLocalDate() : null,
                rs.getLong(11),
                rs.getTimestamp(12).toInstant(),
                rs.getTimestamp(13).toInstant(),
                rs.getObject(14, UUID.class),
                rs.getObject(15, UUID.class));
    }

    private record OpeningAuth(AccessDecision officer, AccessDecision verifier) {}

    private record PositionSnapshot(long booked, long reserved, long overdraftUtilized) {}
}
