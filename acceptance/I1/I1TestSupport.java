package bank.i1;

import bank.access.AccessPolicy;
import bank.access.AccessService;
import bank.access.ActorKind;
import bank.access.GrantEffect;
import bank.access.OrganizationService;
import bank.access.RoleGrantSpec;
import bank.access.ScopeKind;
import bank.accounting.Book;
import bank.accounting.ChartCatalog;
import bank.accounting.PeriodRecord;
import bank.accounting.PeriodService;
import bank.accounting.PositionService;
import bank.products.common.ExposureControlService;
import bank.products.common.ProductGovernance;
import bank.products.common.ProductModels.ProductContext;
import bank.reporting.FinancialReportingService;
import bank.reporting.QuarterAndYearCloseService;
import bank.risk.RiskAndGovernanceService;
import bank.treasury.TreasuryService;
import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * Self-contained acceptance fixture and PostgreSQL connection helper for Milestone I1
 * (Treasury, Collateral, Risk, Governance, Financial Reporting, Quarter/Year Close).
 */
final class I1TestSupport {

    static final LocalDate DAY_1 = LocalDate.of(2026, 6, 29);
    static final LocalDate DAY_Q2_END = LocalDate.of(2026, 6, 30);
    static final LocalDate DAY_YEAR_END = LocalDate.of(2026, 12, 31);
    static final Instant T_MORNING = Instant.parse("2026-06-29T08:00:00Z");
    static final Instant T_CUTOFF = Instant.parse("2026-06-30T16:00:00Z");
    static final String FIXTURE_DIGEST = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    private I1TestSupport() {}

    static Connection openConnection() throws SQLException {
        String url = requireEnv("BANK_DB_URL");
        String user = requireEnv("BANK_DB_USER");
        String password = requireEnv("BANK_DB_PASSWORD");
        Connection conn = DriverManager.getConnection(url, user, password);
        conn.setAutoCommit(false);
        return conn;
    }

    private static String requireEnv(String key) {
        String val = System.getenv(key);
        if (val == null || val.isBlank()) {
            throw new IllegalStateException("UNPROVISIONED: missing required environment variable " + key);
        }
        return val;
    }

    record I1RunFixture(
            UUID runId,
            UUID bankCompanyId,
            UUID branchA,
            UUID branchB,
            UUID periodId,
            UUID systemActorId,
            UUID issuerPersonId,
            UUID reviewerPersonId,
            UUID treasuryDealerPersonId,
            UUID treasuryDealerActorId,
            UUID treasuryReviewerPersonId,
            UUID treasuryReviewerActorId,
            UUID financeMakerPersonId,
            UUID financeMakerActorId,
            UUID financeMakerAltActorId,
            UUID controllerCheckerPersonId,
            UUID controllerCheckerActorId,
            UUID riskAnalystPersonId,
            UUID riskAnalystActorId,
            UUID headOfRiskPersonId,
            UUID headOfRiskActorId,
            UUID ceoPersonId,
            UUID ceoActorId,
            UUID ned1PersonId,
            UUID ned1ActorId,
            UUID ned2PersonId,
            UUID ned3PersonId,
            UUID extAud1PersonId,
            UUID extAud1ActorId,
            UUID extAud2PersonId,
            UUID extAud2ActorId,
            UUID intAudPersonId,
            UUID intAudActorId,
            UUID supervisorPersonId,
            UUID supervisorActorId,
            UUID customerPersonId,
            UUID tplAc01Conv,
            UUID tplAc01Isl,
            UUID tplCr01,
            UUID convCustomerAccountId,
            UUID islCustomerAccountId) {}

    static I1RunFixture seedBaseRun(Connection conn, AccessService accessService, LocalDate startDate)
            throws SQLException {
        OrganizationService org = accessService.organization();
        UUID runId = UUID.randomUUID();
        UUID corr = UUID.randomUUID();
        UUID bankCompanyId = UUID.randomUUID();
        UUID branchA = UUID.randomUUID();
        UUID branchB = UUID.randomUUID();
        Instant eff = startDate.atStartOfDay().minusDays(30).toInstant(java.time.ZoneOffset.UTC);

        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO integration.run (id, entity, calendar, policy, fixture_digest)
                VALUES (?, 'EG-SIM-BANK-I1', 'Africa/Cairo', 'ORG-1', ?)
                """)) {
            ps.setObject(1, runId);
            ps.setString(2, FIXTURE_DIGEST);
            ps.executeUpdate();
        }

        UUID systemActorId = UUID.randomUUID();
        org.createActor(conn, runId, systemActorId, "system:i1:" + runId, null, ActorKind.SYSTEM, "ACTIVE");
        org.createCompany(conn, runId, bankCompanyId, "CR-BANK-" + runId, "Sim National Bank SAE", "ACTIVE");
        org.createBranch(conn, runId, branchA, "BR-I1-A", "CAIRO", null, "ACTIVE");
        org.createBranch(conn, runId, branchB, "BR-I1-B", "ALEX", null, "ACTIVE");

        UUID issuerP = UUID.randomUUID();
        UUID reviewerP = UUID.randomUUID();
        UUID tdP = UUID.randomUUID();
        UUID trP = UUID.randomUUID();
        UUID finP = UUID.randomUUID();
        UUID ctrlP = UUID.randomUUID();
        UUID raP = UUID.randomUUID();
        UUID horP = UUID.randomUUID();
        UUID ceoP = UUID.randomUUID();
        UUID ned1P = UUID.randomUUID();
        UUID ned2P = UUID.randomUUID();
        UUID ned3P = UUID.randomUUID();
        UUID ea1P = UUID.randomUUID();
        UUID ea2P = UUID.randomUUID();
        UUID iaP = UUID.randomUUID();
        UUID supP = UUID.randomUUID();
        UUID custP = UUID.randomUUID();

        org.createPerson(conn, runId, issuerP, "Grant Issuer", "ACTIVE", "SYN-ISS-" + runId);
        org.createPerson(conn, runId, reviewerP, "Grant Reviewer", "ACTIVE", "SYN-REV-" + runId);
        org.createPerson(conn, runId, tdP, "Treasury Dealer", "ACTIVE", "SYN-TD-" + runId);
        org.createPerson(conn, runId, trP, "Treasury Reviewer", "ACTIVE", "SYN-TR-" + runId);
        org.createPerson(conn, runId, finP, "Finance Accountant", "ACTIVE", "SYN-FIN-" + runId);
        org.createPerson(conn, runId, ctrlP, "Bank Controller", "ACTIVE", "SYN-CTL-" + runId);
        org.createPerson(conn, runId, raP, "Risk Analyst", "ACTIVE", "SYN-RA-" + runId);
        org.createPerson(conn, runId, horP, "Head of Risk", "ACTIVE", "SYN-HOR-" + runId);
        org.createPerson(conn, runId, ceoP, "Chief Executive", "ACTIVE", "SYN-CEO-" + runId);
        org.createPerson(conn, runId, ned1P, "NED One", "ACTIVE", "SYN-NED1-" + runId);
        org.createPerson(conn, runId, ned2P, "NED Two", "ACTIVE", "SYN-NED2-" + runId);
        org.createPerson(conn, runId, ned3P, "NED Three", "ACTIVE", "SYN-NED3-" + runId);
        org.createPerson(conn, runId, ea1P, "Ext Auditor One", "ACTIVE", "SYN-EA1-" + runId);
        org.createPerson(conn, runId, ea2P, "Ext Auditor Two", "ACTIVE", "SYN-EA2-" + runId);
        org.createPerson(conn, runId, iaP, "Internal Auditor", "ACTIVE", "SYN-IA-" + runId);
        org.createPerson(conn, runId, supP, "Prudential Supervisor", "ACTIVE", "SYN-SUP-" + runId);
        org.createPerson(conn, runId, custP, "Retail Borrower", "ACTIVE", "SYN-CUS-" + runId);

        UUID tdA = UUID.randomUUID();
        UUID trA = UUID.randomUUID();
        UUID finA = UUID.randomUUID();
        UUID finAltA = UUID.randomUUID();
        UUID ctrlA = UUID.randomUUID();
        UUID raA = UUID.randomUUID();
        UUID horA = UUID.randomUUID();
        UUID ceoA = UUID.randomUUID();
        UUID ned1A = UUID.randomUUID();
        UUID ea1A = UUID.randomUUID();
        UUID ea2A = UUID.randomUUID();
        UUID iaA = UUID.randomUUID();
        UUID supA = UUID.randomUUID();

        org.createActor(conn, runId, tdA, "oidc:td:" + runId, tdP, ActorKind.HUMAN, "ACTIVE");
        org.createActor(conn, runId, trA, "oidc:tr:" + runId, trP, ActorKind.HUMAN, "ACTIVE");
        org.createActor(conn, runId, finA, "oidc:fin:" + runId, finP, ActorKind.HUMAN, "ACTIVE");
        org.createActor(conn, runId, finAltA, "oidc:fin-alt:" + runId, finP, ActorKind.HUMAN, "ACTIVE");
        org.createActor(conn, runId, ctrlA, "oidc:ctrl:" + runId, ctrlP, ActorKind.HUMAN, "ACTIVE");
        org.createActor(conn, runId, raA, "oidc:ra:" + runId, raP, ActorKind.HUMAN, "ACTIVE");
        org.createActor(conn, runId, horA, "oidc:hor:" + runId, horP, ActorKind.HUMAN, "ACTIVE");
        org.createActor(conn, runId, ceoA, "oidc:ceo:" + runId, ceoP, ActorKind.HUMAN, "ACTIVE");
        org.createActor(conn, runId, ned1A, "oidc:ned1:" + runId, ned1P, ActorKind.HUMAN, "ACTIVE");
        org.createActor(conn, runId, ea1A, "oidc:ea1:" + runId, ea1P, ActorKind.HUMAN, "ACTIVE");
        org.createActor(conn, runId, ea2A, "oidc:ea2:" + runId, ea2P, ActorKind.HUMAN, "ACTIVE");
        org.createActor(conn, runId, iaA, "oidc:ia:" + runId, iaP, ActorKind.HUMAN, "ACTIVE");
        org.createActor(conn, runId, supA, "oidc:sup:" + runId, supP, ActorKind.HUMAN, "ACTIVE");

        ChartCatalog.seedChart(conn, runId, startDate.minusDays(10), systemActorId, corr);
        PeriodRecord period = PeriodService.openInitialPeriod(conn, runId, startDate, systemActorId, corr);

        UUID tplAc01Conv = seedApprovedTemplate(conn, runId, "AC01", Book.CONV, "J02", startDate.minusDays(5), systemActorId, corr);
        UUID tplAc01Isl = seedApprovedTemplate(conn, runId, "AC01", Book.ISL, "J02", startDate.minusDays(5), systemActorId, corr);
        UUID tplCr01 = seedApprovedTemplate(conn, runId, "CR01", Book.CONV, "J07", startDate.minusDays(5), systemActorId, corr);
        UUID convCustAcct = seedAccount(conn, runId, branchA, Book.CONV, tplAc01Conv, "I1-CONV-001", custP, null, startDate, systemActorId, corr);
        UUID islCustAcct = seedAccount(conn, runId, branchA, Book.ISL, tplAc01Isl, "I1-ISL-001", custP, null, startDate, systemActorId, corr);

        // Treasury grants (Maker: TREASURY_DEALER, Checker: TREASURY_REVIEWER, Credit: CREDIT_AUTHORITY)
        grant(conn, accessService, runId, tdP, "TREASURY_DEALER", TreasuryService.ACTION_RECORD_CAPITAL, TreasuryService.PURPOSE_TREASURY, eff, issuerP, reviewerP, corr);
        grant(conn, accessService, runId, tdP, "TREASURY_DEALER", TreasuryService.ACTION_REGISTER_COLLATERAL, TreasuryService.PURPOSE_TREASURY, eff, issuerP, reviewerP, corr);
        grant(conn, accessService, runId, tdP, "TREASURY_DEALER", TreasuryService.ACTION_ORIGINATE_FUNDING, TreasuryService.PURPOSE_TREASURY, eff, issuerP, reviewerP, corr);
        grant(conn, accessService, runId, tdP, "TREASURY_DEALER", TreasuryService.ACTION_POST_TREASURY_ACCRUAL, TreasuryService.PURPOSE_TREASURY, eff, issuerP, reviewerP, corr);
        grant(conn, accessService, runId, tdP, "TREASURY_DEALER", TreasuryService.ACTION_PLACE_FUNDS, TreasuryService.PURPOSE_TREASURY, eff, issuerP, reviewerP, corr);
        grant(conn, accessService, runId, tdP, "TREASURY_DEALER", TreasuryService.ACTION_REDEEM_PLACEMENT, TreasuryService.PURPOSE_TREASURY, eff, issuerP, reviewerP, corr);
        grant(conn, accessService, runId, tdP, "TREASURY_DEALER", TreasuryService.ACTION_REPAY_FUNDING, TreasuryService.PURPOSE_TREASURY, eff, issuerP, reviewerP, corr);
        grant(conn, accessService, runId, tdP, "TREASURY_DEALER", TreasuryService.ACTION_UNLOCK_COLLATERAL, TreasuryService.PURPOSE_TREASURY, eff, issuerP, reviewerP, corr);
        // Intentionally also give tdP APPROVE_TREASURY_FUNDING so self-approval isolation tests person separation
        grant(conn, accessService, runId, tdP, "TREASURY_DEALER", TreasuryService.ACTION_APPROVE_FUNDING, TreasuryService.PURPOSE_TREASURY, eff, issuerP, reviewerP, corr);
        grant(conn, accessService, runId, trP, "TREASURY_REVIEWER", TreasuryService.ACTION_APPROVE_FUNDING, TreasuryService.PURPOSE_TREASURY, eff, issuerP, reviewerP, corr);
        grant(conn, accessService, runId, trP, "TREASURY_REVIEWER", TreasuryService.ACTION_REPAY_FUNDING, TreasuryService.PURPOSE_TREASURY, eff, issuerP, reviewerP, corr);
        grant(conn, accessService, runId, trP, "TREASURY_REVIEWER", TreasuryService.ACTION_UNLOCK_COLLATERAL, TreasuryService.PURPOSE_TREASURY, eff, issuerP, reviewerP, corr);

        // Credit + Collections grants for crisis fixture loans/allowances (using P2 credit services)
        grant(conn, accessService, runId, finP, "CREDIT_AUTHORITY", ProductGovernance.ACTION_MANAGE_EXPOSURE, ProductGovernance.PURPOSE_CREDIT_RISK, eff, issuerP, reviewerP, corr);
        grant(conn, accessService, runId, finP, "CREDIT_AUTHORITY", ProductGovernance.ACTION_APPROVE_CONTRACT, ProductGovernance.PURPOSE_PRODUCT_ORIGINATION, eff, issuerP, reviewerP, corr);
        grant(conn, accessService, runId, finP, "CREDIT_AUTHORITY", ProductGovernance.ACTION_ADJUST_ALLOWANCE, ProductGovernance.PURPOSE_PRODUCT_SERVICING, eff, issuerP, reviewerP, corr);
        grant(conn, accessService, runId, ctrlP, "CREDIT_AUTHORITY", ProductGovernance.ACTION_APPROVE_WRITEOFF, ProductGovernance.PURPOSE_PRODUCT_SERVICING, eff, issuerP, reviewerP, corr);

        // Finance & Reporting grants (Maker: FINANCE_ACCOUNTANT, Checker: CONTROLLER)
        grant(conn, accessService, runId, finP, "FINANCE_ACCOUNTANT", FinancialReportingService.ACTION_RECONCILE_PEER, FinancialReportingService.PURPOSE_REPORTING, eff, issuerP, reviewerP, corr);
        grant(conn, accessService, runId, finP, "FINANCE_ACCOUNTANT", FinancialReportingService.ACTION_PROPOSE_ADJUSTMENT, FinancialReportingService.PURPOSE_REPORTING, eff, issuerP, reviewerP, corr);
        grant(conn, accessService, runId, finP, "FINANCE_ACCOUNTANT", FinancialReportingService.ACTION_APPROVE_ADJUSTMENT, FinancialReportingService.PURPOSE_REPORTING, eff, issuerP, reviewerP, corr);
        grant(conn, accessService, runId, finP, "FINANCE_ACCOUNTANT", FinancialReportingService.ACTION_GENERATE_SNAPSHOT, FinancialReportingService.PURPOSE_REPORTING, eff, issuerP, reviewerP, corr);
        grant(conn, accessService, runId, ctrlP, "CONTROLLER", FinancialReportingService.ACTION_APPROVE_ADJUSTMENT, FinancialReportingService.PURPOSE_REPORTING, eff, issuerP, reviewerP, corr);
        grant(conn, accessService, runId, ctrlP, "CONTROLLER", FinancialReportingService.ACTION_GENERATE_SNAPSHOT, FinancialReportingService.PURPOSE_REPORTING, eff, issuerP, reviewerP, corr);
        grant(conn, accessService, runId, ctrlP, "CONTROLLER", FinancialReportingService.ACTION_PUBLISH_SNAPSHOT, FinancialReportingService.PURPOSE_REPORTING, eff, issuerP, reviewerP, corr);
        grant(conn, accessService, runId, ctrlP, "CONTROLLER", QuarterAndYearCloseService.ACTION_RUN_CLOSE_CYCLE, FinancialReportingService.PURPOSE_REPORTING, eff, issuerP, reviewerP, corr);

        // Risk, Board, CEO, Audit, and Supervisor grants
        grant(conn, accessService, runId, raP, "RISK_ANALYST", RiskAndGovernanceService.ACTION_EVALUATE_RISK, RiskAndGovernanceService.PURPOSE_RISK, eff, issuerP, reviewerP, corr);
        grant(conn, accessService, runId, raP, "RISK_ANALYST", RiskAndGovernanceService.ACTION_PUBLISH_BOARD_LIMIT, RiskAndGovernanceService.PURPOSE_BOARD_GOVERNANCE, eff, issuerP, reviewerP, corr);
        grant(conn, accessService, runId, horP, "HEAD_OF_RISK", RiskAndGovernanceService.ACTION_EVALUATE_RISK, RiskAndGovernanceService.PURPOSE_RISK, eff, issuerP, reviewerP, corr);
        grant(conn, accessService, runId, horP, "HEAD_OF_RISK", RiskAndGovernanceService.ACTION_TRIGGER_ESCALATION, RiskAndGovernanceService.PURPOSE_RISK, eff, issuerP, reviewerP, corr);
        grant(conn, accessService, runId, horP, "HEAD_OF_RISK", RiskAndGovernanceService.ACTION_RECORD_RECOVERY, RiskAndGovernanceService.PURPOSE_RISK, eff, issuerP, reviewerP, corr);
        grant(conn, accessService, runId, horP, "HEAD_OF_RISK", ProductGovernance.ACTION_MANAGE_EXPOSURE, ProductGovernance.PURPOSE_CREDIT_RISK, eff, issuerP, reviewerP, corr);

        grant(conn, accessService, runId, ceoP, "CEO", RiskAndGovernanceService.ACTION_PUBLISH_BOARD_LIMIT, RiskAndGovernanceService.PURPOSE_BOARD_GOVERNANCE, eff, issuerP, reviewerP, corr);
        grant(conn, accessService, runId, ceoP, "CEO", RiskAndGovernanceService.ACTION_RETEST_RECOVERY, RiskAndGovernanceService.PURPOSE_BOARD_GOVERNANCE, eff, issuerP, reviewerP, corr);

        grant(conn, accessService, runId, ned1P, "NON_EXECUTIVE_DIRECTOR", RiskAndGovernanceService.ACTION_PUBLISH_BOARD_LIMIT, RiskAndGovernanceService.PURPOSE_BOARD_GOVERNANCE, eff, issuerP, reviewerP, corr);
        grant(conn, accessService, runId, ned1P, "NON_EXECUTIVE_DIRECTOR", RiskAndGovernanceService.ACTION_CHARTER_COMMITTEE, RiskAndGovernanceService.PURPOSE_BOARD_GOVERNANCE, eff, issuerP, reviewerP, corr);
        grant(conn, accessService, runId, ned1P, "NON_EXECUTIVE_DIRECTOR", RiskAndGovernanceService.ACTION_APPOINT_AUDITOR, RiskAndGovernanceService.PURPOSE_BOARD_GOVERNANCE, eff, issuerP, reviewerP, corr);

        grantWithCompany(conn, accessService, runId, ea1P, "EXTERNAL_AUDITOR", RiskAndGovernanceService.ACTION_RETEST_RECOVERY, RiskAndGovernanceService.PURPOSE_BOARD_GOVERNANCE, eff, issuerP, reviewerP, corr, bankCompanyId);
        grantWithCompany(conn, accessService, runId, ea1P, "EXTERNAL_AUDITOR", FinancialReportingService.ACTION_INSPECT_STATEMENTS, "EXTERNAL_AUDIT", eff, issuerP, reviewerP, corr, bankCompanyId);
        grantWithCompany(conn, accessService, runId, ea1P, "EXTERNAL_AUDITOR", "EXTERNAL_AUDIT_INSPECT", "EXTERNAL_AUDIT", eff, issuerP, reviewerP, corr, bankCompanyId);
        grantWithCompany(conn, accessService, runId, ea2P, "EXTERNAL_AUDITOR", FinancialReportingService.ACTION_INSPECT_STATEMENTS, "EXTERNAL_AUDIT", eff, issuerP, reviewerP, corr, bankCompanyId);
        grantWithCompany(conn, accessService, runId, ea2P, "EXTERNAL_AUDITOR", "EXTERNAL_AUDIT_INSPECT", "EXTERNAL_AUDIT", eff, issuerP, reviewerP, corr, bankCompanyId);

        grant(conn, accessService, runId, iaP, "INTERNAL_AUDITOR", FinancialReportingService.ACTION_INSPECT_STATEMENTS, "INTERNAL_AUDITOR", eff, issuerP, reviewerP, corr);
        grant(conn, accessService, runId, supP, "SUPERVISOR", FinancialReportingService.ACTION_INSPECT_STATEMENTS, FinancialReportingService.PURPOSE_SUPERVISION, eff, issuerP, reviewerP, corr);
        grant(conn, accessService, runId, supP, "SUPERVISOR", RiskAndGovernanceService.ACTION_RETEST_RECOVERY, RiskAndGovernanceService.PURPOSE_BOARD_GOVERNANCE, eff, issuerP, reviewerP, corr);

        // Credit report for customer in CONV crisis fixtures
        ExposureControlService exp = new ExposureControlService(accessService);
        ProductContext finProdCtx = new ProductContext(runId, finA, corr, "ORG-1", startDate.atTime(8, 0).toInstant(java.time.ZoneOffset.UTC));
        exp.recordCreditReport(conn, finProdCtx, custP, null, "I1-CR-" + runId, 760, startDate.plusDays(180), null);

        conn.commit();
        return new I1RunFixture(
                runId, bankCompanyId, branchA, branchB, period.id(), systemActorId,
                issuerP, reviewerP, tdP, tdA, trP, trA, finP, finA, finAltA,
                ctrlP, ctrlA, raP, raA, horP, horA, ceoP, ceoA,
                ned1P, ned1A, ned2P, ned3P, ea1P, ea1A, ea2P, ea2A, iaP, iaA, supP, supA,
                custP, tplAc01Conv, tplAc01Isl, tplCr01, convCustAcct, islCustAcct);
    }

    static void grant(
            Connection conn, AccessService accessService, UUID runId, UUID personId,
            String role, String action, String purpose, Instant eff,
            UUID issuerP, UUID reviewerP, UUID corr) throws SQLException {
        grantWithCompany(conn, accessService, runId, personId, role, action, purpose, eff, issuerP, reviewerP, corr, null);
    }

    static void grantWithCompany(
            Connection conn, AccessService accessService, UUID runId, UUID personId,
            String role, String action, String purpose, Instant eff,
            UUID issuerP, UUID reviewerP, UUID corr, UUID auditedCompanyId) throws SQLException {
        accessService.issueRoleGrant(conn, new RoleGrantSpec(
                runId, UUID.randomUUID(), personId, role, action, purpose, AccessPolicy.POLICY_ORG_1,
                GrantEffect.ALLOW, ScopeKind.INSTITUTION, null, null, null,
                null, null, false, null, eff, null, issuerP, reviewerP, corr, auditedCompanyId));
    }

    static UUID seedApprovedTemplate(
            Connection conn, UUID runId, String code, Book book, String rule,
            LocalDate validFrom, UUID actor, UUID corr) throws SQLException {
        UUID id = UUID.randomUUID();
        UUID r1 = UUID.randomUUID();
        UUID r2 = UUID.randomUUID();
        UUID r1a = UUID.randomUUID();
        UUID r2a = UUID.randomUUID();
        OrganizationService org = new OrganizationService();
        org.createPerson(conn, runId, r1, "Risk-" + code + "-" + id, "ACTIVE", "SYN-IR1-" + id);
        org.createPerson(conn, runId, r2, "Fin-" + code + "-" + id, "ACTIVE", "SYN-IR2-" + id);
        org.createActor(conn, runId, r1a, "oidc:ir1:" + id, r1, ActorKind.HUMAN, "ACTIVE");
        org.createActor(conn, runId, r2a, "oidc:ir2:" + id, r2, ActorKind.HUMAN, "ACTIVE");

        String termsJson = "{\"allBranchesEligible\":true,\"currency\":\"EGP\","
                + "\"disclosures\":{\"en\":\"Simulated ORG-1 " + code + "\",\"ar\":\"محاكاة ORG-1 " + code + "\"}}";
        int rev = 1;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COALESCE(MAX(revision), 0) + 1 FROM products.template_version
                WHERE run = ? AND code = ? AND book = ?
                """)) {
            ps.setObject(1, runId);
            ps.setString(2, code);
            ps.setString(3, book.name());
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                rev = rs.getInt(1);
            }
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO products.template_version
                    (run, id, code, revision, book, terms, rule, valid_from, valid_to, status, actor, correlation)
                VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?, NULL, 'DRAFT', ?, ?)
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, id);
            ps.setString(3, code);
            ps.setInt(4, rev);
            ps.setString(5, book.name());
            ps.setString(6, termsJson);
            ps.setString(7, rule);
            ps.setDate(8, Date.valueOf(validFrom));
            ps.setObject(9, actor);
            ps.setObject(10, corr);
            ps.executeUpdate();
        }
        insertReview(conn, runId, id, "RISK", r1, r1a, corr);
        insertReview(conn, runId, id, "FINANCE", r2, r2a, corr);
        if (book == Book.ISL) {
            UUID r3 = UUID.randomUUID();
            UUID r3a = UUID.randomUUID();
            org.createPerson(conn, runId, r3, "Sharia-" + code + "-" + id, "ACTIVE", "SYN-IR3-" + id);
            org.createActor(conn, runId, r3a, "oidc:ir3:" + id, r3, ActorKind.HUMAN, "ACTIVE");
            insertReview(conn, runId, id, "SHARIA", r3, r3a, corr);
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE products.template_version
                SET status = 'EFFECTIVE', version = version + 1, updated_at = now()
                WHERE run = ? AND id = ?
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, id);
            ps.executeUpdate();
        }
        return id;
    }

    private static void insertReview(
            Connection conn, UUID runId, UUID templateId, String fn, UUID reviewer, UUID actor, UUID corr)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO products.review (run, id, template, function_code, reviewer, decision, expires, actor, correlation)
                VALUES (?, ?, ?, ?, ?, 'APPROVE', NULL, ?, ?)
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, UUID.randomUUID());
            ps.setObject(3, templateId);
            ps.setString(4, fn);
            ps.setObject(5, reviewer);
            ps.setObject(6, actor);
            ps.setObject(7, corr);
            ps.executeUpdate();
        }
    }

    static UUID seedAccount(
            Connection conn, UUID runId, UUID branchId, Book book, UUID templateId,
            String ref, UUID personId, UUID companyId, LocalDate opened, UUID actor, UUID corr) throws SQLException {
        UUID id = UUID.randomUUID();
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO accounts.account
                    (run, id, reference, branch, book, currency, template, status, opened, actor, correlation)
                VALUES (?, ?, ?, ?, ?, 'EGP', ?, 'ACTIVE', ?, ?, ?)
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, id);
            ps.setString(3, ref);
            ps.setObject(4, branchId);
            ps.setString(5, book.name());
            ps.setObject(6, templateId);
            ps.setDate(7, Date.valueOf(opened));
            ps.setObject(8, actor);
            ps.setObject(9, corr);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO accounts.party_link
                    (run, id, account, person, company, capacity, effective, actor, correlation)
                VALUES (?, ?, ?, ?, ?, 'OWNER', ?, ?, ?)
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, UUID.randomUUID());
            ps.setObject(3, id);
            ps.setObject(4, personId);
            ps.setObject(5, companyId);
            ps.setTimestamp(6, Timestamp.from(opened.atStartOfDay().minusDays(1).toInstant(java.time.ZoneOffset.UTC)));
            ps.setObject(7, actor);
            ps.setObject(8, corr);
            ps.executeUpdate();
        }
        PositionService.createPosition(conn, runId, id, book, 0L, null, actor, corr);
        return id;
    }
}
