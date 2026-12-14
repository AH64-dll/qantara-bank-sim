package bank.products;

import bank.access.AccessPolicy;
import bank.access.AccessService;
import bank.access.ActorKind;
import bank.access.GrantEffect;
import bank.access.OrganizationService;
import bank.access.RoleGrantSpec;
import bank.access.ScopeKind;
import bank.accounting.Book;
import bank.accounting.ChartCatalog;
import bank.accounting.JournalKind;
import bank.accounting.LedgerService;
import bank.accounting.LineDetailRef;
import bank.accounting.PeriodRecord;
import bank.accounting.PeriodService;
import bank.accounting.PositionService;
import bank.accounting.PostingLine;
import bank.accounting.PostingRequest;
import bank.accounting.Side;
import bank.products.common.ExposureControlService;
import bank.products.common.ProductGovernance;
import bank.products.common.ProductModels.ProductContext;
import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * Isolated PostgreSQL fixture support for P2 dual-book product acceptance tests.
 */
public final class P2TestSupport {

    public static final LocalDate DAY_1 = LocalDate.of(2026, 5, 3);
    public static final Instant DAY_1_MORNING = Instant.parse("2026-05-03T08:00:00Z");
    public static final String FIXTURE_DIGEST = "c".repeat(64);

    private P2TestSupport() {}

    public static Connection openConnection() throws SQLException {
        String url = envOr("BANK_DB_URL", "jdbc:postgresql://127.0.0.1:5432/bank");
        String user = envOr("BANK_DB_USER", "bank");
        String pass = envOr("BANK_DB_PASSWORD", "bank");
        Connection conn = DriverManager.getConnection(url, user, pass);
        conn.setAutoCommit(false);
        return conn;
    }

    public static AccessService newAccessService() {
        return new AccessService(P2TestSupport::openConnection);
    }

    public static DataSource newDataSource() {
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setURL(envOr("BANK_DB_URL", "jdbc:postgresql://127.0.0.1:5432/bank"));
        ds.setUser(envOr("BANK_DB_USER", "bank"));
        ds.setPassword(envOr("BANK_DB_PASSWORD", "bank"));
        return ds;
    }

    private static String envOr(String key, String fallback) {
        String val = System.getenv(key);
        return (val == null || val.isBlank()) ? fallback : val;
    }

    public record P2Fixture(
            UUID runId,
            UUID branchA,
            UUID branchB,
            UUID periodId,
            UUID systemActorId,
            UUID issuerPersonId,
            UUID reviewerPersonId,
            UUID opsPersonId,
            UUID opsActorId,
            UUID opsActor2Id,
            UUID approver2PersonId,
            UUID approver2ActorId,
            UUID customerPersonId,
            UUID customerActorId,
            UUID companyId,
            UUID convAccountId,
            UUID convZeroAccountId,
            UUID convSavingsAccountId,
            UUID convCounterpartyAccountId,
            UUID islAccountId,
            UUID islBranchBAccountId,
            UUID tplAc01Conv,
            UUID tplAc03,
            UUID tplAc04,
            UUID tplCr01,
            UUID tplCr02,
            UUID tplCr03,
            UUID tplCd02,
            UUID tplIs01BranchA) {}

    public static P2Fixture seedBaseRun(Connection conn, AccessService accessService) throws SQLException {
        OrganizationService org = accessService.organization();
        UUID runId = UUID.randomUUID();
        UUID corr = UUID.randomUUID();
        UUID branchA = UUID.randomUUID();
        UUID branchB = UUID.randomUUID();

        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO integration.run (id, entity, calendar, policy, fixture_digest)
                VALUES (?, 'EG-SIM-BANK-P2', 'Africa/Cairo', 'ORG-1', ?)
                """)) {
            ps.setObject(1, runId);
            ps.setString(2, FIXTURE_DIGEST);
            ps.executeUpdate();
        }

        UUID systemActorId = UUID.randomUUID();
        org.createActor(conn, runId, systemActorId, "system:p2:" + runId, null, ActorKind.SYSTEM, "ACTIVE");
        org.createBranch(conn, runId, branchA, "BR-P2-A", "CAIRO", null, "ACTIVE");
        org.createBranch(conn, runId, branchB, "BR-P2-B", "ALEX", null, "ACTIVE");

        UUID issuerPersonId = UUID.randomUUID();
        UUID reviewerPersonId = UUID.randomUUID();
        UUID opsPersonId = UUID.randomUUID();
        UUID approver2PersonId = UUID.randomUUID();
        UUID customerPersonId = UUID.randomUUID();
        UUID companyId = UUID.randomUUID();

        org.createPerson(conn, runId, issuerPersonId, "Issuer", "ACTIVE", "SYN-ISS-" + runId);
        org.createPerson(conn, runId, reviewerPersonId, "Reviewer", "ACTIVE", "SYN-REV-" + runId);
        org.createPerson(conn, runId, opsPersonId, "Product Officer", "ACTIVE", "SYN-OPS-" + runId);
        org.createPerson(conn, runId, approver2PersonId, "Credit Approver", "ACTIVE", "SYN-AP2-" + runId);
        org.createPerson(conn, runId, customerPersonId, "Borrower One", "ACTIVE", "SYN-CUS-" + runId);
        org.createCompany(conn, runId, companyId, "CR-P2-" + runId, "Sim SME Co", "ACTIVE");

        UUID opsActorId = UUID.randomUUID();
        UUID opsActor2Id = UUID.randomUUID();
        UUID approver2ActorId = UUID.randomUUID();
        UUID customerActorId = UUID.randomUUID();
        org.createActor(conn, runId, opsActorId, "oidc:p2ops:" + runId, opsPersonId, ActorKind.HUMAN, "ACTIVE");
        org.createActor(conn, runId, opsActor2Id, "oidc:p2ops2:" + runId, opsPersonId, ActorKind.HUMAN, "ACTIVE");
        org.createActor(conn, runId, approver2ActorId, "oidc:p2ap2:" + runId, approver2PersonId, ActorKind.HUMAN, "ACTIVE");
        org.createActor(conn, runId, customerActorId, "oidc:p2cust:" + runId, customerPersonId, ActorKind.HUMAN, "ACTIVE");

        ChartCatalog.seedChart(conn, runId, DAY_1.minusDays(10), systemActorId, corr);
        PeriodRecord period = PeriodService.openInitialPeriod(conn, runId, DAY_1, systemActorId, corr);

        // Approved templates for accounts and P2 products
        UUID tplAc01Conv = seedApprovedTemplate(conn, runId, "AC01", Book.CONV, "J02", true, null, DAY_1.minusDays(5), null, null, systemActorId, corr);
        UUID tplAc01Isl = seedApprovedTemplate(conn, runId, "AC01", Book.ISL, "J02", true, null, DAY_1.minusDays(5), null, null, systemActorId, corr);
        UUID tplAc03 = seedApprovedTemplate(conn, runId, "AC03", Book.CONV, "J06", true, null, DAY_1.minusDays(5), null, null, systemActorId, corr);
        UUID tplAc04 = seedApprovedTemplate(conn, runId, "AC04", Book.CONV, "J06", true, null, DAY_1.minusDays(5), null, null, systemActorId, corr);
        UUID tplCr01 = seedApprovedTemplate(conn, runId, "CR01", Book.CONV, "J07", true, null, DAY_1.minusDays(5), null, null, systemActorId, corr);
        UUID tplCr02 = seedApprovedTemplate(conn, runId, "CR02", Book.CONV, "J07", true, null, DAY_1.minusDays(5), null, null, systemActorId, corr);
        UUID tplCr03 = seedApprovedTemplate(conn, runId, "CR03", Book.CONV, "J07", true, null, DAY_1.minusDays(5), null, null, systemActorId, corr);
        UUID tplCd02 = seedApprovedTemplate(conn, runId, "CD02", Book.CONV, "J05", true, null, DAY_1.minusDays(5), null, null, systemActorId, corr);
        // IS01 restricted strictly to Branch A to exercise EG12 branch eligibility
        UUID tplIs01BranchA = seedApprovedTemplate(conn, runId, "IS01", Book.ISL, "J08", false, branchA, DAY_1.minusDays(5), null, null, systemActorId, corr);

        UUID convAccountId = seedAccount(conn, runId, branchA, Book.CONV, tplAc01Conv, "P2-CONV-001", customerPersonId, null, systemActorId, corr);
        UUID convZeroAccountId = seedAccount(conn, runId, branchA, Book.CONV, tplAc01Conv, "P2-CONV-ZERO", customerPersonId, null, systemActorId, corr);
        UUID convSavingsAccountId = seedAccount(conn, runId, branchA, Book.CONV, tplAc03, "P2-CONV-SAV", customerPersonId, null, systemActorId, corr);
        UUID convCounterpartyAccountId = seedAccount(conn, runId, branchA, Book.CONV, tplAc01Conv, "P2-CONV-CPTY", null, companyId, systemActorId, corr);
        UUID islAccountId = seedAccount(conn, runId, branchA, Book.ISL, tplAc01Isl, "P2-ISL-001", customerPersonId, null, systemActorId, corr);
        UUID islBranchBAccountId = seedAccount(conn, runId, branchB, Book.ISL, tplAc01Isl, "P2-ISL-BRB", customerPersonId, null, systemActorId, corr);

        // Seed capital (1100 -> 3010) and initial deposits in CONV and ISL
        String digest = ProductGovernance.sha256Hex("p2-seed|" + runId);
        UUID capEv = LedgerService.createEvidence(conn, runId, "OPENING_ALLOCATION", "P2-CAP", 1, digest, "SIM", systemActorId, corr);
        UUID stmtEv = LedgerService.createEvidence(conn, runId, "SETTLEMENT_STATEMENT", "P2-STMT", 1, digest, "SIM", systemActorId, corr);

        LedgerService.post(conn, new PostingRequest(
                runId, "p2:cap:conv", JournalKind.ORDINARY, "J01", period.id(), null, null,
                DAY_1, DAY_1_MORNING, "P2:CAP:CONV", "EGP", systemActorId, corr,
                List.of(
                        PostingLine.forGl("1100", Book.CONV, branchA, Side.D, 50_000_000L, LineDetailRef.evidence(stmtEv)),
                        PostingLine.forGl("3010", Book.CONV, branchA, Side.C, 50_000_000L, LineDetailRef.evidence(capEv))
                )));
        LedgerService.post(conn, new PostingRequest(
                runId, "p2:cap:isl", JournalKind.ORDINARY, "J01", period.id(), null, null,
                DAY_1, DAY_1_MORNING, "P2:CAP:ISL", "EGP", systemActorId, corr,
                List.of(
                        PostingLine.forGl("1100", Book.ISL, branchA, Side.D, 50_000_000L, LineDetailRef.evidence(stmtEv)),
                        PostingLine.forGl("3010", Book.ISL, branchA, Side.C, 50_000_000L, LineDetailRef.evidence(capEv))
                )));

        // Fund convAccount with 50,000 EGP (5,000,000), islAccount with 5,000 EGP (500,000), savings with 10,000 EGP (1,000,000)
        LedgerService.post(conn, new PostingRequest(
                runId, "p2:fund:conv", JournalKind.ORDINARY, "J04", period.id(), null, null,
                DAY_1, DAY_1_MORNING, "P2:FUND:CONV", "EGP", systemActorId, corr,
                List.of(
                        PostingLine.forGl("1100", Book.CONV, branchA, Side.D, 5_000_000L, LineDetailRef.evidence(stmtEv)),
                        PostingLine.forAccount("2010", Book.CONV, branchA, convAccountId, Side.C, 5_000_000L)
                )));
        LedgerService.post(conn, new PostingRequest(
                runId, "p2:fund:sav", JournalKind.ORDINARY, "J04", period.id(), null, null,
                DAY_1, DAY_1_MORNING, "P2:FUND:SAV", "EGP", systemActorId, corr,
                List.of(
                        PostingLine.forGl("1100", Book.CONV, branchA, Side.D, 1_000_000L, LineDetailRef.evidence(stmtEv)),
                        PostingLine.forAccount("2020", Book.CONV, branchA, convSavingsAccountId, Side.C, 1_000_000L)
                )));
        LedgerService.post(conn, new PostingRequest(
                runId, "p2:fund:isl", JournalKind.ORDINARY, "J04", period.id(), null, null,
                DAY_1, DAY_1_MORNING, "P2:FUND:ISL", "EGP", systemActorId, corr,
                List.of(
                        PostingLine.forGl("1100", Book.ISL, branchA, Side.D, 500_000L, LineDetailRef.evidence(stmtEv)),
                        PostingLine.forAccount("2010", Book.ISL, branchA, islAccountId, Side.C, 500_000L)
                )));

        Instant eff = DAY_1_MORNING.minusSeconds(3600);
        grantProductActions(conn, accessService, runId, opsPersonId, issuerPersonId, reviewerPersonId, eff, corr);
        grantProductActions(conn, accessService, runId, approver2PersonId, issuerPersonId, reviewerPersonId, eff, corr);
        // Grant insider exception approval to BOTH ops and approver2 so self-approval test isolates identity separation,
        // and grant payment transfer/reversal actions for dual-book Fixture 3 cross-book J03 testing.
        accessService.issueRoleGrant(conn, new RoleGrantSpec(
                runId, UUID.randomUUID(), opsPersonId, "CREDIT_AUTHORITY",
                ProductGovernance.ACTION_APPROVE_INSIDER_EXCEPTION, ProductGovernance.PURPOSE_CREDIT_RISK, AccessPolicy.POLICY_ORG_1,
                GrantEffect.ALLOW, ScopeKind.INSTITUTION, null, null, null,
                null, null, false, null, eff, null, issuerPersonId, reviewerPersonId, corr, null));
        accessService.issueRoleGrant(conn, new RoleGrantSpec(
                runId, UUID.randomUUID(), approver2PersonId, "CREDIT_AUTHORITY",
                ProductGovernance.ACTION_APPROVE_INSIDER_EXCEPTION, ProductGovernance.PURPOSE_CREDIT_RISK, AccessPolicy.POLICY_ORG_1,
                GrantEffect.ALLOW, ScopeKind.INSTITUTION, null, null, null,
                null, null, false, null, eff, null, issuerPersonId, reviewerPersonId, corr, null));
        accessService.issueRoleGrant(conn, new RoleGrantSpec(
                runId, UUID.randomUUID(), customerPersonId, "INDIVIDUAL_CUSTOMER",
                "SUBMIT_TRANSFER", "CUSTOMER_PAYMENTS", AccessPolicy.POLICY_ORG_1,
                GrantEffect.ALLOW, ScopeKind.ACCOUNT, null, null, convAccountId,
                50_000_000L, null, false, null, eff, null, issuerPersonId, reviewerPersonId, corr, null));
        accessService.issueRoleGrant(conn, new RoleGrantSpec(
                runId, UUID.randomUUID(), opsPersonId, "PAYMENT_OPERATOR",
                "REQUEST_REVERSAL", "PAYMENT_OPERATIONS", AccessPolicy.POLICY_ORG_1,
                GrantEffect.ALLOW, ScopeKind.INSTITUTION, null, null, null,
                null, null, false, null, eff, null, issuerPersonId, reviewerPersonId, corr, null));
        accessService.issueRoleGrant(conn, new RoleGrantSpec(
                runId, UUID.randomUUID(), approver2PersonId, "SETTLEMENT_REVIEWER",
                "APPROVE_REVERSAL", "PAYMENT_OPERATIONS", AccessPolicy.POLICY_ORG_1,
                GrantEffect.ALLOW, ScopeKind.INSTITUTION, null, null, null,
                null, null, false, null, eff, null, issuerPersonId, reviewerPersonId, corr, null));

        // Seed current credit report for customerPersonId
        ExposureControlService exp = new ExposureControlService(accessService);
        ProductContext opsCtx = new ProductContext(runId, opsActorId, corr, "ORG-1", DAY_1_MORNING);
        exp.recordCreditReport(conn, opsCtx, customerPersonId, null, "CR-REP-CUS-1", 740, DAY_1.plusDays(90), null);

        conn.commit();
        return new P2Fixture(
                runId, branchA, branchB, period.id(), systemActorId,
                issuerPersonId, reviewerPersonId, opsPersonId, opsActorId, opsActor2Id,
                approver2PersonId, approver2ActorId, customerPersonId, customerActorId, companyId,
                convAccountId, convZeroAccountId, convSavingsAccountId, convCounterpartyAccountId,
                islAccountId, islBranchBAccountId,
                tplAc01Conv, tplAc03, tplAc04, tplCr01, tplCr02, tplCr03, tplCd02, tplIs01BranchA);
    }

    public static UUID seedApprovedTemplate(
            Connection conn, UUID runId, String code, Book book, String rule,
            boolean allBranches, UUID singleBranch, LocalDate validFrom, LocalDate validTo,
            Instant reviewExpires, UUID actor, UUID corr) throws SQLException {
        return seedApprovedTemplate(
                conn, runId, code, book, rule, allBranches, singleBranch, validFrom, validTo,
                reviewExpires, true, actor, corr);
    }

    public static UUID seedApprovedTemplate(
            Connection conn, UUID runId, String code, Book book, String rule,
            boolean allBranches, UUID singleBranch, LocalDate validFrom, LocalDate validTo,
            Instant reviewExpires, boolean includeDisclosures, UUID actor, UUID corr) throws SQLException {
        UUID id = UUID.randomUUID();
        UUID r1 = UUID.randomUUID();
        UUID r2 = UUID.randomUUID();
        UUID r3 = UUID.randomUUID();
        UUID r1a = UUID.randomUUID();
        UUID r2a = UUID.randomUUID();
        UUID r3a = UUID.randomUUID();
        OrganizationService org = new OrganizationService();
        org.createPerson(conn, runId, r1, "Risk-" + code + "-" + id, "ACTIVE", "SYN-PR1-" + id);
        org.createPerson(conn, runId, r2, "Fin-" + code + "-" + id, "ACTIVE", "SYN-PR2-" + id);
        org.createPerson(conn, runId, r3, "Sharia-" + code + "-" + id, "ACTIVE", "SYN-PR3-" + id);
        org.createActor(conn, runId, r1a, "oidc:pr1:" + id, r1, ActorKind.HUMAN, "ACTIVE");
        org.createActor(conn, runId, r2a, "oidc:pr2:" + id, r2, ActorKind.HUMAN, "ACTIVE");
        org.createActor(conn, runId, r3a, "oidc:pr3:" + id, r3, ActorKind.HUMAN, "ACTIVE");

        String disclosuresJson = includeDisclosures
                ? ",\"disclosures\":{\"en\":\"Simulated ORG-1 " + code + " product terms (not real banking)\","
                        + "\"ar\":\"شروط منتج " + code + " محاكاة ORG-1 (ليست معاملات مصرفية حقيقية)\"}"
                : "";
        String termsJson = allBranches
                ? "{\"allBranchesEligible\":true,\"currency\":\"EGP\"" + disclosuresJson + "}"
                : "{\"allBranchesEligible\":false,\"eligibleBranchIds\":[\"" + singleBranch + "\"],\"currency\":\"EGP\"" + disclosuresJson + "}";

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
                VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, 'DRAFT', ?, ?)
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, id);
            ps.setString(3, code);
            ps.setInt(4, rev);
            ps.setString(5, book.name());
            ps.setString(6, termsJson);
            ps.setString(7, rule);
            ps.setDate(8, Date.valueOf(validFrom));
            ps.setDate(9, validTo == null ? null : Date.valueOf(validTo));
            ps.setObject(10, actor);
            ps.setObject(11, corr);
            ps.executeUpdate();
        }
        insertReview(conn, runId, id, "RISK", r1, r1a, null, corr);
        insertReview(conn, runId, id, "FINANCE", r2, r2a, null, corr);
        if (book == Book.ISL) {
            insertReview(conn, runId, id, "SHARIA", r3, r3a, reviewExpires, corr);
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
            Connection conn, UUID runId, UUID templateId, String fn, UUID reviewer, UUID actor, Instant expires, UUID corr)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO products.review (run, id, template, function_code, reviewer, decision, expires, actor, correlation)
                VALUES (?, ?, ?, ?, ?, 'APPROVE', ?, ?, ?)
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, UUID.randomUUID());
            ps.setObject(3, templateId);
            ps.setString(4, fn);
            ps.setObject(5, reviewer);
            ps.setTimestamp(6, expires == null ? null : Timestamp.from(expires));
            ps.setObject(7, actor);
            ps.setObject(8, corr);
            ps.executeUpdate();
        }
    }

    public static UUID seedAccount(
            Connection conn, UUID runId, UUID branchId, Book book, UUID templateId,
            String ref, UUID personId, UUID companyId, UUID actor, UUID corr) throws SQLException {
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
            ps.setDate(7, Date.valueOf(DAY_1));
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
            ps.setTimestamp(6, Timestamp.from(DAY_1_MORNING.minusSeconds(3600)));
            ps.setObject(7, actor);
            ps.setObject(8, corr);
            ps.executeUpdate();
        }
        PositionService.createPosition(conn, runId, id, book, 0L, null, actor, corr);
        return id;
    }

    private static void grantProductActions(
            Connection conn, AccessService accessService, UUID runId, UUID personId,
            UUID issuer, UUID reviewer, Instant eff, UUID corr) throws SQLException {
        String[][] pairs = {
                {ProductGovernance.ACTION_ORIGINATE_CONTRACT, ProductGovernance.PURPOSE_PRODUCT_ORIGINATION},
                {ProductGovernance.ACTION_APPROVE_CONTRACT, ProductGovernance.PURPOSE_PRODUCT_ORIGINATION},
                {ProductGovernance.ACTION_SERVICE_CONTRACT, ProductGovernance.PURPOSE_PRODUCT_SERVICING},
                {ProductGovernance.ACTION_ACQUIRE_ASSET, ProductGovernance.PURPOSE_PRODUCT_ORIGINATION},
                {ProductGovernance.ACTION_AMEND_CONTRACT, ProductGovernance.PURPOSE_PRODUCT_SERVICING},
                {ProductGovernance.ACTION_ADJUST_ALLOWANCE, ProductGovernance.PURPOSE_PRODUCT_SERVICING},
                {ProductGovernance.ACTION_APPROVE_WRITEOFF, ProductGovernance.PURPOSE_PRODUCT_SERVICING},
                {ProductGovernance.ACTION_RECORD_RECOVERY, ProductGovernance.PURPOSE_PRODUCT_SERVICING},
                {ProductGovernance.ACTION_MANAGE_EXPOSURE, ProductGovernance.PURPOSE_CREDIT_RISK}
        };
        for (String[] pair : pairs) {
            accessService.issueRoleGrant(conn, new RoleGrantSpec(
                    runId, UUID.randomUUID(), personId, "CREDIT_AUTHORITY",
                    pair[0], pair[1], AccessPolicy.POLICY_ORG_1,
                    GrantEffect.ALLOW, ScopeKind.INSTITUTION, null, null, null,
                    50_000_000L, null, false, null, eff, null, issuer, reviewer, corr, null));
        }
    }

    public static UUID insertGovernanceCase(Connection conn, UUID runId, String category, UUID subjectRef, UUID ownerActorId)
            throws SQLException {
        UUID caseId = UUID.randomUUID();
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO controls.case_record
                    (run, id, category, subject_ref, owner, purpose, status, opened, correlation)
                VALUES (?, ?, ?, ?, ?, 'CREDIT_GOVERNANCE', 'OPEN', ?, ?)
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, caseId);
            ps.setString(3, category);
            ps.setObject(4, subjectRef);
            ps.setObject(5, ownerActorId);
            ps.setTimestamp(6, Timestamp.from(DAY_1_MORNING));
            ps.setObject(7, UUID.randomUUID());
            ps.executeUpdate();
        }
        return caseId;
    }

    public static long bookGlBalance(Connection conn, UUID runId, Book book, String glCode, Side normalSide)
            throws SQLException {
        String sql = """
                SELECT COALESCE(SUM(CASE WHEN l.side = ? THEN l.amount ELSE -l.amount END), 0)
                FROM ledger.line l
                JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
                WHERE l.run = ? AND l.book = ? AND g.code = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, normalSide.name());
            ps.setObject(2, runId);
            ps.setString(3, book.name());
            ps.setString(4, glCode);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    public static long contractGlBalance(Connection conn, UUID runId, Book book, String glCode, Side normalSide, UUID contractId)
            throws SQLException {
        String sql = """
                SELECT COALESCE(SUM(CASE WHEN l.side = ? THEN l.amount ELSE -l.amount END), 0)
                FROM ledger.line l
                JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
                JOIN ledger.line_detail d ON d.run = l.run AND d.journal = l.journal AND d.seq = l.seq
                WHERE l.run = ? AND l.book = ? AND g.code = ? AND d.contract = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, normalSide.name());
            ps.setObject(2, runId);
            ps.setString(3, book.name());
            ps.setString(4, glCode);
            ps.setObject(5, contractId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }
}
