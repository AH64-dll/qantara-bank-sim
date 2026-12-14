package bank.bootstrap;

import bank.access.*;
import bank.accounting.Book;
import bank.accounting.ChartCatalog;
import bank.accounting.PeriodRecord;
import bank.accounting.PeriodService;
import bank.accounts.*;
import bank.payments.day.PaymentContext;
import bank.payments.day.PaymentModels.CashUnitKind;
import bank.payments.day.PaymentModels.CashUnitView;
import bank.payments.day.PaymentModels.OpenCashUnitRequest;
import bank.payments.day.PaymentService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * Provisions an isolated synthetic D2 bank-day simulation run using approved ORG-1 templates,
 * EGP-1 dual-book chart, Keycloak-backed subjects, and the pinned two-branch opening fixture.
 */
public final class DaySeeder {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final LocalDate BUSINESS_DATE = LocalDate.of(2026, 3, 1);
    private static final Instant SEED_INSTANT = Instant.parse("2026-03-01T05:00:00Z");
    private static final Instant START_CLOCK = Instant.parse("2026-03-01T08:00:00Z");

    private DaySeeder() {}

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("Usage: DaySeeder seed <subjects.json> <out.json> | revoke-signatory <runId> <mandateId> <verifierPersonId>");
            System.exit(2);
        }
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setURL(requireEnv("BANK_DB_URL"));
        ds.setUser(requireEnv("BANK_DB_USER"));
        ds.setPassword(requireEnv("BANK_DB_PASSWORD"));

        switch (args[0]) {
            case "seed" -> {
                if (args.length != 3) throw new IllegalArgumentException("Expected subjects.json and out.json");
                seedRun(ds, Path.of(args[1]), Path.of(args[2]));
            }
            case "revoke-signatory" -> {
                if (args.length != 4) throw new IllegalArgumentException("Expected runId, mandateId, verifierPersonId");
                revokeSignatory(ds, UUID.fromString(args[1]), UUID.fromString(args[2]), UUID.fromString(args[3]));
            }
            default -> throw new IllegalArgumentException("Unknown command: " + args[0]);
        }
    }

    private static void seedRun(PGSimpleDataSource ds, Path subjectsPath, Path outPath) throws Exception {
        JsonNode subjects = MAPPER.readTree(subjectsPath.toFile());
        byte[] openingBytes = Files.readAllBytes(Path.of("contracts/examples/opening.json"));
        byte[] manifestBytes = Files.readAllBytes(Path.of("contracts/examples/manifest.json"));
        String openingSha = sha256Hex(openingBytes);
        String manifestSha = sha256Hex(manifestBytes);

        AccessService access = new AccessService(ds::getConnection);
        OrganizationService org = access.organization();
        UUID runId = UUID.randomUUID();
        UUID corr = UUID.randomUUID();

        UUID branchA, branchB, periodId, companyAccountId, employee1AccountId, employee2AccountId;
        UUID tellerAActor, tellerBActor, preparer1Actor, preparer2Actor, signatoryActor, employee1Actor, employee2Actor, reviewerActor;
        UUID signatoryMandateId, verifierActor;

        try (Connection conn = ds.getConnection()) {
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO integration.run (id, entity, calendar, policy, fixture_digest)
                        VALUES (?, 'EGBANK-SIM', 'Africa/Cairo', 'ORG-1', ?)
                        """)) {
                    ps.setObject(1, runId);
                    ps.setString(2, openingSha);
                    ps.executeUpdate();
                }

                branchA = org.createBranch(conn, runId, UUID.randomUUID(), "CAI-01", "CAIRO", null, "ACTIVE");
                branchB = org.createBranch(conn, runId, UUID.randomUUID(), "ALX-01", "ALEX", null, "ACTIVE");

                // Internal governance persons for ORG-1 grant issuance and template onboarding.
                UUID issuerPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Grant Issuer", "ACTIVE", "SYN-ISS-" + runId);
                UUID grantReviewer = org.createPerson(conn, runId, UUID.randomUUID(), "Grant Reviewer", "ACTIVE", "SYN-REV-" + runId);
                UUID prodMgrPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Product Manager", "ACTIVE", "SYN-PM-" + runId);
                UUID prodMgrActor = org.createActor(conn, runId, UUID.randomUUID(), "sys-pm-" + runId, prodMgrPerson, ActorKind.HUMAN, "ACTIVE");
                UUID riskPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Risk Analyst", "ACTIVE", "SYN-RSK-" + runId);
                UUID riskActor = org.createActor(conn, runId, UUID.randomUUID(), "sys-risk-" + runId, riskPerson, ActorKind.HUMAN, "ACTIVE");
                UUID finPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Finance Controller", "ACTIVE", "SYN-FIN-" + runId);
                UUID finActor = org.createActor(conn, runId, UUID.randomUUID(), "sys-fin-" + runId, finPerson, ActorKind.HUMAN, "ACTIVE");
                UUID approverPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Business Head", "ACTIVE", "SYN-BH-" + runId);
                UUID approverActor = org.createActor(conn, runId, UUID.randomUUID(), "sys-bh-" + runId, approverPerson, ActorKind.HUMAN, "ACTIVE");
                UUID officerPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Relationship Officer", "ACTIVE", "SYN-RO-" + runId);
                UUID officerActor = org.createActor(conn, runId, UUID.randomUUID(), "sys-ro-" + runId, officerPerson, ActorKind.HUMAN, "ACTIVE");
                UUID verifierPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Identity Verifier", "ACTIVE", "SYN-IDV-" + runId);
                verifierActor = org.createActor(conn, runId, UUID.randomUUID(), "sys-idv-" + runId, verifierPerson, ActorKind.HUMAN, "ACTIVE");

                grantInst(access, conn, runId, prodMgrPerson, "PRODUCT_MANAGER", AccountPolicy.ACTION_CREATE_TEMPLATE,
                        AccountPolicy.PURPOSE_PRODUCT_GOVERNANCE, issuerPerson, grantReviewer, corr);
                grantInst(access, conn, runId, riskPerson, "RISK_ANALYST", AccountPolicy.ACTION_REVIEW_TEMPLATE,
                        AccountPolicy.PURPOSE_PRODUCT_GOVERNANCE, issuerPerson, grantReviewer, corr);
                grantInst(access, conn, runId, finPerson, "CONTROLLER", AccountPolicy.ACTION_REVIEW_TEMPLATE,
                        AccountPolicy.PURPOSE_PRODUCT_GOVERNANCE, issuerPerson, grantReviewer, corr);
                for (String act : List.of(AccountPolicy.ACTION_APPROVE_TEMPLATE, AccountPolicy.ACTION_ACTIVATE_TEMPLATE)) {
                    grantInst(access, conn, runId, approverPerson, "BUSINESS_HEAD", act,
                            AccountPolicy.PURPOSE_PRODUCT_GOVERNANCE, issuerPerson, grantReviewer, corr);
                }
                for (String act : List.of(AccountPolicy.ACTION_CREATE_PERSON, AccountPolicy.ACTION_CREATE_COMPANY, AccountPolicy.ACTION_RECORD_OWNERSHIP)) {
                    grantInst(access, conn, runId, officerPerson, "RELATIONSHIP_OFFICER", act,
                            AccountPolicy.PURPOSE_PARTY_ONBOARDING, issuerPerson, grantReviewer, corr);
                }
                for (UUID br : List.of(branchA, branchB)) {
                    grantBranch(access, conn, runId, officerPerson, "RELATIONSHIP_OFFICER", AccountPolicy.ACTION_OPEN_ACCOUNT,
                            AccountPolicy.PURPOSE_ACCOUNT_ONBOARDING, br, issuerPerson, grantReviewer, corr);
                    grantBranch(access, conn, runId, officerPerson, "RELATIONSHIP_OFFICER", AccountPolicy.ACTION_LINK_PARTY,
                            AccountPolicy.PURPOSE_ACCOUNT_LIFECYCLE, br, issuerPerson, grantReviewer, corr);
                }
                grantInst(access, conn, runId, verifierPerson, "IDENTITY_REVIEWER", AccountPolicy.ACTION_VERIFY_ACCOUNT_ONBOARDING,
                        AccountPolicy.PURPOSE_KYC_VERIFICATION, issuerPerson, grantReviewer, corr);

                ChartCatalog.seedChart(conn, runId, BUSINESS_DATE, finActor, corr);
                PeriodRecord period = PeriodService.openInitialPeriod(conn, runId, BUSINESS_DATE, finActor, corr);
                periodId = period.id();
                ClockService.initialize(conn, runId, START_CLOCK, BUSINESS_DATE);

                TemplateService templates = new TemplateService(access);
                PartyService parties = new PartyService(access);
                AccountService accounts = new AccountService(access, templates, parties);

                TemplateVersionRecord individualTpl = templates.createApprovedTemplate(
                        conn, runId, UUID.randomUUID(), "AC01", 1, Book.CONV,
                        TemplateTerms.currentAccount(OwnerType.INDIVIDUAL, false, Set.of(branchB),
                                "disc.ac01.conv.en", "disc.ac01.conv.ar", List.of("BRANCH", "WEB")),
                        "J02-J04:v1", BUSINESS_DATE, BUSINESS_DATE.plusYears(1),
                        prodMgrActor, riskActor, finActor, null, null, approverActor, SEED_INSTANT, UUID.randomUUID());
                TemplateVersionRecord corporateTpl = templates.createApprovedTemplate(
                        conn, runId, UUID.randomUUID(), "AC02", 1, Book.CONV,
                        TemplateTerms.currentAccount(OwnerType.COMPANY, false, Set.of(branchA),
                                "disc.ac02.conv.en", "disc.ac02.conv.ar", List.of("BRANCH", "WEB")),
                        "J02-J04:v1", BUSINESS_DATE, BUSINESS_DATE.plusYears(1),
                        prodMgrActor, riskActor, finActor, null, null, approverActor, SEED_INSTANT, UUID.randomUUID());

                UUID company = parties.createCompany(conn, runId, UUID.randomUUID(), "REG-D2", "Nile Manufacturing",
                        branchA, officerActor, SEED_INSTANT, UUID.randomUUID());
                UUID owner = parties.createPerson(conn, runId, UUID.randomUUID(), "Company Owner", "OWN-D2",
                        branchA, officerActor, SEED_INSTANT, UUID.randomUUID());
                parties.recordPersonOwnership(conn, runId, UUID.randomUUID(), company, owner, BigDecimal.ONE,
                        BUSINESS_DATE, null, branchA, officerActor, SEED_INSTANT, UUID.randomUUID());

                // Employee 1 & Employee 2 (for multi-recipient privacy case in D2 Step 5).
                UUID emp1Party = parties.createPerson(conn, runId, UUID.randomUUID(), "Employee One", "EMP-B-001",
                        branchB, officerActor, SEED_INSTANT, UUID.randomUUID());
                UUID emp2Party = parties.createPerson(conn, runId, UUID.randomUUID(), "Employee Two", "EMP-B-002",
                        branchB, officerActor, SEED_INSTANT, UUID.randomUUID());

                companyAccountId = UUID.randomUUID();
                employee1AccountId = UUID.randomUUID();
                employee2AccountId = UUID.randomUUID();

                accounts.openCompanyAccount(conn, runId, companyAccountId, "company-a", branchA, Book.CONV,
                        corporateTpl.id(), company, BUSINESS_DATE, officerActor, verifierActor, SEED_INSTANT, UUID.randomUUID());
                accounts.openIndividualAccount(conn, runId, employee1AccountId, "employee-b", branchB, Book.CONV,
                        individualTpl.id(), emp1Party, BUSINESS_DATE, officerActor, verifierActor, SEED_INSTANT, UUID.randomUUID());
                accounts.openIndividualAccount(conn, runId, employee2AccountId, "employee-b-2", branchB, Book.CONV,
                        individualTpl.id(), emp2Party, BUSINESS_DATE, officerActor, verifierActor, SEED_INSTANT, UUID.randomUUID());

                // 1. Branch A & Branch B Tellers
                UUID tellerAPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Teller Branch A", "ACTIVE", "SYN-TA-" + runId);
                tellerAActor = org.createActor(conn, runId, UUID.randomUUID(), reqSub(subjects, "tellerA"), tellerAPerson, ActorKind.HUMAN, "ACTIVE");
                for (String act : List.of("OPEN_CASH_UNIT", "VIEW_CASH_UNIT", "CASH_DEPOSIT", "CASH_WITHDRAWAL", "RECORD_CASH_COUNT")) {
                    grantBranchLimited(access, conn, runId, tellerAPerson, "HEAD_TELLER", act,
                            "BRANCH_CASH_OPERATIONS", branchA, 2_000_000L, 5_000_000L, issuerPerson, grantReviewer, corr);
                }

                UUID tellerBPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Teller Branch B", "ACTIVE", "SYN-TB-" + runId);
                tellerBActor = org.createActor(conn, runId, UUID.randomUUID(), reqSub(subjects, "tellerB"), tellerBPerson, ActorKind.HUMAN, "ACTIVE");
                for (String act : List.of("OPEN_CASH_UNIT", "VIEW_CASH_UNIT", "OPENING_CASH", "CASH_DEPOSIT", "CASH_WITHDRAWAL", "RECORD_CASH_COUNT", "REVIEW_CASH_COUNT")) {
                    grantBranchLimited(access, conn, runId, tellerBPerson, "HEAD_TELLER", act,
                            "BRANCH_CASH_OPERATIONS", branchB, 2_000_000L, 5_000_000L, issuerPerson, grantReviewer, corr);
                }

                // 2. Company Preparer with TWO logins mapped to the SAME organization.person (Step 3 self-approval test!)
                UUID preparerPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Company Preparer", "ACTIVE", "SYN-PREP-" + runId);
                preparer1Actor = org.createActor(conn, runId, UUID.randomUUID(), reqSub(subjects, "preparer1"), preparerPerson, ActorKind.HUMAN, "ACTIVE");
                preparer2Actor = org.createActor(conn, runId, UUID.randomUUID(), reqSub(subjects, "preparer2"), preparerPerson, ActorKind.HUMAN, "ACTIVE");
                grantAccount(access, conn, runId, preparerPerson, "COMPANY_PREPARER", "SUBMIT_PAYROLL",
                        "CORPORATE_PAYMENTS", companyAccountId, 1_000_000L, 3_000_000L, issuerPerson, grantReviewer, corr);
                grantAccount(access, conn, runId, preparerPerson, "COMPANY_PREPARER", "APPROVE_PAYROLL",
                        "CORPORATE_PAYMENTS", companyAccountId, 1_000_000L, 3_000_000L, issuerPerson, grantReviewer, corr);
                grantAccount(access, conn, runId, preparerPerson, "COMPANY_PREPARER", "VIEW_ACCOUNT",
                        "ACCOUNT_READ", companyAccountId, null, null, issuerPerson, grantReviewer, corr);
                grantAccount(access, conn, runId, preparerPerson, "COMPANY_PREPARER", "VIEW_INSTRUCTION",
                        "PAYMENT_READ", companyAccountId, null, null, issuerPerson, grantReviewer, corr);
                parties.linkPersonToAccount(conn, runId, UUID.randomUUID(), companyAccountId, preparerPerson,
                        PartyCapacity.SIGNATORY, SEED_INSTANT, officerActor, SEED_INSTANT, UUID.randomUUID());
                access.issueMandate(conn, new MandateSpec(runId, UUID.randomUUID(), company, preparerPerson, companyAccountId,
                        bank.access.Book.CONV, "APPROVE_PAYROLL", "ORG-1", 1, 1_000_000L, 1, 3_000_000L,
                        SEED_INSTANT, null, verifierPerson, UUID.randomUUID()));

                // 3. Independent Company Signatory
                UUID signatoryPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Company Signatory", "ACTIVE", "SYN-SIGN-" + runId);
                signatoryActor = org.createActor(conn, runId, UUID.randomUUID(), reqSub(subjects, "signatory"), signatoryPerson, ActorKind.HUMAN, "ACTIVE");
                grantAccount(access, conn, runId, signatoryPerson, "COMPANY_SIGNATORY", "APPROVE_PAYROLL",
                        "CORPORATE_PAYMENTS", companyAccountId, 1_000_000L, 3_000_000L, issuerPerson, grantReviewer, corr);
                grantAccount(access, conn, runId, signatoryPerson, "COMPANY_SIGNATORY", "VIEW_ACCOUNT",
                        "ACCOUNT_READ", companyAccountId, null, null, issuerPerson, grantReviewer, corr);
                grantAccount(access, conn, runId, signatoryPerson, "COMPANY_SIGNATORY", "VIEW_INSTRUCTION",
                        "PAYMENT_READ", companyAccountId, null, null, issuerPerson, grantReviewer, corr);
                parties.linkPersonToAccount(conn, runId, UUID.randomUUID(), companyAccountId, signatoryPerson,
                        PartyCapacity.SIGNATORY, SEED_INSTANT, officerActor, SEED_INSTANT, UUID.randomUUID());
                signatoryMandateId = UUID.randomUUID();
                access.issueMandate(conn, new MandateSpec(runId, signatoryMandateId, company, signatoryPerson, companyAccountId,
                        bank.access.Book.CONV, "APPROVE_PAYROLL", "ORG-1", 1, 1_000_000L, 1, 3_000_000L,
                        SEED_INSTANT, null, verifierPerson, UUID.randomUUID()));

                // 4. Employee 1 & Employee 2 (strictly scoped to their OWN account only!)
                employee1Actor = org.createActor(conn, runId, UUID.randomUUID(), reqSub(subjects, "employee1"), emp1Party, ActorKind.HUMAN, "ACTIVE");
                grantAccount(access, conn, runId, emp1Party, "INDIVIDUAL_CUSTOMER", "VIEW_ACCOUNT",
                        "ACCOUNT_READ", employee1AccountId, null, null, issuerPerson, grantReviewer, corr);
                grantAccount(access, conn, runId, emp1Party, "INDIVIDUAL_CUSTOMER", "VIEW_INSTRUCTION",
                        "PAYMENT_READ", employee1AccountId, null, null, issuerPerson, grantReviewer, corr);

                employee2Actor = org.createActor(conn, runId, UUID.randomUUID(), reqSub(subjects, "employee2"), emp2Party, ActorKind.HUMAN, "ACTIVE");
                grantAccount(access, conn, runId, emp2Party, "INDIVIDUAL_CUSTOMER", "VIEW_ACCOUNT",
                        "ACCOUNT_READ", employee2AccountId, null, null, issuerPerson, grantReviewer, corr);
                grantAccount(access, conn, runId, emp2Party, "INDIVIDUAL_CUSTOMER", "VIEW_INSTRUCTION",
                        "PAYMENT_READ", employee2AccountId, null, null, issuerPerson, grantReviewer, corr);

                // 5. Independent Cash Count Reviewer & Finance Closer
                UUID reviewerPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Independent Reviewer", "ACTIVE", "SYN-INDREV-" + runId);
                reviewerActor = org.createActor(conn, runId, UUID.randomUUID(), reqSub(subjects, "reviewer"), reviewerPerson, ActorKind.HUMAN, "ACTIVE");
                for (UUID br : List.of(branchA, branchB)) {
                    grantBranch(access, conn, runId, reviewerPerson, "BRANCH_MANAGER", "VIEW_CASH_UNIT",
                            "BRANCH_CASH_OPERATIONS", br, issuerPerson, grantReviewer, corr);
                    grantBranch(access, conn, runId, reviewerPerson, "BRANCH_MANAGER", "REVIEW_CASH_COUNT",
                            "BRANCH_CASH_OPERATIONS", br, issuerPerson, grantReviewer, corr);
                }
                for (String act : List.of(CloseOrchestrator.ACTION_CLOSE_PERIOD, CloseOrchestrator.ACTION_VIEW_PERIOD, CloseOrchestrator.ACTION_VIEW_SNAPSHOT)) {
                    grantInst(access, conn, runId, reviewerPerson, "CONTROLLER", act,
                            CloseOrchestrator.PURPOSE_FINANCE_CLOSE, issuerPerson, grantReviewer, corr);
                }

                conn.commit();
            } catch (Exception ex) {
                conn.rollback();
                throw ex;
            }
        }

        // Open Branch A & Branch B tills through PaymentService so custodianship & audit are canonical.
        PaymentService payments = new PaymentService(ds, access);
        CashUnitView tillA = payments.openCashUnit(
                PaymentContext.of(runId, tellerAActor, START_CLOCK, "seed-open-till-a"),
                new OpenCashUnitRequest(branchA, CashUnitKind.TILL, "TILL-A", Book.CONV, tellerAActor));
        CashUnitView tillB = payments.openCashUnit(
                PaymentContext.of(runId, tellerBActor, START_CLOCK, "seed-open-till-b"),
                new OpenCashUnitRequest(branchB, CashUnitKind.TILL, "TILL-B", Book.CONV, tellerBActor));

        ObjectNode manifest = MAPPER.createObjectNode();
        manifest.put("runId", runId.toString());
        manifest.put("policy", "ORG-1");
        manifest.put("businessDate", BUSINESS_DATE.toString());
        manifest.put("periodId", periodId.toString());
        manifest.put("branchAId", branchA.toString());
        manifest.put("branchBId", branchB.toString());
        manifest.put("tillAId", tillA.id().toString());
        manifest.put("tillBId", tillB.id().toString());
        manifest.put("companyAccountId", companyAccountId.toString());
        manifest.put("employee1AccountId", employee1AccountId.toString());
        manifest.put("employee2AccountId", employee2AccountId.toString());
        manifest.put("signatoryMandateId", signatoryMandateId.toString());
        manifest.put("verifierActorId", verifierActor.toString());
        manifest.put("openingSha256", openingSha);
        manifest.put("manifestSha256", manifestSha);
        ObjectNode actors = manifest.putObject("actors");
        actors.put("tellerA", tellerAActor.toString());
        actors.put("tellerB", tellerBActor.toString());
        actors.put("preparer1", preparer1Actor.toString());
        actors.put("preparer2", preparer2Actor.toString());
        actors.put("signatory", signatoryActor.toString());
        actors.put("employee1", employee1Actor.toString());
        actors.put("employee2", employee2Actor.toString());
        actors.put("reviewer", reviewerActor.toString());

        Files.createDirectories(outPath.toAbsolutePath().getParent());
        MAPPER.writerWithDefaultPrettyPrinter().writeValue(outPath.toFile(), manifest);
        System.out.println("Seeded D2 run " + runId + " (openingSha256=" + openingSha + ")");
    }

    private static void revokeSignatory(PGSimpleDataSource ds, UUID runId, UUID mandateId, UUID verifierPersonId)
            throws SQLException {
        AccessService access = new AccessService(ds::getConnection);
        ClockService clock = new ClockService(ds);
        try (Connection conn = ds.getConnection()) {
            conn.setAutoCommit(false);
            Instant now = clock.current(conn, runId).currentInstant();
            access.revokeMandate(conn, runId, mandateId, verifierPersonId, now, UUID.randomUUID());
            conn.commit();
        }
        System.out.println("Revoked signatory mandate " + mandateId + " in run " + runId);
    }

    private static void grantInst(
            AccessService access, Connection conn, UUID runId, UUID personId,
            String role, String action, String purpose, UUID issuer, UUID reviewer, UUID corr) throws SQLException {
        access.issueRoleGrant(conn, new RoleGrantSpec(
                runId, UUID.randomUUID(), personId, role, action, purpose, AccessPolicy.POLICY_ORG_1,
                GrantEffect.ALLOW, ScopeKind.INSTITUTION, null, null, null, null, null,
                false, null, SEED_INSTANT.minusSeconds(3600), null, issuer, reviewer, corr, null));
    }

    private static void grantBranch(
            AccessService access, Connection conn, UUID runId, UUID personId,
            String role, String action, String purpose, UUID branchId, UUID issuer, UUID reviewer, UUID corr) throws SQLException {
        access.issueRoleGrant(conn, new RoleGrantSpec(
                runId, UUID.randomUUID(), personId, role, action, purpose, AccessPolicy.POLICY_ORG_1,
                GrantEffect.ALLOW, ScopeKind.BRANCH, branchId, null, null, null, null,
                false, null, SEED_INSTANT.minusSeconds(3600), null, issuer, reviewer, corr, null));
    }

    private static void grantBranchLimited(
            AccessService access, Connection conn, UUID runId, UUID personId,
            String role, String action, String purpose, UUID branchId,
            Long perTx, Long dailyCap, UUID issuer, UUID reviewer, UUID corr) throws SQLException {
        access.issueRoleGrant(conn, new RoleGrantSpec(
                runId, UUID.randomUUID(), personId, role, action, purpose, AccessPolicy.POLICY_ORG_1,
                GrantEffect.ALLOW, ScopeKind.BRANCH_BOOK, branchId, bank.access.Book.CONV, null, perTx, dailyCap,
                false, null, SEED_INSTANT.minusSeconds(3600), null, issuer, reviewer, corr, null));
    }

    private static void grantAccount(
            AccessService access, Connection conn, UUID runId, UUID personId,
            String role, String action, String purpose, UUID accountId,
            Long perTx, Long dailyCap, UUID issuer, UUID reviewer, UUID corr) throws SQLException {
        access.issueRoleGrant(conn, new RoleGrantSpec(
                runId, UUID.randomUUID(), personId, role, action, purpose, AccessPolicy.POLICY_ORG_1,
                GrantEffect.ALLOW, ScopeKind.ACCOUNT, null, bank.access.Book.CONV, accountId, perTx, dailyCap,
                false, null, SEED_INSTANT.minusSeconds(3600), null, issuer, reviewer, corr, null));
    }

    private static String reqSub(JsonNode subjects, String key) {
        String s = subjects.path(key).path("subject").asText("");
        if (s.isBlank()) throw new IllegalArgumentException("Missing subject for " + key);
        return s;
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static String requireEnv(String name) {
        String val = System.getenv(name);
        if (val == null || val.isBlank()) throw new IllegalStateException("Missing env " + name);
        return val;
    }
}
