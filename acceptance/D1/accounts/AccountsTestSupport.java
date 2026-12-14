package bank.accounts;

import bank.access.AccessPolicy;
import bank.access.AccessService;
import bank.access.ActorKind;
import bank.access.GrantEffect;
import bank.access.OrganizationService;
import bank.access.RoleGrantSpec;
import bank.access.ScopeKind;
import bank.accounting.Book;
import bank.accounting.ChartCatalog;
import bank.accounting.LedgerService;
import bank.accounting.PeriodRecord;
import bank.accounting.PeriodService;
import bank.accounting.PostingLine;
import bank.accounting.PostingRequest;
import bank.accounting.Side;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Shared JDBC test fixture helper for D1 account component acceptance tests.
 * Uses BANK_DB_URL, BANK_DB_USER and BANK_DB_PASSWORD provisioned by deploy/local/test-db.
 */
final class AccountsTestSupport {

    static final LocalDate BUSINESS_DATE = LocalDate.of(2026, 3, 1);
    static final Instant BASE_INSTANT = Instant.parse("2026-03-01T05:00:00Z");
    static final String SAMPLE_DIGEST = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    private AccountsTestSupport() {}

    static Connection openConnection() throws SQLException {
        Connection conn = DriverManager.getConnection(
                requireEnv("BANK_DB_URL"),
                requireEnv("BANK_DB_USER"),
                requireEnv("BANK_DB_PASSWORD"));
        conn.setAutoCommit(false);
        return conn;
    }

    static AccessService newAccessService() {
        return new AccessService(AccountsTestSupport::openConnection);
    }

    private static String requireEnv(String key) {
        String val = System.getenv(key);
        if (val == null || val.isBlank()) {
            throw new IllegalStateException("UNPROVISIONED: missing required environment variable " + key);
        }
        return val;
    }

    static TestEnv bootstrapRun(Connection conn, AccessService access) throws SQLException {
        OrganizationService org = access.organization();
        UUID runId = UUID.randomUUID();
        UUID corr = UUID.randomUUID();

        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO integration.run (id, entity, calendar, policy, fixture_digest)
                VALUES (?, 'EGBANK-SIM', 'Africa/Cairo', 'ORG-1', ?)
                """)) {
            ps.setObject(1, runId);
            ps.setString(2, SAMPLE_DIGEST);
            ps.executeUpdate();
        }

        UUID branchA = org.createBranch(conn, runId, UUID.randomUUID(), "CAI-01", "CAIRO", null, "ACTIVE");
        UUID branchB = org.createBranch(conn, runId, UUID.randomUUID(), "ALX-01", "ALEX", null, "ACTIVE");
        UUID inactiveBranch = org.createBranch(conn, runId, UUID.randomUUID(), "GIZ-99", "GIZA", null, "SUSPENDED");

        // Governance issuer and reviewer persons for F3 grant issuance (distinct from grantees).
        UUID issuerPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Grant Issuer", "ACTIVE", "SYN-ISSUER-" + runId);
        UUID reviewerPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Grant Reviewer", "ACTIVE", "SYN-REVIEWER-" + runId);

        // Staff persons and actors
        UUID prodMgrPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Product Manager", "ACTIVE", "SYN-PM-" + runId);
        UUID prodMgrActor = org.createActor(conn, runId, UUID.randomUUID(), "pm-" + runId, prodMgrPerson, ActorKind.HUMAN, "ACTIVE");
        UUID prodMgrSecondActor = org.createActor(conn, runId, UUID.randomUUID(), "pm-alt-" + runId, prodMgrPerson, ActorKind.HUMAN, "ACTIVE");

        UUID riskPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Risk Analyst", "ACTIVE", "SYN-RISK-" + runId);
        UUID riskActor = org.createActor(conn, runId, UUID.randomUUID(), "risk-" + runId, riskPerson, ActorKind.HUMAN, "ACTIVE");

        UUID financePerson = org.createPerson(conn, runId, UUID.randomUUID(), "Finance Controller", "ACTIVE", "SYN-FIN-" + runId);
        UUID financeActor = org.createActor(conn, runId, UUID.randomUUID(), "fin-" + runId, financePerson, ActorKind.HUMAN, "ACTIVE");

        UUID shariaPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Sharia Reviewer", "ACTIVE", "SYN-SHARIA-" + runId);
        UUID shariaActor = org.createActor(conn, runId, UUID.randomUUID(), "sharia-" + runId, shariaPerson, ActorKind.HUMAN, "ACTIVE");

        UUID approverPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Product Approver", "ACTIVE", "SYN-APPROVER-" + runId);
        UUID approverActor = org.createActor(conn, runId, UUID.randomUUID(), "approver-" + runId, approverPerson, ActorKind.HUMAN, "ACTIVE");

        UUID officerPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Relationship Officer", "ACTIVE", "SYN-RO-" + runId);
        UUID officerActor = org.createActor(conn, runId, UUID.randomUUID(), "ro-" + runId, officerPerson, ActorKind.HUMAN, "ACTIVE");
        UUID officerSecondActor = org.createActor(conn, runId, UUID.randomUUID(), "ro-mobile-" + runId, officerPerson, ActorKind.HUMAN, "ACTIVE");

        UUID verifierPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Identity Reviewer", "ACTIVE", "SYN-IDREV-" + runId);
        UUID verifierActor = org.createActor(conn, runId, UUID.randomUUID(), "idrev-" + runId, verifierPerson, ActorKind.HUMAN, "ACTIVE");

        UUID privacyPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Privacy Reviewer", "ACTIVE", "SYN-PRIV-" + runId);
        UUID privacyActor = org.createActor(conn, runId, UUID.randomUUID(), "priv-" + runId, privacyPerson, ActorKind.HUMAN, "ACTIVE");

        // Issue template governance grants
        grantInstitution(access, conn, runId, prodMgrPerson, "PRODUCT_MANAGER", AccountPolicy.ACTION_CREATE_TEMPLATE,
                AccountPolicy.PURPOSE_PRODUCT_GOVERNANCE, issuerPerson, reviewerPerson, corr);
        grantInstitution(access, conn, runId, riskPerson, "RISK_ANALYST", AccountPolicy.ACTION_REVIEW_TEMPLATE,
                AccountPolicy.PURPOSE_PRODUCT_GOVERNANCE, issuerPerson, reviewerPerson, corr);
        grantInstitution(access, conn, runId, financePerson, "CONTROLLER", AccountPolicy.ACTION_REVIEW_TEMPLATE,
                AccountPolicy.PURPOSE_PRODUCT_GOVERNANCE, issuerPerson, reviewerPerson, corr);
        grantInstitution(access, conn, runId, shariaPerson, "LEGAL_REVIEWER", AccountPolicy.ACTION_REVIEW_TEMPLATE,
                AccountPolicy.PURPOSE_PRODUCT_GOVERNANCE, issuerPerson, reviewerPerson, corr);
        for (String action : List.of(
                AccountPolicy.ACTION_APPROVE_TEMPLATE,
                AccountPolicy.ACTION_ACTIVATE_TEMPLATE,
                AccountPolicy.ACTION_WITHDRAW_TEMPLATE,
                AccountPolicy.ACTION_RETIRE_TEMPLATE)) {
            grantInstitution(access, conn, runId, approverPerson, "BUSINESS_HEAD", action,
                    AccountPolicy.PURPOSE_PRODUCT_GOVERNANCE, issuerPerson, reviewerPerson, corr);
        }

        // Issue party onboarding & account lifecycle grants for officer (branchA + branchB) and verifier
        for (String action : List.of(
                AccountPolicy.ACTION_CREATE_PERSON,
                AccountPolicy.ACTION_CREATE_COMPANY,
                AccountPolicy.ACTION_RECORD_OWNERSHIP)) {
            grantInstitution(access, conn, runId, officerPerson, "RELATIONSHIP_OFFICER", action,
                    AccountPolicy.PURPOSE_PARTY_ONBOARDING, issuerPerson, reviewerPerson, corr);
        }

        UUID officerOpenGrantId = grantBranch(access, conn, runId, officerPerson, "RELATIONSHIP_OFFICER",
                AccountPolicy.ACTION_OPEN_ACCOUNT, AccountPolicy.PURPOSE_ACCOUNT_ONBOARDING,
                branchA, true, issuerPerson, reviewerPerson, corr);
        grantBranch(access, conn, runId, officerPerson, "RELATIONSHIP_OFFICER",
                AccountPolicy.ACTION_FREEZE_ACCOUNT, AccountPolicy.PURPOSE_ACCOUNT_CONTROL,
                branchA, false, issuerPerson, reviewerPerson, corr);
        grantBranch(access, conn, runId, officerPerson, "RELATIONSHIP_OFFICER",
                AccountPolicy.ACTION_UNFREEZE_ACCOUNT, AccountPolicy.PURPOSE_ACCOUNT_CONTROL,
                branchA, false, issuerPerson, reviewerPerson, corr);
        grantBranch(access, conn, runId, officerPerson, "RELATIONSHIP_OFFICER",
                AccountPolicy.ACTION_CLOSE_ACCOUNT, AccountPolicy.PURPOSE_ACCOUNT_LIFECYCLE,
                branchA, false, issuerPerson, reviewerPerson, corr);
        grantBranch(access, conn, runId, officerPerson, "RELATIONSHIP_OFFICER",
                AccountPolicy.ACTION_LINK_PARTY, AccountPolicy.PURPOSE_ACCOUNT_LIFECYCLE,
                branchA, false, issuerPerson, reviewerPerson, corr);
        grantBranch(access, conn, runId, officerPerson, "RELATIONSHIP_OFFICER",
                AccountPolicy.ACTION_REVOKE_PARTY_LINK, AccountPolicy.PURPOSE_ACCOUNT_LIFECYCLE,
                branchA, false, issuerPerson, reviewerPerson, corr);
        grantBranch(access, conn, runId, officerPerson, "RELATIONSHIP_OFFICER",
                AccountPolicy.ACTION_READ_ACCOUNT, AccountPolicy.PURPOSE_ACCOUNT_SERVICING,
                branchA, false, issuerPerson, reviewerPerson, corr);

        // Give officer verify grant too so tests can prove same-person second-login self-verification is rejected!
        grantBranch(access, conn, runId, officerPerson, "RELATIONSHIP_OFFICER",
                AccountPolicy.ACTION_VERIFY_ACCOUNT_ONBOARDING, AccountPolicy.PURPOSE_KYC_VERIFICATION,
                branchA, false, issuerPerson, reviewerPerson, corr);

        grantInstitution(access, conn, runId, verifierPerson, "IDENTITY_REVIEWER",
                AccountPolicy.ACTION_VERIFY_ACCOUNT_ONBOARDING, AccountPolicy.PURPOSE_KYC_VERIFICATION,
                issuerPerson, reviewerPerson, corr);

        grantInstitution(access, conn, runId, privacyPerson, "PRIVACY_REVIEWER",
                AccountPolicy.ACTION_READ_CLOSED_ACCOUNT, "LEGAL_DISCLOSURE",
                issuerPerson, reviewerPerson, corr);

        // Seed F2 chart and initial open period for deposit/withdrawal/hold tests
        ChartCatalog.seedChart(conn, runId, BUSINESS_DATE, financeActor, corr);
        PeriodRecord period = PeriodService.openInitialPeriod(conn, runId, BUSINESS_DATE, financeActor, corr);

        UUID unit = UUID.randomUUID();
        try (var ps = conn.prepareStatement("""
                INSERT INTO payments.cash_unit(run,id,branch,kind,code,book,state,actor,correlation)
                VALUES (?,?,?,'VAULT','ACCOUNT-FIXTURE','CONV','OPEN',?,?)
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, unit);
            ps.setObject(3, branchA);
            ps.setObject(4, financeActor);
            ps.setObject(5, corr);
            ps.executeUpdate();
        }
        conn.commit();

        return new TestEnv(
                runId,
                period,
                branchA,
                branchB,
                inactiveBranch,
                unit,
                issuerPerson,
                reviewerPerson,
                prodMgrPerson,
                prodMgrActor,
                prodMgrSecondActor,
                riskPerson,
                riskActor,
                financePerson,
                financeActor,
                shariaPerson,
                shariaActor,
                approverPerson,
                approverActor,
                officerPerson,
                officerActor,
                officerSecondActor,
                officerOpenGrantId,
                verifierPerson,
                verifierActor,
                privacyPerson,
                privacyActor);
    }

    static UUID grantInstitution(
            AccessService access,
            Connection conn,
            UUID runId,
            UUID personId,
            String role,
            String action,
            String purpose,
            UUID issuerPerson,
            UUID reviewerPerson,
            UUID corr) throws SQLException {
        UUID grantId = UUID.randomUUID();
        access.issueRoleGrant(conn, new RoleGrantSpec(
                runId, grantId, personId, role, action, purpose, AccessPolicy.POLICY_ORG_1,
                GrantEffect.ALLOW, ScopeKind.INSTITUTION, null, null, null, null, null,
                false, null, BASE_INSTANT.minusSeconds(3600), null, issuerPerson, reviewerPerson, corr, null));
        return grantId;
    }

    static UUID grantBranch(
            AccessService access,
            Connection conn,
            UUID runId,
            UUID personId,
            String role,
            String action,
            String purpose,
            UUID branchId,
            boolean canDelegate,
            UUID issuerPerson,
            UUID reviewerPerson,
            UUID corr) throws SQLException {
        UUID grantId = UUID.randomUUID();
        access.issueRoleGrant(conn, new RoleGrantSpec(
                runId, grantId, personId, role, action, purpose, AccessPolicy.POLICY_ORG_1,
                GrantEffect.ALLOW, ScopeKind.BRANCH, branchId, null, null, null, null,
                canDelegate, null, BASE_INSTANT.minusSeconds(3600), null, issuerPerson, reviewerPerson, corr, null));
        return grantId;
    }

    static TemplateVersionRecord createApprovedCurrentTemplate(
            TemplateService templates,
            Connection conn,
            TestEnv env,
            String code,
            int revision,
            Book book,
            OwnerType ownerType,
            Set<UUID> eligibleBranches,
            LocalDate validFrom,
            LocalDate validTo,
            Instant shariaExpires) throws SQLException {
        TemplateTerms terms = TemplateTerms.currentAccount(
                ownerType,
                eligibleBranches == null,
                eligibleBranches,
                "disc." + code.toLowerCase() + "." + book.name().toLowerCase() + ".en",
                "disc." + code.toLowerCase() + "." + book.name().toLowerCase() + ".ar",
                List.of("BRANCH", "WEB"));
        return templates.createApprovedTemplate(
                conn,
                env.runId(),
                UUID.randomUUID(),
                code,
                revision,
                book,
                terms,
                "J02-J04:v1",
                validFrom,
                validTo,
                env.prodMgrActor(),
                env.riskActor(),
                env.financeActor(),
                book == Book.ISL ? env.shariaActor() : null,
                shariaExpires,
                env.approverActor(),
                BASE_INSTANT,
                UUID.randomUUID());
    }

    static UUID holdInstruction(Connection conn, TestEnv env) throws SQLException {
        UUID instruction = UUID.randomUUID();
        try (var ps = conn.prepareStatement("""
                INSERT INTO payments.instruction(run,id,kind,initiating_party,initiating_party_kind,
                    client_instruction_id,creation_hash,maker,state,actor,correlation)
                VALUES (?,?,'HOLD',?,'PERSON',?,repeat('0',64),?,'DRAFT',?,?)
                """)) {
            ps.setObject(1, env.runId());
            ps.setObject(2, instruction);
            ps.setObject(3, env.officerPerson());
            ps.setString(4, instruction.toString());
            ps.setObject(5, env.officerActor());
            ps.setObject(6, env.officerActor());
            ps.setObject(7, UUID.randomUUID());
            ps.executeUpdate();
        }
        return instruction;
    }

    static void postCashDeposit(
            Connection conn, TestEnv env, UUID accountId, Book book, long amount, String effect) {
        LedgerService.post(conn, PostingRequest.ordinary(
                env.runId(),
                effect,
                "J02:v1",
                env.period().id(),
                env.period().businessDate(),
                BASE_INSTANT,
                "dep:" + effect,
                env.financeActor(),
                UUID.randomUUID(),
                List.of(
                        PostingLine.forCashUnit("1020", book, env.branchA(), env.cashUnitA(), Side.D, amount),
                        PostingLine.forAccount("2010", book, env.branchA(), accountId, Side.C, amount))));
    }

    static void postCashWithdrawal(
            Connection conn, TestEnv env, UUID accountId, Book book, long amount, String effect) {
        LedgerService.post(conn, PostingRequest.ordinary(
                env.runId(),
                effect,
                "J02:v1",
                env.period().id(),
                env.period().businessDate(),
                BASE_INSTANT,
                "wd:" + effect,
                env.financeActor(),
                UUID.randomUUID(),
                List.of(
                        PostingLine.forAccount("2010", book, env.branchA(), accountId, Side.D, amount),
                        PostingLine.forCashUnit("1020", book, env.branchA(), env.cashUnitA(), Side.C, amount))));
    }

    record TestEnv(
            UUID runId,
            PeriodRecord period,
            UUID branchA,
            UUID branchB,
            UUID inactiveBranch,
            UUID cashUnitA,
            UUID issuerPerson,
            UUID reviewerPerson,
            UUID prodMgrPerson,
            UUID prodMgrActor,
            UUID prodMgrSecondActor,
            UUID riskPerson,
            UUID riskActor,
            UUID financePerson,
            UUID financeActor,
            UUID shariaPerson,
            UUID shariaActor,
            UUID approverPerson,
            UUID approverActor,
            UUID officerPerson,
            UUID officerActor,
            UUID officerSecondActor,
            UUID officerOpenGrantId,
            UUID verifierPerson,
            UUID verifierActor,
            UUID privacyPerson,
            UUID privacyActor) {}
}
