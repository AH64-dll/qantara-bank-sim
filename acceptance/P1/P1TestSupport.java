package bank.payments.rails;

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
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Isolated PostgreSQL test fixture support for P1 Operations acceptance tests.
 * Uses synthetic IDs and ORG-1 policy exclusively.
 */
public final class P1TestSupport {

    public static final LocalDate DAY_1 = LocalDate.of(2026, 5, 3); // Sunday (Cairo working day)
    public static final Instant DAY_1_MORNING = Instant.parse("2026-05-03T08:00:00Z"); // 10:00 Cairo (UTC+2/+3)
    public static final String FIXTURE_DIGEST = "b".repeat(64);

    private P1TestSupport() {}

    public static Connection openConnection() throws SQLException {
        String url = envOr("BANK_DB_URL", "jdbc:postgresql://127.0.0.1:5432/bank");
        String user = envOr("BANK_DB_USER", "bank");
        String pass = envOr("BANK_DB_PASSWORD", "bank");
        Connection conn = DriverManager.getConnection(url, user, pass);
        conn.setAutoCommit(false);
        return conn;
    }

    public static AccessService newAccessService() {
        return new AccessService(P1TestSupport::openConnection);
    }

    private static String envOr(String key, String fallback) {
        String val = System.getenv(key);
        return (val == null || val.isBlank()) ? fallback : val;
    }

    public record P1Fixture(
            UUID runId,
            UUID branchId,
            UUID periodId,
            UUID systemActorId,
            UUID issuerPersonId,
            UUID reviewerPersonId,
            UUID opsPersonId,
            UUID opsActorId,
            UUID resolverPersonId,
            UUID resolverActorId,
            UUID customerPersonId,
            UUID customerActorId,
            UUID unrelatedStaffPersonId,
            UUID unrelatedStaffActorId,
            UUID supportOfficerPersonId,
            UUID supportOfficerActorId,
            UUID convAccountId,
            UUID islAccountId,
            UUID targetConvAccountId,
            UUID vaultConvId,
            UUID atmConvId) {}

    public static P1Fixture seedBaseRun(Connection conn, AccessService accessService) throws SQLException {
        OrganizationService org = accessService.organization();
        UUID runId = UUID.randomUUID();
        UUID corr = UUID.randomUUID();
        UUID branchId = UUID.randomUUID();

        // 1. Run registry
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO integration.run (id, entity, calendar, policy, fixture_digest)
                VALUES (?, 'EG-SIM-BANK-01', 'Africa/Cairo', 'ORG-1', ?)
                """)) {
            ps.setObject(1, runId);
            ps.setString(2, FIXTURE_DIGEST);
            ps.executeUpdate();
        }

        // 2. System bootstrap actor + branch + people + actors
        UUID systemActorId = UUID.randomUUID();
        org.createActor(conn, runId, systemActorId, "system:p1:" + runId, null, ActorKind.SYSTEM, "ACTIVE");
        org.createBranch(conn, runId, branchId, "BR-P1-A", "CAIRO", null, "ACTIVE");

        UUID issuerPersonId = UUID.randomUUID();
        UUID reviewerPersonId = UUID.randomUUID();
        UUID opsPersonId = UUID.randomUUID();
        UUID resolverPersonId = UUID.randomUUID();
        UUID customerPersonId = UUID.randomUUID();
        UUID unrelatedStaffPersonId = UUID.randomUUID();
        UUID supportOfficerPersonId = UUID.randomUUID();

        org.createPerson(conn, runId, issuerPersonId, "Issuer", "ACTIVE", "SYN-ISS-" + runId);
        org.createPerson(conn, runId, reviewerPersonId, "Reviewer", "ACTIVE", "SYN-REV-" + runId);
        org.createPerson(conn, runId, opsPersonId, "Ops Officer", "ACTIVE", "SYN-OPS-" + runId);
        org.createPerson(conn, runId, resolverPersonId, "Second Reviewer", "ACTIVE", "SYN-RES-" + runId);
        org.createPerson(conn, runId, customerPersonId, "Customer One", "ACTIVE", "SYN-CUS-" + runId);
        org.createPerson(conn, runId, unrelatedStaffPersonId, "Unrelated Teller", "ACTIVE", "SYN-UNR-" + runId);
        org.createPerson(conn, runId, supportOfficerPersonId, "Support Officer", "ACTIVE", "SYN-SUP-" + runId);

        UUID opsActorId = UUID.randomUUID();
        UUID resolverActorId = UUID.randomUUID();
        UUID customerActorId = UUID.randomUUID();
        UUID unrelatedStaffActorId = UUID.randomUUID();
        UUID supportOfficerActorId = UUID.randomUUID();

        org.createActor(conn, runId, opsActorId, "oidc:ops:" + runId, opsPersonId, ActorKind.HUMAN, "ACTIVE");
        org.createActor(conn, runId, resolverActorId, "oidc:res:" + runId, resolverPersonId, ActorKind.HUMAN, "ACTIVE");
        org.createActor(conn, runId, customerActorId, "oidc:cus:" + runId, customerPersonId, ActorKind.HUMAN, "ACTIVE");
        org.createActor(conn, runId, unrelatedStaffActorId, "oidc:unr:" + runId, unrelatedStaffPersonId, ActorKind.HUMAN, "ACTIVE");
        org.createActor(conn, runId, supportOfficerActorId, "oidc:sup:" + runId, supportOfficerPersonId, ActorKind.HUMAN, "ACTIVE");

        // 3. Chart + open period
        ChartCatalog.seedChart(conn, runId, DAY_1.minusDays(10), systemActorId, corr);
        PeriodRecord period = PeriodService.openInitialPeriod(conn, runId, DAY_1, systemActorId, corr);

        // 4. Templates + accounts (CONV + ISL + second CONV target)
        UUID tplConvId = seedApprovedTemplate(conn, runId, "AC01", Book.CONV, systemActorId, corr);
        UUID tplIslId = seedApprovedTemplate(conn, runId, "AC01", Book.ISL, systemActorId, corr);

        UUID convAccountId = seedAccount(conn, runId, branchId, Book.CONV, tplConvId, "EG-CONV-001", customerPersonId, systemActorId, corr);
        UUID islAccountId = seedAccount(conn, runId, branchId, Book.ISL, tplIslId, "EG-ISL-001", customerPersonId, systemActorId, corr);
        UUID targetConvAccountId = seedAccount(conn, runId, branchId, Book.CONV, tplConvId, "EG-CONV-002", customerPersonId, systemActorId, corr);

        // 5. Vault + ATM cash units (CONV)
        UUID vaultConvId = seedCashUnit(conn, runId, branchId, "VAULT", "VLT-A", Book.CONV, systemActorId, corr);
        UUID atmConvId = seedCashUnit(conn, runId, branchId, "ATM", "ATM-A1", Book.CONV, systemActorId, corr);

        // 6. Seed institutional J01 capital (1100 -> 3010) and fund accounts + vault cleanly through LedgerService
        seedCapitalAndBalances(conn, runId, branchId, period.id(), convAccountId, islAccountId, vaultConvId, systemActorId, corr);

        // 7. Issue scoped ORG-1 grants for opsActor, resolverActor, customerActor, unrelatedStaff, supportOfficer
        Instant eff = DAY_1_MORNING.minusSeconds(3600);
        grantOpsAll(conn, accessService, runId, opsPersonId, issuerPersonId, reviewerPersonId, eff, corr);
        grantOpsAll(conn, accessService, runId, resolverPersonId, issuerPersonId, reviewerPersonId, eff, corr);

        // Customer grants for viewing own account and submitting scheduled payments
        issueGrant(conn, accessService, runId, customerPersonId, "INDIVIDUAL_CUSTOMER",
                RailsAuthorization.ACTION_VIEW_ACCOUNT, RailsAuthorization.PURPOSE_ACCOUNT_READ,
                ScopeKind.ACCOUNT, null, null, convAccountId, null, eff, issuerPersonId, reviewerPersonId, corr);

        // Unrelated staff has teller grant on branch (no CASE access)
        issueGrant(conn, accessService, runId, unrelatedStaffPersonId, "TELLER",
                RailsAuthorization.ACTION_VIEW_ACCOUNT, RailsAuthorization.PURPOSE_ACCOUNT_READ,
                ScopeKind.BRANCH, branchId, null, null, null, eff, issuerPersonId, reviewerPersonId, corr);

        // Support officer role (explicitly prohibited from AML_INVESTIGATION by AccessPolicy)
        issueGrant(conn, accessService, runId, supportOfficerPersonId, "SUPPORT_OFFICER",
                "VIEW_CASE", "CUSTOMER_DISPUTE",
                ScopeKind.INSTITUTION, null, null, null, null, eff, issuerPersonId, reviewerPersonId, corr);

        conn.commit();
        return new P1Fixture(
                runId, branchId, period.id(), systemActorId,
                issuerPersonId, reviewerPersonId,
                opsPersonId, opsActorId,
                resolverPersonId, resolverActorId,
                customerPersonId, customerActorId,
                unrelatedStaffPersonId, unrelatedStaffActorId,
                supportOfficerPersonId, supportOfficerActorId,
                convAccountId, islAccountId, targetConvAccountId,
                vaultConvId, atmConvId);
    }

    private static void grantOpsAll(
            Connection conn, AccessService accessService, UUID runId, UUID personId,
            UUID issuer, UUID reviewer, Instant eff, UUID corr) throws SQLException {
        String[][] actionPurposes = {
                {RailsAuthorization.ACTION_ISSUE_CARD, RailsAuthorization.PURPOSE_CARD_OPS},
                {RailsAuthorization.ACTION_MANAGE_CARD, RailsAuthorization.PURPOSE_CARD_OPS},
                {RailsAuthorization.ACTION_AUTHORIZE_CARD, RailsAuthorization.PURPOSE_CARD_OPS},
                {RailsAuthorization.ACTION_CAPTURE_CARD, RailsAuthorization.PURPOSE_CARD_OPS},
                {RailsAuthorization.ACTION_RELEASE_CARD, RailsAuthorization.PURPOSE_CARD_OPS},
                {RailsAuthorization.ACTION_SETTLE_CARD, RailsAuthorization.PURPOSE_CARD_OPS},
                {RailsAuthorization.ACTION_REVERSE_CARD, RailsAuthorization.PURPOSE_CARD_OPS},
                {RailsAuthorization.ACTION_REFUND_CARD, RailsAuthorization.PURPOSE_CARD_OPS},
                {RailsAuthorization.ACTION_LOAD_ATM, RailsAuthorization.PURPOSE_ATM_CASH},
                {RailsAuthorization.ACTION_VIEW_ACCOUNT, RailsAuthorization.PURPOSE_ACCOUNT_READ},
                {RailsAuthorization.ACTION_RESERVE_ATM, RailsAuthorization.PURPOSE_ATM_CASH},
                {RailsAuthorization.ACTION_DISPENSE_ATM, RailsAuthorization.PURPOSE_ATM_CASH},
                {RailsAuthorization.ACTION_RESOLVE_ATM, RailsAuthorization.PURPOSE_ATM_CASH},
                {RailsAuthorization.ACTION_CONFIGURE_RAIL, RailsAuthorization.PURPOSE_PAYMENT_OPS},
                {RailsAuthorization.ACTION_SUBMIT_EXTERNAL, RailsAuthorization.PURPOSE_PAYMENT_OPS},
                {RailsAuthorization.ACTION_SETTLE_PEER, RailsAuthorization.PURPOSE_PAYMENT_OPS},
                {RailsAuthorization.ACTION_ACCEPT_INCOMING, RailsAuthorization.PURPOSE_PAYMENT_OPS},
                {RailsAuthorization.ACTION_REJECT_INCOMING, RailsAuthorization.PURPOSE_PAYMENT_OPS},
                {RailsAuthorization.ACTION_SUBMIT_RETURN, RailsAuthorization.PURPOSE_PAYMENT_OPS},
                {RailsAuthorization.ACTION_RECONCILE_PEER, RailsAuthorization.PURPOSE_PAYMENT_OPS},
                {RailsAuthorization.ACTION_CREATE_SCHEDULE, RailsAuthorization.PURPOSE_CUSTOMER_PAYMENTS},
                {RailsAuthorization.ACTION_EXECUTE_SCHEDULE, RailsAuthorization.PURPOSE_PAYMENT_OPS},
                {RailsAuthorization.ACTION_CANCEL_SCHEDULE, RailsAuthorization.PURPOSE_CUSTOMER_PAYMENTS},
                {"OPEN_COMPLAINT", "CUSTOMER_DISPUTE"},
                {"APPROVE_DISPUTE_REFUND", "PAYMENT_OPERATIONS"}
        };
        for (String[] pair : actionPurposes) {
            issueGrant(conn, accessService, runId, personId, "PAYMENT_OPERATOR",
                    pair[0], pair[1], ScopeKind.INSTITUTION, null, null, null, 10_000_000L,
                    eff, issuer, reviewer, corr);
        }
    }

    public static UUID issueGrant(
            Connection conn, AccessService accessService, UUID runId, UUID personId,
            String role, String action, String purpose, ScopeKind scopeKind,
            UUID branchId, bank.access.Book book, UUID objectRef, Long ceiling,
            Instant effective, UUID issuer, UUID reviewer, UUID corr) throws SQLException {
        UUID id = UUID.randomUUID();
        accessService.issueRoleGrant(conn, new RoleGrantSpec(
                runId, id, personId, role, action, purpose, AccessPolicy.POLICY_ORG_1,
                GrantEffect.ALLOW, scopeKind, branchId, book, objectRef, ceiling, null,
                false, null, effective, null, issuer, reviewer, corr, null));
        return id;
    }

    private static UUID seedApprovedTemplate(
            Connection conn, UUID runId, String code, Book book, UUID actor, UUID corr) throws SQLException {
        UUID id = UUID.randomUUID();
        UUID reviewer1 = UUID.randomUUID();
        UUID reviewer2 = UUID.randomUUID();
        UUID reviewer3 = UUID.randomUUID();
        UUID reviewer1Actor = UUID.randomUUID();
        UUID reviewer2Actor = UUID.randomUUID();
        UUID reviewer3Actor = UUID.randomUUID();
        OrganizationService org = new OrganizationService();
        org.createPerson(conn, runId, reviewer1, "RiskRev-" + book, "ACTIVE", "SYN-R1-" + id);
        org.createPerson(conn, runId, reviewer2, "FinRev-" + book, "ACTIVE", "SYN-R2-" + id);
        org.createPerson(conn, runId, reviewer3, "ShariaRev-" + book, "ACTIVE", "SYN-R3-" + id);
        org.createActor(conn, runId, reviewer1Actor, "oidc:r1:" + id, reviewer1, ActorKind.HUMAN, "ACTIVE");
        org.createActor(conn, runId, reviewer2Actor, "oidc:r2:" + id, reviewer2, ActorKind.HUMAN, "ACTIVE");
        org.createActor(conn, runId, reviewer3Actor, "oidc:r3:" + id, reviewer3, ActorKind.HUMAN, "ACTIVE");

        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO products.template_version
                    (run, id, code, revision, book, terms, rule, valid_from, status, actor, correlation)
                VALUES (?, ?, ?, 1, ?, '{}'::jsonb, 'J02', ?, 'DRAFT', ?, ?)
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, id);
            ps.setString(3, code);
            ps.setString(4, book.name());
            ps.setDate(5, Date.valueOf(DAY_1.minusDays(5)));
            ps.setObject(6, actor);
            ps.setObject(7, corr);
            ps.executeUpdate();
        }
        insertReview(conn, runId, id, "RISK", reviewer1, reviewer1Actor, corr);
        insertReview(conn, runId, id, "FINANCE", reviewer2, reviewer2Actor, corr);
        if (book == Book.ISL) {
            insertReview(conn, runId, id, "SHARIA", reviewer3, reviewer3Actor, corr);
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
                INSERT INTO products.review
                    (run, id, template, function_code, reviewer, decision, actor, correlation)
                VALUES (?, ?, ?, ?, ?, 'APPROVE', ?, ?)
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

    private static UUID seedAccount(
            Connection conn, UUID runId, UUID branchId, Book book, UUID templateId,
            String ref, UUID ownerPersonId, UUID actor, UUID corr) throws SQLException {
        UUID accountId = UUID.randomUUID();
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO accounts.account
                    (run, id, reference, branch, book, currency, template, status, opened, actor, correlation)
                VALUES (?, ?, ?, ?, ?, 'EGP', ?, 'ACTIVE', ?, ?, ?)
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, accountId);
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
                    (run, id, account, person, capacity, effective, actor, correlation)
                VALUES (?, ?, ?, ?, 'OWNER', ?, ?, ?)
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, UUID.randomUUID());
            ps.setObject(3, accountId);
            ps.setObject(4, ownerPersonId);
            ps.setTimestamp(5, java.sql.Timestamp.from(DAY_1_MORNING.minusSeconds(3600)));
            ps.setObject(6, actor);
            ps.setObject(7, corr);
            ps.executeUpdate();
        }
        PositionService.createPosition(conn, runId, accountId, book, 0L, null, actor, corr);
        return accountId;
    }

    private static UUID seedCashUnit(
            Connection conn, UUID runId, UUID branchId, String kind, String code, Book book, UUID actor, UUID corr)
            throws SQLException {
        UUID id = UUID.randomUUID();
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO payments.cash_unit
                    (run, id, branch, kind, code, book, state, balance, actor, correlation)
                VALUES (?, ?, ?, ?, ?, ?, 'OPEN', 0, ?, ?)
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, id);
            ps.setObject(3, branchId);
            ps.setString(4, kind);
            ps.setString(5, code);
            ps.setString(6, book.name());
            ps.setObject(7, actor);
            ps.setObject(8, corr);
            ps.executeUpdate();
        }
        return id;
    }

    private static void seedCapitalAndBalances(
            Connection conn, UUID runId, UUID branchId, UUID periodId,
            UUID convAccountId, UUID islAccountId, UUID vaultConvId, UUID actor, UUID corr) throws SQLException {
        String digest = RailsAuthorization.sha256Hex("p1-seed|" + runId);
        UUID capEv = LedgerService.createEvidence(conn, runId, "OPENING_ALLOCATION", "P1-CAP", 1, digest, "SIM", actor, corr);
        UUID stmtEv = LedgerService.createEvidence(conn, runId, "SETTLEMENT_STATEMENT", "P1-STMT", 1, digest, "SIM", actor, corr);

        // Capital 10,000 EGP (1,000,000 piastres) in CONV and ISL -> GL 1100 / 3010
        LedgerService.post(conn, new PostingRequest(
                runId, "p1:seed:cap-conv", JournalKind.ORDINARY, "J01", periodId, null, null,
                DAY_1, DAY_1_MORNING, "P1:CAP:CONV", "EGP", actor, corr,
                List.of(
                        PostingLine.forGl("1100", Book.CONV, branchId, Side.D, 1_000_000L, LineDetailRef.evidence(stmtEv)),
                        PostingLine.forGl("3010", Book.CONV, branchId, Side.C, 1_000_000L, LineDetailRef.evidence(capEv))
                )));
        LedgerService.post(conn, new PostingRequest(
                runId, "p1:seed:cap-isl", JournalKind.ORDINARY, "J01", periodId, null, null,
                DAY_1, DAY_1_MORNING, "P1:CAP:ISL", "EGP", actor, corr,
                List.of(
                        PostingLine.forGl("1100", Book.ISL, branchId, Side.D, 1_000_000L, LineDetailRef.evidence(stmtEv)),
                        PostingLine.forGl("3010", Book.ISL, branchId, Side.C, 1_000_000L, LineDetailRef.evidence(capEv))
                )));

        // Fund vault 2,000 EGP (200,000 piastres): J01 1010 -> 1100
        LedgerService.post(conn, new PostingRequest(
                runId, "p1:seed:vault-conv", JournalKind.ORDINARY, "J01", periodId, null, null,
                DAY_1, DAY_1_MORNING, "P1:VAULT:CONV", "EGP", actor, corr,
                List.of(
                        PostingLine.forCashUnit("1010", Book.CONV, branchId, vaultConvId, Side.D, 200_000L),
                        PostingLine.forGl("1100", Book.CONV, branchId, Side.C, 200_000L, LineDetailRef.evidence(stmtEv))
                )));
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE payments.cash_unit SET balance = 200000 WHERE run = ? AND id = ?
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, vaultConvId);
            ps.executeUpdate();
        }

        // Fund convAccount and islAccount with 1,000 EGP (100,000 piastres) each via 1100 -> 2010
        LedgerService.post(conn, new PostingRequest(
                runId, "p1:seed:acct-conv", JournalKind.ORDINARY, "J04", periodId, null, null,
                DAY_1, DAY_1_MORNING, "P1:FUND:CONV", "EGP", actor, corr,
                List.of(
                        PostingLine.forGl("1100", Book.CONV, branchId, Side.D, 100_000L, LineDetailRef.evidence(stmtEv)),
                        PostingLine.forAccount("2010", Book.CONV, branchId, convAccountId, Side.C, 100_000L)
                )));
        LedgerService.post(conn, new PostingRequest(
                runId, "p1:seed:acct-isl", JournalKind.ORDINARY, "J04", periodId, null, null,
                DAY_1, DAY_1_MORNING, "P1:FUND:ISL", "EGP", actor, corr,
                List.of(
                        PostingLine.forGl("1100", Book.ISL, branchId, Side.D, 100_000L, LineDetailRef.evidence(stmtEv)),
                        PostingLine.forAccount("2010", Book.ISL, branchId, islAccountId, Side.C, 100_000L)
                )));
    }
}
