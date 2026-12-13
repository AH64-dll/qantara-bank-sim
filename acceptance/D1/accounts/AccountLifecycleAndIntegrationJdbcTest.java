package bank.accounts;

import static org.junit.jupiter.api.Assertions.*;

import bank.access.AccessDenialCode;
import bank.access.AccessDeniedException;
import bank.access.AccessPolicy;
import bank.access.AccessService;
import bank.access.ActorKind;
import bank.access.AuditEventRecord;
import bank.access.GrantEffect;
import bank.access.MandateRecord;
import bank.access.MandateSpec;
import bank.access.RoleGrantSpec;
import bank.access.ScopeKind;
import bank.accounting.AccountPosition;
import bank.accounting.Book;
import bank.accounting.HoldRecord;
import bank.accounting.HoldService;
import bank.accounting.PositionService;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

final class AccountLifecycleAndIntegrationJdbcTest {

    @Test
    void individualAndCompanyLifecycleWithBeneficialOwnersFreezeZeroOnlyCloseAndEg07Privacy() throws Exception {
        AccessService access = AccountsTestSupport.newAccessService();
        TemplateService templates = new TemplateService(access);
        PartyService parties = new PartyService(access);
        AccountService accounts = new AccountService(access, templates, parties);

        try (Connection conn = AccountsTestSupport.openConnection()) {
            AccountsTestSupport.TestEnv env = AccountsTestSupport.bootstrapRun(conn, access);

            TemplateVersionRecord ac01Conv = AccountsTestSupport.createApprovedCurrentTemplate(
                    templates, conn, env, AccountPolicy.PRODUCT_INDIVIDUAL_CURRENT, 1,
                    Book.CONV, OwnerType.INDIVIDUAL, Set.of(env.branchA()),
                    LocalDate.of(2026, 3, 1), LocalDate.of(2026, 12, 31), null);
            TemplateVersionRecord ac02Conv = AccountsTestSupport.createApprovedCurrentTemplate(
                    templates, conn, env, AccountPolicy.PRODUCT_COMPANY_CURRENT, 1,
                    Book.CONV, OwnerType.COMPANY, Set.of(env.branchA()),
                    LocalDate.of(2026, 3, 1), LocalDate.of(2026, 12, 31), null);
            conn.commit();

            // 1. Authorized party creation: individual, holding company, operating company, beneficial owners, signatory.
            UUID employeePerson = parties.createPerson(
                    conn, env.runId(), UUID.randomUUID(), "Employee B", "SYN-EMP-B",
                    env.branchA(), env.officerActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID());
            UUID boPerson1 = parties.createPerson(
                    conn, env.runId(), UUID.randomUUID(), "Ultimate Owner 1", "SYN-UBO-1",
                    env.branchA(), env.officerActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID());
            UUID boPerson2 = parties.createPerson(
                    conn, env.runId(), UUID.randomUUID(), "Ultimate Owner 2", "SYN-UBO-2",
                    env.branchA(), env.officerActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID());
            UUID signatoryPerson = parties.createPerson(
                    conn, env.runId(), UUID.randomUUID(), "Company Signatory", "SYN-SIG-1",
                    env.branchA(), env.officerActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID());

            UUID holdingCo = parties.createCompany(
                    conn, env.runId(), UUID.randomUUID(), "REG-HOLD-01", "Nile Holding",
                    env.branchA(), env.officerActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID());
            UUID operatingCo = parties.createCompany(
                    conn, env.runId(), UUID.randomUUID(), "REG-OPCO-01", "Nile Trading",
                    env.branchA(), env.officerActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID());
            UUID unresolvedCo = parties.createCompany(
                    conn, env.runId(), UUID.randomUUID(), "REG-UNRES-01", "Opaque Shell Co",
                    env.branchA(), env.officerActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID());
            UUID emptyParentCo = parties.createCompany(
                    conn, env.runId(), UUID.randomUUID(), "REG-EMPTY-01", "Unresolved Parent Co",
                    env.branchA(), env.officerActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID());

            // OperatingCo: 60% owned by holdingCo (which is 100% owned by boPerson1), 40% owned by boPerson2.
            parties.recordPersonOwnership(conn, env.runId(), UUID.randomUUID(), holdingCo, boPerson1,
                    new BigDecimal("1.000000000000"), LocalDate.of(2026, 1, 1), null,
                    env.branchA(), env.officerActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID());
            parties.recordCompanyOwnership(conn, env.runId(), UUID.randomUUID(), operatingCo, holdingCo,
                    new BigDecimal("0.600000000000"), LocalDate.of(2026, 1, 1), null,
                    env.branchA(), env.officerActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID());
            parties.recordPersonOwnership(conn, env.runId(), UUID.randomUUID(), operatingCo, boPerson2,
                    new BigDecimal("0.400000000000"), LocalDate.of(2026, 1, 1), null,
                    env.branchA(), env.officerActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID());

            // UnresolvedCo: 50% boPerson2, 50% emptyParentCo (which has NO owners -> unresolved corporate layer!)
            parties.recordPersonOwnership(conn, env.runId(), UUID.randomUUID(), unresolvedCo, boPerson2,
                    new BigDecimal("0.500000000000"), LocalDate.of(2026, 1, 1), null,
                    env.branchA(), env.officerActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID());
            parties.recordCompanyOwnership(conn, env.runId(), UUID.randomUUID(), unresolvedCo, emptyParentCo,
                    new BigDecimal("0.500000000000"), LocalDate.of(2026, 1, 1), null,
                    env.branchA(), env.officerActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID());
            conn.commit();

            // 2. Reject opening company account when beneficial ownership has an unresolved corporate layer (EG09).
            AccountException unresolvedBoEx = assertThrows(AccountException.class, () ->
                    accounts.openCompanyAccount(
                            conn, env.runId(), UUID.randomUUID(), "CORP-UNRES-1", env.branchA(), Book.CONV,
                            ac02Conv.id(), unresolvedCo, AccountsTestSupport.BUSINESS_DATE,
                            env.officerActor(), env.verifierActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID()));
            assertEquals(AccountErrorCode.UNRESOLVED_BENEFICIAL_OWNERSHIP, unresolvedBoEx.code());
            conn.rollback();

            // 3. Open company account (AC02) + atomic PositionService.createPosition + real organization.mandate FK.
            UUID compAcctId = UUID.randomUUID();
            UUID compOpenCorr = UUID.randomUUID();
            OpenedAccount companyOpened = accounts.openCompanyAccount(
                    conn, env.runId(), compAcctId, "CORP-A-001", env.branchA(), Book.CONV,
                    ac02Conv.id(), operatingCo, AccountsTestSupport.BUSINESS_DATE,
                    env.officerActor(), env.verifierActor(), AccountsTestSupport.BASE_INSTANT, compOpenCorr);
            assertEquals(AccountStatus.ACTIVE, companyOpened.account().status());
            assertEquals("EGP", companyOpened.account().currency());
            assertEquals(Book.CONV, companyOpened.account().book());
            assertEquals(0L, companyOpened.position().booked());
            assertEquals(0L, companyOpened.position().available());
            assertEquals(operatingCo, companyOpened.ownerLink().companyId());
            assertNull(companyOpened.ownerLink().personId());
            assertEquals(PartyCapacity.OWNER, companyOpened.ownerLink().capacity());
            assertEquals(2, companyOpened.beneficialOwnerLinks().size());

            // Link a distinct non-owner SIGNATORY (EG09 signatory vs owner distinction) and issue real F3 mandate!
            PartyLinkRecord sigLink = parties.linkPersonToAccount(
                    conn, env.runId(), UUID.randomUUID(), compAcctId, signatoryPerson, PartyCapacity.SIGNATORY,
                    AccountsTestSupport.BASE_INSTANT, env.officerActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID());
            assertEquals(PartyCapacity.SIGNATORY, sigLink.capacity());

            MandateRecord mandate = access.issueMandate(conn, new MandateSpec(
                    env.runId(), UUID.randomUUID(), operatingCo, signatoryPerson, compAcctId,
                    bank.access.Book.CONV, "APPROVE_PAYROLL", AccessPolicy.POLICY_ORG_1,
                    1L, 300_000L, 1, 1_000_000L,
                    AccountsTestSupport.BASE_INSTANT, null, env.verifierPerson(), UUID.randomUUID()));
            assertEquals(compAcctId, mandate.accountId());
            conn.commit();

            // Verify Payments SQL contract columns directly via JDBC!
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT run, id, branch, reference, status, book, currency, opened, closed, template
                    FROM accounts.account
                    WHERE run = ? AND id = ?
                    """)) {
                ps.setObject(1, env.runId());
                ps.setObject(2, compAcctId);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals(env.runId(), rs.getObject("run", UUID.class));
                    assertEquals(compAcctId, rs.getObject("id", UUID.class));
                    assertEquals(env.branchA(), rs.getObject("branch", UUID.class));
                    assertEquals("CORP-A-001", rs.getString("reference"));
                    assertEquals("ACTIVE", rs.getString("status"));
                    assertEquals("CONV", rs.getString("book"));
                    assertEquals("EGP", rs.getString("currency"));
                    assertEquals(AccountsTestSupport.BUSINESS_DATE, rs.getDate("opened").toLocalDate());
                    assertNull(rs.getDate("closed"));
                    assertEquals(ac02Conv.id(), rs.getObject("template", UUID.class));
                }
            }
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT run, account, person, company, capacity, effective, until
                    FROM accounts.party_link
                    WHERE run = ? AND account = ? AND capacity = 'OWNER'
                    """)) {
                ps.setObject(1, env.runId());
                ps.setObject(2, compAcctId);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals(env.runId(), rs.getObject("run", UUID.class));
                    assertEquals(compAcctId, rs.getObject("account", UUID.class));
                    assertNull(rs.getObject("person", UUID.class));
                    assertEquals(operatingCo, rs.getObject("company", UUID.class));
                    assertEquals("OWNER", rs.getString("capacity"));
                    assertNotNull(rs.getTimestamp("effective"));
                    assertNull(rs.getTimestamp("until"));
                }
            }

            // 4. Open individual account (AC01), test freeze/unfreeze, deposit/hold/claim blocking close, then zero-only close.
            UUID empAcctId = UUID.randomUUID();
            UUID empOpenCorr = UUID.randomUUID();
            OpenedAccount empOpened = accounts.openIndividualAccount(
                    conn, env.runId(), empAcctId, "IND-B-001", env.branchA(), Book.CONV,
                    ac01Conv.id(), employeePerson, AccountsTestSupport.BUSINESS_DATE,
                    env.officerActor(), env.verifierActor(), AccountsTestSupport.BASE_INSTANT, empOpenCorr);
            conn.commit();
            assertEquals(employeePerson, empOpened.ownerLink().personId());
            assertEquals(0L, PositionService.getPosition(conn, env.runId(), empAcctId).orElseThrow().booked());

            // Freeze -> reject stale version -> unfreeze -> verify creation actor/correlation untouched.
            AccountRecord frozen = accounts.freezeAccount(
                    conn, env.runId(), empAcctId, empOpened.account().version(), "Risk review hold",
                    env.officerActor(), AccountsTestSupport.BASE_INSTANT.plusSeconds(10), UUID.randomUUID());
            conn.commit();
            assertEquals(AccountStatus.FROZEN, frozen.status());
            assertEquals(2L, frozen.version());
            assertEquals(env.officerActor(), frozen.actorId());
            assertEquals(empOpenCorr, frozen.correlationId());

            AccountException staleFreezeEx = assertThrows(AccountException.class, () ->
                    accounts.unfreezeAccount(conn, env.runId(), empAcctId, 1L, "Stale retry",
                            env.officerActor(), AccountsTestSupport.BASE_INSTANT.plusSeconds(20), UUID.randomUUID()));
            assertEquals(AccountErrorCode.STALE_VERSION, staleFreezeEx.code());
            conn.rollback();

            AccountRecord unfrozen = accounts.unfreezeAccount(
                    conn, env.runId(), empAcctId, frozen.version(), "Review cleared",
                    env.officerActor(), AccountsTestSupport.BASE_INSTANT.plusSeconds(30), UUID.randomUUID());
            conn.commit();
            assertEquals(AccountStatus.ACTIVE, unfrozen.status());
            assertEquals(3L, unfrozen.version());

            // Deposit 50,000 piastres -> close MUST fail (NON_ZERO_BALANCE).
            AccountsTestSupport.postCashDeposit(conn, env, empAcctId, Book.CONV, 50_000L, "eff-dep-1");
            conn.commit();

            AccountException nonZeroCloseEx = assertThrows(AccountException.class, () ->
                    accounts.closeAccount(conn, env.runId(), empAcctId, unfrozen.version(),
                            AccountsTestSupport.BUSINESS_DATE, "Attempt non-zero close",
                            env.officerActor(), AccountsTestSupport.BASE_INSTANT.plusSeconds(40), UUID.randomUUID()));
            assertEquals(AccountErrorCode.NON_ZERO_BALANCE, nonZeroCloseEx.code());
            conn.rollback();

            // Place active hold -> withdraw non-reserved part -> close MUST fail (NON_ZERO_BALANCE / ACTIVE_HOLDS_EXIST).
            HoldRecord hold = HoldService.placeHold(
                    conn, env.runId(), empAcctId, AccountsTestSupport.holdInstruction(conn, env), 20_000L,
                    AccountsTestSupport.BASE_INSTANT.plusSeconds(7200), env.officerActor(), UUID.randomUUID());
            AccountsTestSupport.postCashWithdrawal(conn, env, empAcctId, Book.CONV, 30_000L, "eff-wd-1");
            conn.commit();

            AccountException holdBlocksCloseEx = assertThrows(AccountException.class, () ->
                    accounts.closeAccount(conn, env.runId(), empAcctId, unfrozen.version(),
                            AccountsTestSupport.BUSINESS_DATE, "Attempt close with hold",
                            env.officerActor(), AccountsTestSupport.BASE_INSTANT.plusSeconds(50), UUID.randomUUID()));
            assertTrue(holdBlocksCloseEx.code() == AccountErrorCode.NON_ZERO_BALANCE
                    || holdBlocksCloseEx.code() == AccountErrorCode.ACTIVE_HOLDS_EXIST);
            conn.rollback();

            // Release hold and withdraw remaining 20,000 -> balance is now 0, holds = 0.
            HoldService.releaseHold(conn, env.runId(), hold.id(), 20_000L, env.officerActor(), UUID.randomUUID());
            AccountsTestSupport.postCashWithdrawal(conn, env, empAcctId, Book.CONV, 20_000L, "eff-wd-2");
            conn.commit();

            // Open an unresolved dispute/claim case on the account -> close MUST fail (UNRESOLVED_CLAIMS_EXIST)!
            UUID caseId = UUID.randomUUID();
            access.organization().openCase(
                    conn, env.runId(), caseId, "CUSTOMER_DISPUTE", empAcctId, env.officerActor(),
                    "DISPUTE_RESOLUTION", "OPEN", AccountsTestSupport.BASE_INSTANT.plusSeconds(60),
                    null, UUID.randomUUID());
            conn.commit();

            AccountException claimBlocksCloseEx = assertThrows(AccountException.class, () ->
                    accounts.closeAccount(conn, env.runId(), empAcctId, unfrozen.version(),
                            AccountsTestSupport.BUSINESS_DATE, "Attempt close with unresolved claim",
                            env.officerActor(), AccountsTestSupport.BASE_INSTANT.plusSeconds(70), UUID.randomUUID()));
            assertEquals(AccountErrorCode.UNRESOLVED_CLAIMS_EXIST, claimBlocksCloseEx.code());
            conn.rollback();

            // DB trigger also blocks raw SQL closure while unresolved claim exists!
            SQLException rawClaimCloseEx = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE accounts.account
                        SET status = 'CLOSED', closed = ?, version = version + 1
                        WHERE run = ? AND id = ?
                        """)) {
                    ps.setDate(1, java.sql.Date.valueOf(AccountsTestSupport.BUSINESS_DATE));
                    ps.setObject(2, env.runId());
                    ps.setObject(3, empAcctId);
                    ps.executeUpdate();
                }
            });
            assertEquals("23514", rawClaimCloseEx.getSQLState());
            conn.rollback();

            // Resolve the claim -> closeAccount now succeeds!
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE controls.case_record SET status = 'CLOSED', version = version + 1 WHERE run = ? AND id = ?")) {
                ps.setObject(1, env.runId());
                ps.setObject(2, caseId);
                ps.executeUpdate();
            }
            AccountRecord closed = accounts.closeAccount(
                    conn, env.runId(), empAcctId, unfrozen.version(),
                    AccountsTestSupport.BUSINESS_DATE, "Clean zero-balance close",
                    env.officerActor(), AccountsTestSupport.BASE_INSTANT.plusSeconds(80), UUID.randomUUID());
            conn.commit();

            assertEquals(AccountStatus.CLOSED, closed.status());
            assertEquals(AccountsTestSupport.BUSINESS_DATE, closed.closed());
            assertEquals(4L, closed.version());
            assertEquals(env.officerActor(), closed.actorId());
            assertEquals(empOpenCorr, closed.correlationId());

            // 5. EG07 Banking secrecy beyond closure:
            // Ordinary servicing read by officer is DENIED on CLOSED account (with autonomous audit!).
            UUID ordinaryClosedReadCorr = UUID.randomUUID();
            AccessDeniedException closedReadDenied = assertThrows(AccessDeniedException.class, () ->
                    accounts.getAccountAuthorized(
                            conn, env.runId(), empAcctId, env.officerActor(),
                            AccountPolicy.PURPOSE_ACCOUNT_SERVICING,
                            AccountsTestSupport.BASE_INSTANT.plusSeconds(90), ordinaryClosedReadCorr));
            assertEquals(AccessDenialCode.SCOPE_MISMATCH, closedReadDenied.code());
            conn.rollback();
            List<AuditEventRecord> denialEvents = access.audit().listByCorrelation(conn, env.runId(), ordinaryClosedReadCorr);
            assertTrue(denialEvents.stream().anyMatch(e -> "DENY".equals(e.outcome())));

            // Privacy reviewer with exceptional LEGAL_DISCLOSURE grant succeeds!
            AccountRecord disclosed = accounts.getAccountAuthorized(
                    conn, env.runId(), empAcctId, env.privacyActor(), "LEGAL_DISCLOSURE",
                    AccountsTestSupport.BASE_INSTANT.plusSeconds(100), UUID.randomUUID());
            assertEquals(AccountStatus.CLOSED, disclosed.status());
            conn.commit();

            // End signatory link on company account and verify OWNER link cannot be ended while ACTIVE.
            PartyLinkRecord endedSig = parties.endPartyLink(
                    conn, env.runId(), sigLink.id(), sigLink.version(),
                    AccountsTestSupport.BASE_INSTANT.plusSeconds(120),
                    env.officerActor(), AccountsTestSupport.BASE_INSTANT.plusSeconds(120), UUID.randomUUID());
            conn.commit();
            assertNotNull(endedSig.until());

            AccountException endOwnerEx = assertThrows(AccountException.class, () ->
                    parties.endPartyLink(conn, env.runId(), companyOpened.ownerLink().id(),
                            companyOpened.ownerLink().version(), AccountsTestSupport.BASE_INSTANT.plusSeconds(130),
                            env.officerActor(), AccountsTestSupport.BASE_INSTANT.plusSeconds(130), UUID.randomUUID()));
            assertEquals(AccountErrorCode.INVALID_PARTY_LINK, endOwnerEx.code());
            conn.rollback();
        }
    }

    @Test
    void foreignKeysAuthorizationRevocationMakerVerifierAndRollbackAtomicity() throws Exception {
        AccessService access = AccountsTestSupport.newAccessService();
        TemplateService templates = new TemplateService(access);
        PartyService parties = new PartyService(access);
        AccountService accounts = new AccountService(access, templates, parties);

        try (Connection conn = AccountsTestSupport.openConnection()) {
            AccountsTestSupport.TestEnv envA = AccountsTestSupport.bootstrapRun(conn, access);
            AccountsTestSupport.TestEnv envB = AccountsTestSupport.bootstrapRun(conn, access);

            TemplateVersionRecord ac01ConvA = AccountsTestSupport.createApprovedCurrentTemplate(
                    templates, conn, envA, AccountPolicy.PRODUCT_INDIVIDUAL_CURRENT, 1,
                    Book.CONV, OwnerType.INDIVIDUAL, Set.of(envA.branchA()),
                    LocalDate.of(2026, 3, 1), LocalDate.of(2026, 12, 31), null);
            TemplateVersionRecord ac01ConvB = AccountsTestSupport.createApprovedCurrentTemplate(
                    templates, conn, envB, AccountPolicy.PRODUCT_INDIVIDUAL_CURRENT, 1,
                    Book.CONV, OwnerType.INDIVIDUAL, Set.of(envB.branchA()),
                    LocalDate.of(2026, 3, 1), LocalDate.of(2026, 12, 31), null);
            UUID custA = parties.createPerson(
                    conn, envA.runId(), UUID.randomUUID(), "Cust A", "SYN-CUST-A",
                    envA.branchA(), envA.officerActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID());
            UUID custB = parties.createPerson(
                    conn, envB.runId(), UUID.randomUUID(), "Cust B", "SYN-CUST-B",
                    envB.branchA(), envB.officerActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID());
            conn.commit();

            // 1. Same reference allowed in separate runs, rejected as duplicate within same run.
            OpenedAccount accA = accounts.openIndividualAccount(
                    conn, envA.runId(), UUID.randomUUID(), "SHARED-REF-001", envA.branchA(), Book.CONV,
                    ac01ConvA.id(), custA, AccountsTestSupport.BUSINESS_DATE,
                    envA.officerActor(), envA.verifierActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID());
            OpenedAccount accB = accounts.openIndividualAccount(
                    conn, envB.runId(), UUID.randomUUID(), "SHARED-REF-001", envB.branchA(), Book.CONV,
                    ac01ConvB.id(), custB, AccountsTestSupport.BUSINESS_DATE,
                    envB.officerActor(), envB.verifierActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID());
            conn.commit();
            assertEquals("SHARED-REF-001", accA.account().reference());
            assertEquals("SHARED-REF-001", accB.account().reference());

            AccountException dupRefEx = assertThrows(AccountException.class, () ->
                    accounts.openIndividualAccount(
                            conn, envA.runId(), UUID.randomUUID(), "SHARED-REF-001", envA.branchA(), Book.CONV,
                            ac01ConvA.id(), custA, AccountsTestSupport.BUSINESS_DATE,
                            envA.officerActor(), envA.verifierActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID()));
            assertEquals(AccountErrorCode.DUPLICATE_ACCOUNT_REFERENCE, dupRefEx.code());
            conn.rollback();

            // 2. Real FK checks: accounts.position(run, account, book) -> accounts.account(run, id, book).
            // Orphan account position rejected:
            assertThrows(RuntimeException.class, () ->
                    PositionService.createPosition(conn, envA.runId(), UUID.randomUUID(), Book.CONV,
                            0L, null, envA.officerActor(), UUID.randomUUID()));
            conn.rollback();

            // Book mismatch on accounts.position rejected by composite FK (run, account, book):
            // Use a fresh account inside the rollback-only probe so the
            // unique account key cannot mask the book FK.
            UUID probe = UUID.randomUUID();
            try (var insert = conn.prepareStatement("""
                    INSERT INTO accounts.account(run,id,reference,branch,book,template,status,opened,actor,correlation)
                    SELECT run,?,'BOOK-PROBE',branch,book,template,status,opened,actor,correlation
                    FROM accounts.account WHERE run=? AND id=?
                    """)) {
                insert.setObject(1, probe);
                insert.setObject(2, envA.runId());
                insert.setObject(3, accA.account().id());
                assertEquals(1, insert.executeUpdate());
            }
            SQLException bookFkEx = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO accounts.position (run, account, book, currency, actor, correlation)
                        VALUES (?, ?, 'ISL', 'EGP', ?, ?)
                        """)) {
                    ps.setObject(1, envA.runId());
                    ps.setObject(2, probe);
                    ps.setObject(3, envA.officerActor());
                    ps.setObject(4, UUID.randomUUID());
                    ps.executeUpdate();
                }
            });
            assertEquals("23503", bookFkEx.getSQLState());
            conn.rollback();

            // Cross-run FK on accounts.position rejected:
            SQLException crossRunPosEx = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO accounts.position (run, account, book, currency, actor, correlation)
                        VALUES (?, ?, 'CONV', 'EGP', ?, ?)
                        """)) {
                    ps.setObject(1, envA.runId());
                    ps.setObject(2, accB.account().id());
                    ps.setObject(3, envA.officerActor());
                    ps.setObject(4, UUID.randomUUID());
                    ps.executeUpdate();
                }
            });
            assertEquals("23503", crossRunPosEx.getSQLState());
            conn.rollback();

            // 3. Real FK check: organization.mandate(run, account) -> accounts.account(run, id).
            UUID compA = parties.createCompany(
                    conn, envA.runId(), UUID.randomUUID(), "REG-FK-01", "FK Co",
                    envA.branchA(), envA.officerActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID());
            conn.commit();

            SQLException orphanMandateEx = assertThrows(SQLException.class, () ->
                    access.issueMandate(conn, new MandateSpec(
                            envA.runId(), UUID.randomUUID(), compA, custA, UUID.randomUUID(),
                            bank.access.Book.CONV, "APPROVE_PAYROLL", AccessPolicy.POLICY_ORG_1,
                            1L, 100_000L, 1, null, AccountsTestSupport.BASE_INSTANT, null,
                            envA.verifierPerson(), UUID.randomUUID())));
            assertEquals("23503", orphanMandateEx.getSQLState());
            conn.rollback();

            // Cross-run account in organization.mandate rejected:
            SQLException crossRunMandateEx = assertThrows(SQLException.class, () ->
                    access.issueMandate(conn, new MandateSpec(
                            envA.runId(), UUID.randomUUID(), compA, custA, accB.account().id(),
                            bank.access.Book.CONV, "APPROVE_PAYROLL", AccessPolicy.POLICY_ORG_1,
                            1L, 100_000L, 1, null, AccountsTestSupport.BASE_INSTANT, null,
                            envA.verifierPerson(), UUID.randomUUID())));
            assertEquals("23503", crossRunMandateEx.getSQLState());
            conn.rollback();

            // 4. Maker == Verifier across second login is denied and autonomous DENY survives rollback!
            UUID selfVerifyCorr = UUID.randomUUID();
            AccessDeniedException selfVerifyEx = assertThrows(AccessDeniedException.class, () ->
                    accounts.openIndividualAccount(
                            conn, envA.runId(), UUID.randomUUID(), "IND-SELF-001", envA.branchA(), Book.CONV,
                            ac01ConvA.id(), custA, AccountsTestSupport.BUSINESS_DATE,
                            envA.officerActor(), envA.officerSecondActor(),
                            AccountsTestSupport.BASE_INSTANT, selfVerifyCorr));
            assertEquals(AccessDenialCode.SELF_APPROVAL, selfVerifyEx.code());
            conn.rollback();
            assertTrue(access.audit().listByCorrelation(conn, envA.runId(), selfVerifyCorr)
                    .stream().anyMatch(e -> "DENY".equals(e.outcome())
                            && AccessDenialCode.SELF_APPROVAL.name().equals(e.reasonCode())));

            // 5. Caller rollback atomicity: opening an account + position rolls back completely together.
            UUID rolledBackId = UUID.randomUUID();
            accounts.openIndividualAccount(
                    conn, envA.runId(), rolledBackId, "IND-RB-001", envA.branchA(), Book.CONV,
                    ac01ConvA.id(), custA, AccountsTestSupport.BUSINESS_DATE,
                    envA.officerActor(), envA.verifierActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID());
            conn.rollback();
            assertTrue(accounts.findAccount(conn, envA.runId(), rolledBackId).isEmpty());
            assertTrue(PositionService.getPosition(conn, envA.runId(), rolledBackId).isEmpty());

            // 6. Product date / branch eligibility / inactive branch & owner / segment & book mismatch / BO conflicts / live F3 grant & delegation revocation.
            AccountException outsideDateEx = assertThrows(AccountException.class, () ->
                    accounts.openIndividualAccount(
                            conn, envA.runId(), UUID.randomUUID(), "IND-DATE-001", envA.branchA(), Book.CONV,
                            ac01ConvA.id(), custA, LocalDate.of(2026, 2, 28),
                            envA.officerActor(), envA.verifierActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID()));
            assertEquals(AccountErrorCode.TEMPLATE_EXPIRED, outsideDateEx.code());
            conn.rollback();

            // Wrong book (CONV template used for ISL account) -> TEMPLATE_BOOK_MISMATCH
            AccountException wrongBookEx = assertThrows(AccountException.class, () ->
                    accounts.openIndividualAccount(
                            conn, envA.runId(), UUID.randomUUID(), "IND-BOOK-001", envA.branchA(), Book.ISL,
                            ac01ConvA.id(), custA, AccountsTestSupport.BUSINESS_DATE,
                            envA.officerActor(), envA.verifierActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID()));
            assertEquals(AccountErrorCode.TEMPLATE_BOOK_MISMATCH, wrongBookEx.code());
            conn.rollback();

            // Inactive branch (grant officer on inactiveBranch to verify domain check fires) -> BRANCH_INACTIVE
            AccountsTestSupport.grantBranch(access, conn, envA.runId(), envA.officerPerson(),
                    "RELATIONSHIP_OFFICER", AccountPolicy.ACTION_OPEN_ACCOUNT, AccountPolicy.PURPOSE_ACCOUNT_ONBOARDING,
                    envA.inactiveBranch(), false, envA.issuerPerson(), envA.reviewerPerson(), UUID.randomUUID());
            // Active branchB (eligible in F3 grant, ineligible in template terms) -> TEMPLATE_BRANCH_INELIGIBLE
            AccountsTestSupport.grantBranch(access, conn, envA.runId(), envA.officerPerson(),
                    "RELATIONSHIP_OFFICER", AccountPolicy.ACTION_OPEN_ACCOUNT, AccountPolicy.PURPOSE_ACCOUNT_ONBOARDING,
                    envA.branchB(), false, envA.issuerPerson(), envA.reviewerPerson(), UUID.randomUUID());
            UUID suspendedCust = access.organization().createPerson(
                    conn, envA.runId(), UUID.randomUUID(), "Suspended Cust", "SUSPENDED", "SYN-SUSP-1");
            conn.commit();

            AccountException inactiveBranchEx = assertThrows(AccountException.class, () ->
                    accounts.openIndividualAccount(
                            conn, envA.runId(), UUID.randomUUID(), "IND-INACTBR-001", envA.inactiveBranch(), Book.CONV,
                            ac01ConvA.id(), custA, AccountsTestSupport.BUSINESS_DATE,
                            envA.officerActor(), envA.verifierActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID()));
            assertEquals(AccountErrorCode.BRANCH_INACTIVE, inactiveBranchEx.code());
            conn.rollback();

            AccountException ineligibleBranchEx = assertThrows(AccountException.class, () ->
                    accounts.openIndividualAccount(
                            conn, envA.runId(), UUID.randomUUID(), "IND-INELIGBR-001", envA.branchB(), Book.CONV,
                            ac01ConvA.id(), custA, AccountsTestSupport.BUSINESS_DATE,
                            envA.officerActor(), envA.verifierActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID()));
            assertEquals(AccountErrorCode.TEMPLATE_BRANCH_INELIGIBLE, ineligibleBranchEx.code());
            conn.rollback();

            AccountException inactiveOwnerEx = assertThrows(AccountException.class, () ->
                    accounts.openIndividualAccount(
                            conn, envA.runId(), UUID.randomUUID(), "IND-INACTOWN-001", envA.branchA(), Book.CONV,
                            ac01ConvA.id(), suspendedCust, AccountsTestSupport.BUSINESS_DATE,
                            envA.officerActor(), envA.verifierActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID()));
            assertEquals(AccountErrorCode.OWNER_INACTIVE, inactiveOwnerEx.code());
            conn.rollback();

            // Company with no beneficial owners -> BENEFICIAL_OWNER_MISSING
            TemplateVersionRecord ac02ConvA = AccountsTestSupport.createApprovedCurrentTemplate(
                    templates, conn, envA, AccountPolicy.PRODUCT_COMPANY_CURRENT, 1,
                    Book.CONV, OwnerType.COMPANY, Set.of(envA.branchA()),
                    LocalDate.of(2026, 3, 1), LocalDate.of(2026, 12, 31), null);
            conn.commit();

            AccountException missingBoEx = assertThrows(AccountException.class, () ->
                    accounts.openCompanyAccount(
                            conn, envA.runId(), UUID.randomUUID(), "CORP-NOBO-001", envA.branchA(), Book.CONV,
                            ac02ConvA.id(), compA, AccountsTestSupport.BUSINESS_DATE,
                            envA.officerActor(), envA.verifierActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID()));
            assertEquals(AccountErrorCode.BENEFICIAL_OWNER_MISSING, missingBoEx.code());
            conn.rollback();

            // Wrong segment (AC02 company template used for individual) -> TEMPLATE_SEGMENT_MISMATCH
            AccountException wrongSegEx = assertThrows(AccountException.class, () ->
                    accounts.openIndividualAccount(
                            conn, envA.runId(), UUID.randomUUID(), "IND-SEG-001", envA.branchA(), Book.CONV,
                            ac02ConvA.id(), custA, AccountsTestSupport.BUSINESS_DATE,
                            envA.officerActor(), envA.verifierActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID()));
            assertEquals(AccountErrorCode.TEMPLATE_SEGMENT_MISMATCH, wrongSegEx.code());
            conn.rollback();

            // Active hold on zero-booked account (via overdraft limit) -> ACTIVE_HOLDS_EXIST
            PositionService.updateOverdraftFacility(conn, envA.runId(), accA.account().id(),
                    10_000L, UUID.randomUUID(), envA.officerActor(), UUID.randomUUID());
            HoldService.placeHold(conn, envA.runId(), accA.account().id(), AccountsTestSupport.holdInstruction(conn, envA), 5_000L,
                    AccountsTestSupport.BASE_INSTANT.plusSeconds(3600), envA.officerActor(), UUID.randomUUID());
            conn.commit();
            AccountException zeroBalanceHoldEx = assertThrows(AccountException.class, () ->
                    accounts.closeAccount(conn, envA.runId(), accA.account().id(), accA.account().version(),
                            AccountsTestSupport.BUSINESS_DATE, "Close with active hold at zero booked",
                            envA.officerActor(), AccountsTestSupport.BASE_INSTANT.plusSeconds(5), UUID.randomUUID()));
            assertEquals(AccountErrorCode.ACTIVE_HOLDS_EXIST, zeroBalanceHoldEx.code());
            conn.rollback();

            // Immutable creation actor/correlation evidence on accounts.account cannot be overwritten via SQL.
            SQLException immutableAcctEvidenceEx = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE accounts.account
                        SET actor = ?, version = version + 1
                        WHERE run = ? AND id = ?
                        """)) {
                    ps.setObject(1, envA.verifierActor());
                    ps.setObject(2, envA.runId());
                    ps.setObject(3, accA.account().id());
                    ps.executeUpdate();
                }
            });
            assertEquals("55000", immutableAcctEvidenceEx.getSQLState());
            conn.rollback();

            // Delegated grant works while parent is active, then fails immediately when parent grant is revoked!
            UUID delegatePerson = access.organization().createPerson(
                    conn, envA.runId(), UUID.randomUUID(), "Delegate Officer", "ACTIVE", "SYN-DEL-RO");
            UUID delegateActor = access.organization().createActor(
                    conn, envA.runId(), UUID.randomUUID(), "del-ro-" + envA.runId(),
                    delegatePerson, ActorKind.HUMAN, "ACTIVE");
            access.delegateRoleGrant(conn, envA.officerOpenGrantId(), new RoleGrantSpec(
                    envA.runId(), UUID.randomUUID(), delegatePerson, "RELATIONSHIP_OFFICER",
                    AccountPolicy.ACTION_OPEN_ACCOUNT, AccountPolicy.PURPOSE_ACCOUNT_ONBOARDING,
                    AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.BRANCH,
                    envA.branchA(), null, null, null, null, false, null,
                    AccountsTestSupport.BASE_INSTANT.minusSeconds(60), null,
                    envA.officerPerson(), envA.reviewerPerson(), UUID.randomUUID(), null));
            conn.commit();

            // Revoke parent officer's OPEN_ACCOUNT grant -> both officer AND delegate are immediately denied!
            UUID reviewer = access.findRoleGrant(conn, envA.runId(), envA.officerOpenGrantId())
                    .orElseThrow().reviewerPersonId();
            UUID reviewerLogin = access.organization().createActor(conn, envA.runId(), UUID.randomUUID(),
                    "reviewer-login", reviewer, bank.access.ActorKind.HUMAN, "ACTIVE");
            access.revokeRoleGrant(conn, envA.runId(), envA.officerOpenGrantId(),
                    reviewerLogin, AccountsTestSupport.BASE_INSTANT.plusSeconds(1), UUID.randomUUID());
            conn.commit();

            AccessDeniedException revokedEx = assertThrows(AccessDeniedException.class, () ->
                    accounts.openIndividualAccount(
                            conn, envA.runId(), UUID.randomUUID(), "IND-REV-001", envA.branchA(), Book.CONV,
                            ac01ConvA.id(), custA, AccountsTestSupport.BUSINESS_DATE,
                            envA.officerActor(), envA.verifierActor(),
                            AccountsTestSupport.BASE_INSTANT.plusSeconds(10), UUID.randomUUID()));
            assertEquals(AccessDenialCode.GRANT_REVOKED, revokedEx.code());
            conn.rollback();

            AccessDeniedException parentRevokedEx = assertThrows(AccessDeniedException.class, () ->
                    accounts.openIndividualAccount(
                            conn, envA.runId(), UUID.randomUUID(), "IND-DELREV-001", envA.branchA(), Book.CONV,
                            ac01ConvA.id(), custA, AccountsTestSupport.BUSINESS_DATE,
                            delegateActor, envA.verifierActor(),
                            AccountsTestSupport.BASE_INSTANT.plusSeconds(10), UUID.randomUUID()));
            assertEquals(AccessDenialCode.PARENT_DELEGATION_INVALID, parentRevokedEx.code());
            conn.rollback();
        }
    }
}
