package bank.bootstrap;

import bank.access.*;
import bank.accounting.*;
import bank.accounting.Book;
import bank.accounts.*;
import bank.payments.day.PaymentContext;
import bank.payments.day.PaymentModels.*;
import bank.payments.day.PaymentService;
import bank.payments.rails.AtmService;
import bank.payments.rails.CardService;
import bank.payments.rails.PeerRailService;
import bank.payments.rails.RailsModels.*;
import bank.products.common.ExposureControlService;
import bank.products.common.ProductGovernance;
import bank.products.common.ProductModels.ProductContext;
import bank.risk.RiskAndGovernanceService;
import bank.risk.RiskModels.*;
import bank.treasury.TreasuryModels.*;
import bank.treasury.TreasuryService;
import bank.reporting.FinancialReportingService;
import bank.reporting.QuarterAndYearCloseService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * Provisions a full isolated institutional simulation run (Milestone I2) under ORG-1 and EGP-1:
 * - 5,000,000,000 EGP (500,000,000,000 piastres) synthetic paid-in capital contributed ONCE (EG02).
 * - Dual books (CONV 3.5B EGP + ISL 1.5B EGP), three branches (CAI-01, ALX-01, GIZ-01).
 * - Vaults, branch tills, and ATM-B funded from settlement assets without duplicating capital.
 * - Four ORG-1 board committees (Audit >= 3 NEDs <= 3y terms), two distinct non-conflicted external
 *   auditors, registered bank shareholder for EG05 conflict rejection, and board risk limits.
 * - Approved CONV/ISL product templates, credit reports, employer/household/merchant/closed accounts,
 *   debit card, eligible treasury collateral, and restricted AML fixture.
 */
public final class InstitutionalSeeder {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final LocalDate START_DATE = LocalDate.of(2026, 1, 1);
    private static final Instant SEED_INSTANT = Instant.parse("2026-01-01T05:00:00Z");
    private static final Instant START_CLOCK = Instant.parse("2026-01-01T08:00:00Z");

    public static final long CONV_CAPITAL_PIASTRES = 350_000_000_000L; // 3.5B EGP
    public static final long ISL_CAPITAL_PIASTRES = 150_000_000_000L;  // 1.5B EGP

    private InstitutionalSeeder() {}

    public static void main(String[] args) throws Exception {
        if (args.length < 3 || !"seed".equals(args[0])) {
            System.err.println("Usage: InstitutionalSeeder seed <subjects.json> <out.json> [convCapitalPiastres] [islCapitalPiastres]");
            System.exit(2);
        }
        long convCap = args.length >= 4 ? Long.parseLong(args[3]) : CONV_CAPITAL_PIASTRES;
        long islCap = args.length >= 5 ? Long.parseLong(args[4]) : ISL_CAPITAL_PIASTRES;

        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setURL(requireEnv("BANK_DB_URL"));
        ds.setUser(requireEnv("BANK_DB_USER"));
        ds.setPassword(requireEnv("BANK_DB_PASSWORD"));
        seedRun(ds, Path.of(args[1]), Path.of(args[2]), convCap, islCap);
    }

    public static void seedRun(
            PGSimpleDataSource ds,
            Path subjectsPath,
            Path outPath,
            long convCapPiastres,
            long islCapPiastres) throws Exception {
        JsonNode subjects = MAPPER.readTree(subjectsPath.toFile());
        String openingSha = sha256Hex(("i2-institutional-opening:" + convCapPiastres + ":" + islCapPiastres)
                .getBytes(StandardCharsets.UTF_8));

        AccessService access = new AccessService(ds::getConnection);
        OrganizationService org = access.organization();
        UUID runId = UUID.randomUUID();
        UUID corr = UUID.randomUUID();
        Instant eff = SEED_INSTANT.minusSeconds(3600);

        UUID bankCompanyId = UUID.randomUUID();
        UUID branchA, branchB, branchC, periodId;
        UUID issuerPerson, grantReviewer;
        UUID vaultAConvId, vaultBConvId, vaultAIslId, tillAId, tillBId, atmBId;
        UUID corpAcctId, hh01ConvAcctId, hh01IslAcctId, hh01SavAcctId, hh02ConvAcctId, merchConvAcctId, closedAcctId;
        UUID tplAc01Conv, tplAc01Isl, tplAc02Conv, tplAc03Conv, tplCr01Conv, tplCr03Conv, tplIs01Isl;
        UUID employerCoId, hh01PartyId, hh02PartyId, merchPartyId;
        UUID auditCommitteeId, boardMeetingId;
        UUID convCollatId, islCollatId, hh01CardId, amlCaseId;

        UUID tellerAActor, tellerBActor, branchMgrBActor, staffOpsActor, corpPrepActor, corpSignActor;
        UUID hh01Actor, hh02Actor, merch01Actor, tdActor, trActor, raActor, horActor, compActor;
        UUID amlActor, privActor, finMakerActor, finCtrlActor, intAudActor, ea1Actor, ea2Actor;
        UUID sh1Actor, ceoActor, supActor, simCtrlActor, techOpsActor, ned1Actor;
        UUID tdPerson, trPerson, finMakerPerson, finCtrlPerson, supPerson, horPerson, ea1Person, ea2Person, sh1Person;
        UUID systemActorId;

        try (Connection conn = ds.getConnection()) {
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO integration.run (id, entity, calendar, policy, fixture_digest)
                    VALUES (?, 'QANTARA-EGBANK-SIM', 'Africa/Cairo', 'ORG-1', ?)
                    """)) {
                ps.setObject(1, runId);
                ps.setString(2, openingSha);
                ps.executeUpdate();
                conn.commit();
            } catch (Exception ex) {
                conn.rollback();
                throw ex;
            }
        }

        try (Connection conn = ds.getConnection()) {
            conn.setAutoCommit(false);
            try {
                systemActorId = UUID.randomUUID();
                org.createActor(conn, runId, systemActorId, "system:i2:" + runId, null, ActorKind.SYSTEM, "ACTIVE");
                org.createCompany(conn, runId, bankCompanyId, "CR-QANTARA-" + runId, "Qantara National Bank SAE (Sim)", "ACTIVE");

                branchA = org.createBranch(conn, runId, UUID.randomUUID(), "CAI-01", "CAIRO", null, "ACTIVE");
                branchB = org.createBranch(conn, runId, UUID.randomUUID(), "ALX-01", "ALEX", null, "ACTIVE");
                branchC = org.createBranch(conn, runId, UUID.randomUUID(), "GIZ-01", "GIZA", null, "ACTIVE");

                // Grant authorities
                issuerPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Grant Issuer", "ACTIVE", "SYN-ISS-" + runId);
                grantReviewer = org.createPerson(conn, runId, UUID.randomUUID(), "Grant Reviewer", "ACTIVE", "SYN-REV-" + runId);
                UUID prodMgrPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Product Mgr", "ACTIVE", "SYN-PM-" + runId);
                UUID prodMgrActor = org.createActor(conn, runId, UUID.randomUUID(), "sys-pm-" + runId, prodMgrPerson, ActorKind.HUMAN, "ACTIVE");
                UUID verifierPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Identity Verifier", "ACTIVE", "SYN-IDV-" + runId);
                UUID verifierActor = org.createActor(conn, runId, UUID.randomUUID(), "sys-idv-" + runId, verifierPerson, ActorKind.HUMAN, "ACTIVE");
                UUID sysFinPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Template Finance", "ACTIVE", "SYN-TFIN-" + runId);
                UUID sysFinActor = org.createActor(conn, runId, UUID.randomUUID(), "sys-tfin-" + runId, sysFinPerson, ActorKind.HUMAN, "ACTIVE");

                // 26 Institutional Keycloak-backed personas + 3 NEDs
                UUID tellerAPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Tariq Nabil (Teller A)", "ACTIVE", "SYN-TA-" + runId);
                UUID tellerBPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Salma Adel (Teller B)", "ACTIVE", "SYN-TB-" + runId);
                UUID branchMgrBPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Omnia Fouad (Branch Mgr B)", "ACTIVE", "SYN-BMB-" + runId);
                UUID staffOpsPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Youssef Zaki (Staff Ops)", "ACTIVE", "SYN-OPS-" + runId);
                UUID corpPrepPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Mona Sherif (Corp Preparer)", "ACTIVE", "SYN-CP-" + runId);
                UUID corpSignPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Hossam El-Din (Corp Signatory)", "ACTIVE", "SYN-CS-" + runId);
                UUID hh01Person = org.createPerson(conn, runId, UUID.randomUUID(), "Karim Mahmoud (Household 01)", "ACTIVE", "SYN-HH1-" + runId);
                UUID hh02Person = org.createPerson(conn, runId, UUID.randomUUID(), "Nadia Farouk (Household 02)", "ACTIVE", "SYN-HH2-" + runId);
                UUID merchPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Adel Mansour (Merchant 01)", "ACTIVE", "SYN-MRC-" + runId);
                tdPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Hani Khalil (Treasury Dealer)", "ACTIVE", "SYN-TD-" + runId);
                trPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Rania Saad (Treasury Reviewer)", "ACTIVE", "SYN-TR-" + runId);
                UUID raPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Tamer Fathi (Risk Analyst)", "ACTIVE", "SYN-RA-" + runId);
                horPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Laila Mourad (Head of Risk)", "ACTIVE", "SYN-HOR-" + runId);
                UUID compPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Dina Kamal (Compliance Officer)", "ACTIVE", "SYN-CMP-" + runId);
                UUID amlPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Khaled Mansour (AML Officer)", "ACTIVE", "SYN-AML-" + runId);
                UUID privPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Mariam Youssef (Privacy Reviewer)", "ACTIVE", "SYN-PRV-" + runId);
                finMakerPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Samir Lotfy (Finance Maker)", "ACTIVE", "SYN-FM-" + runId);
                finCtrlPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Heba Wahba (Finance Controller)", "ACTIVE", "SYN-FC-" + runId);
                UUID intAudPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Sherif Aziz (Internal Auditor)", "ACTIVE", "SYN-IA-" + runId);
                ea1Person = org.createPerson(conn, runId, UUID.randomUUID(), "Dr. Amr Ezzat (External Auditor 1)", "ACTIVE", "SYN-EA1-" + runId);
                ea2Person = org.createPerson(conn, runId, UUID.randomUUID(), "Dr. Nour Sabry (External Auditor 2)", "ACTIVE", "SYN-EA2-" + runId);
                sh1Person = org.createPerson(conn, runId, UUID.randomUUID(), "Fawzy Barsoum (Shareholder 1)", "ACTIVE", "SYN-SH1-" + runId);
                UUID ceoPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Maged El-Masry (CEO Executive)", "ACTIVE", "SYN-CEO-" + runId);
                supPerson = org.createPerson(conn, runId, UUID.randomUUID(), "CBE Sim Supervisor", "ACTIVE", "SYN-SUP-" + runId);
                UUID simCtrlPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Ziad Tarek (Sim Controller)", "ACTIVE", "SYN-SIM-" + runId);
                UUID techOpsPerson = org.createPerson(conn, runId, UUID.randomUUID(), "Ramy Hassan (Tech Ops)", "ACTIVE", "SYN-TECH-" + runId);
                UUID ned1Person = org.createPerson(conn, runId, UUID.randomUUID(), "NED Chair One", "ACTIVE", "SYN-NED1-" + runId);
                UUID ned2Person = org.createPerson(conn, runId, UUID.randomUUID(), "NED Member Two", "ACTIVE", "SYN-NED2-" + runId);
                UUID ned3Person = org.createPerson(conn, runId, UUID.randomUUID(), "NED Member Three", "ACTIVE", "SYN-NED3-" + runId);

                tellerAActor = org.createActor(conn, runId, UUID.randomUUID(), reqSub(subjects, "tellerA"), tellerAPerson, ActorKind.HUMAN, "ACTIVE");
                tellerBActor = org.createActor(conn, runId, UUID.randomUUID(), reqSub(subjects, "tellerB"), tellerBPerson, ActorKind.HUMAN, "ACTIVE");
                branchMgrBActor = org.createActor(conn, runId, UUID.randomUUID(), reqSub(subjects, "branchMgrB"), branchMgrBPerson, ActorKind.HUMAN, "ACTIVE");
                staffOpsActor = org.createActor(conn, runId, UUID.randomUUID(), reqSub(subjects, "staffOps"), staffOpsPerson, ActorKind.HUMAN, "ACTIVE");
                corpPrepActor = org.createActor(conn, runId, UUID.randomUUID(), reqSub(subjects, "corpPrep"), corpPrepPerson, ActorKind.HUMAN, "ACTIVE");
                corpSignActor = org.createActor(conn, runId, UUID.randomUUID(), reqSub(subjects, "corpSign"), corpSignPerson, ActorKind.HUMAN, "ACTIVE");
                hh01Actor = org.createActor(conn, runId, UUID.randomUUID(), reqSub(subjects, "hh01"), hh01Person, ActorKind.HUMAN, "ACTIVE");
                hh02Actor = org.createActor(conn, runId, UUID.randomUUID(), reqSub(subjects, "hh02"), hh02Person, ActorKind.HUMAN, "ACTIVE");
                merch01Actor = org.createActor(conn, runId, UUID.randomUUID(), reqSub(subjects, "merch01"), merchPerson, ActorKind.HUMAN, "ACTIVE");
                tdActor = org.createActor(conn, runId, UUID.randomUUID(), reqSub(subjects, "treasuryDealer"), tdPerson, ActorKind.HUMAN, "ACTIVE");
                trActor = org.createActor(conn, runId, UUID.randomUUID(), reqSub(subjects, "treasuryReviewer"), trPerson, ActorKind.HUMAN, "ACTIVE");
                raActor = org.createActor(conn, runId, UUID.randomUUID(), reqSub(subjects, "riskAnalyst"), raPerson, ActorKind.HUMAN, "ACTIVE");
                horActor = org.createActor(conn, runId, UUID.randomUUID(), reqSub(subjects, "headOfRisk"), horPerson, ActorKind.HUMAN, "ACTIVE");
                compActor = org.createActor(conn, runId, UUID.randomUUID(), reqSub(subjects, "complianceOfficer"), compPerson, ActorKind.HUMAN, "ACTIVE");
                amlActor = org.createActor(conn, runId, UUID.randomUUID(), reqSub(subjects, "amlOfficer"), amlPerson, ActorKind.HUMAN, "ACTIVE");
                privActor = org.createActor(conn, runId, UUID.randomUUID(), reqSub(subjects, "privacyOfficer"), privPerson, ActorKind.HUMAN, "ACTIVE");
                finMakerActor = org.createActor(conn, runId, UUID.randomUUID(), reqSub(subjects, "financeMaker"), finMakerPerson, ActorKind.HUMAN, "ACTIVE");
                finCtrlActor = org.createActor(conn, runId, UUID.randomUUID(), reqSub(subjects, "financeController"), finCtrlPerson, ActorKind.HUMAN, "ACTIVE");
                intAudActor = org.createActor(conn, runId, UUID.randomUUID(), reqSub(subjects, "internalAuditor"), intAudPerson, ActorKind.HUMAN, "ACTIVE");
                ea1Actor = org.createActor(conn, runId, UUID.randomUUID(), reqSub(subjects, "extAud1"), ea1Person, ActorKind.HUMAN, "ACTIVE");
                ea2Actor = org.createActor(conn, runId, UUID.randomUUID(), reqSub(subjects, "extAud2"), ea2Person, ActorKind.HUMAN, "ACTIVE");
                sh1Actor = org.createActor(conn, runId, UUID.randomUUID(), reqSub(subjects, "shareholder1"), sh1Person, ActorKind.HUMAN, "ACTIVE");
                ceoActor = org.createActor(conn, runId, UUID.randomUUID(), reqSub(subjects, "ceoExec"), ceoPerson, ActorKind.HUMAN, "ACTIVE");
                supActor = org.createActor(conn, runId, UUID.randomUUID(), reqSub(subjects, "supervisor"), supPerson, ActorKind.HUMAN, "ACTIVE");
                simCtrlActor = org.createActor(conn, runId, UUID.randomUUID(), reqSub(subjects, "simController"), simCtrlPerson, ActorKind.HUMAN, "ACTIVE");
                techOpsActor = org.createActor(conn, runId, UUID.randomUUID(), reqSub(subjects, "techOps"), techOpsPerson, ActorKind.HUMAN, "ACTIVE");
                String ned1Sub = subjects.has("nedChair") ? reqSub(subjects, "nedChair") : "ned1:" + runId;
                ned1Actor = org.createActor(conn, runId, UUID.randomUUID(), ned1Sub, ned1Person, ActorKind.HUMAN, "ACTIVE");

                // Chart + Initial Period + Clock
                ChartCatalog.seedChart(conn, runId, START_DATE.minusDays(10), systemActorId, corr);
                PeriodRecord period = PeriodService.openInitialPeriod(conn, runId, START_DATE, systemActorId, corr);
                periodId = period.id();
                ClockService.initialize(conn, runId, START_CLOCK, START_DATE);

                // Register bank shareholder (10%) for EG05 conflict rejection tests
                org.recordPersonOwnership(conn, runId, UUID.randomUUID(), bankCompanyId, sh1Person,
                        new BigDecimal("0.10"), START_DATE.minusDays(30), null);

                // Product templates across CONV and ISL
                tplAc01Conv = seedApprovedTemplate(conn, runId, "AC01", Book.CONV, "J02", START_DATE.minusDays(5), systemActorId, corr);
                tplAc01Isl = seedApprovedTemplate(conn, runId, "AC01", Book.ISL, "J02", START_DATE.minusDays(5), systemActorId, corr);
                tplAc02Conv = seedApprovedTemplate(conn, runId, "AC02", Book.CONV, "J02", START_DATE.minusDays(5), systemActorId, corr);
                tplAc03Conv = seedApprovedTemplate(conn, runId, "AC03", Book.CONV, "J06", START_DATE.minusDays(5), systemActorId, corr);
                tplCr01Conv = seedApprovedTemplate(conn, runId, "CR01", Book.CONV, "J07", START_DATE.minusDays(5), systemActorId, corr);
                tplCr03Conv = seedApprovedTemplate(conn, runId, "CR03", Book.CONV, "J07", START_DATE.minusDays(5), systemActorId, corr);
                tplIs01Isl = seedApprovedTemplate(conn, runId, "IS01", Book.ISL, "J08", START_DATE.minusDays(5), systemActorId, corr);

                // Parties and accounts
                employerCoId = UUID.randomUUID();
                org.createCompany(conn, runId, employerCoId, "CR-NILE-TEX-" + runId, "Nile Textile Manufacturing SAE", "ACTIVE");
                org.recordPersonOwnership(conn, runId, UUID.randomUUID(), employerCoId, corpSignPerson,
                        BigDecimal.ONE, START_DATE.minusDays(10), null);
                hh01PartyId = hh01Person;
                hh02PartyId = hh02Person;
                merchPartyId = merchPerson;

                corpAcctId = seedAccount(conn, runId, branchA, Book.CONV, tplAc02Conv, "corp-01-conv", null, employerCoId, "ACTIVE", null, systemActorId, corr);
                hh01ConvAcctId = seedAccount(conn, runId, branchA, Book.CONV, tplAc01Conv, "hh-01-conv", hh01PartyId, null, "ACTIVE", null, systemActorId, corr);
                hh01IslAcctId = seedAccount(conn, runId, branchA, Book.ISL, tplAc01Isl, "hh-01-isl", hh01PartyId, null, "ACTIVE", null, systemActorId, corr);
                hh01SavAcctId = seedAccount(conn, runId, branchA, Book.CONV, tplAc03Conv, "hh-01-sav", hh01PartyId, null, "ACTIVE", null, systemActorId, corr);
                hh02ConvAcctId = seedAccount(conn, runId, branchB, Book.CONV, tplAc01Conv, "hh-02-conv", hh02PartyId, null, "ACTIVE", null, systemActorId, corr);
                merchConvAcctId = seedAccount(conn, runId, branchA, Book.CONV, tplAc01Conv, "merch-01-conv", merchPartyId, null, "ACTIVE", null, systemActorId, corr);
                closedAcctId = seedAccount(conn, runId, branchA, Book.CONV, tplAc01Conv, "acct-closed-01", hh02PartyId, null, "CLOSED", START_DATE, systemActorId, corr);

                // ---- Grants per ORG-1 ----
                // Onboarding & templates
                grantInst(access, conn, runId, staffOpsPerson, "RELATIONSHIP_OFFICER", AccountPolicy.ACTION_CREATE_PERSON, AccountPolicy.PURPOSE_PARTY_ONBOARDING, eff, issuerPerson, grantReviewer, corr);
                grantInst(access, conn, runId, staffOpsPerson, "RELATIONSHIP_OFFICER", AccountPolicy.ACTION_CREATE_COMPANY, AccountPolicy.PURPOSE_PARTY_ONBOARDING, eff, issuerPerson, grantReviewer, corr);
                grantInst(access, conn, runId, staffOpsPerson, "RELATIONSHIP_OFFICER", AccountPolicy.ACTION_RECORD_OWNERSHIP, AccountPolicy.PURPOSE_PARTY_ONBOARDING, eff, issuerPerson, grantReviewer, corr);
                for (UUID br : List.of(branchA, branchB, branchC)) {
                    grantBranch(access, conn, runId, staffOpsPerson, "RELATIONSHIP_OFFICER", AccountPolicy.ACTION_OPEN_ACCOUNT, AccountPolicy.PURPOSE_ACCOUNT_ONBOARDING, br, eff, issuerPerson, grantReviewer, corr);
                    grantBranch(access, conn, runId, staffOpsPerson, "RELATIONSHIP_OFFICER", AccountPolicy.ACTION_LINK_PARTY, AccountPolicy.PURPOSE_ACCOUNT_LIFECYCLE, br, eff, issuerPerson, grantReviewer, corr);
                    grantBranch(access, conn, runId, staffOpsPerson, "BRANCH_MANAGER", "VIEW_CASH_UNIT", "BRANCH_CASH_OPERATIONS", br, eff, issuerPerson, grantReviewer, corr);
                }
                grantInst(access, conn, runId, verifierPerson, "IDENTITY_REVIEWER", AccountPolicy.ACTION_VERIFY_ACCOUNT_ONBOARDING, AccountPolicy.PURPOSE_KYC_VERIFICATION, eff, issuerPerson, grantReviewer, corr);

                // StaffOps operational banking & servicing permissions (no AML/Executive/Audit/Privacy close-bypass)
                for (String[] pair : new String[][] {
                        {ProductGovernance.ACTION_ORIGINATE_CONTRACT, ProductGovernance.PURPOSE_PRODUCT_ORIGINATION},
                        {ProductGovernance.ACTION_APPROVE_CONTRACT, ProductGovernance.PURPOSE_PRODUCT_ORIGINATION},
                        {ProductGovernance.ACTION_SERVICE_CONTRACT, ProductGovernance.PURPOSE_PRODUCT_SERVICING},
                        {ProductGovernance.ACTION_ACQUIRE_ASSET, ProductGovernance.PURPOSE_PRODUCT_ORIGINATION},
                        {ProductGovernance.ACTION_AMEND_CONTRACT, ProductGovernance.PURPOSE_PRODUCT_SERVICING},
                        {ProductGovernance.ACTION_ADJUST_ALLOWANCE, ProductGovernance.PURPOSE_PRODUCT_SERVICING},
                        {ProductGovernance.ACTION_MANAGE_EXPOSURE, ProductGovernance.PURPOSE_CREDIT_RISK},
                        {"ISSUE_CARD_PAYMENT_INSTRUMENT", "PAYMENT_OPERATIONS"},
                        {"MANAGE_CARD_PAYMENT", "PAYMENT_OPERATIONS"},
                        {"AUTHORIZE_CARD_HOLD", "PAYMENT_OPERATIONS"},
                        {"CAPTURE_CARD_HOLD", "PAYMENT_OPERATIONS"},
                        {"RELEASE_CARD_HOLD", "PAYMENT_OPERATIONS"},
                        {"SETTLE_CARD_PAYMENT", "PAYMENT_OPERATIONS"},
                        {"APPROVE_CARD_REVERSAL", "PAYMENT_OPERATIONS"},
                        {"APPROVE_CARD_REFUND", "PAYMENT_OPERATIONS"},
                        {"CONFIGURE_PAYMENT_RAIL", "PAYMENT_OPERATIONS"},
                        {"SUBMIT_EXTERNAL_PAYMENT", "PAYMENT_OPERATIONS"},
                        {"SETTLE_PAYMENT", "PAYMENT_OPERATIONS"},
                        {"SUBMIT_INCOMING_PAYMENT", "PAYMENT_OPERATIONS"},
                        {"APPROVE_PAYMENT_REVERSAL", "PAYMENT_OPERATIONS"},
                        {"SUBMIT_PAYMENT_RETURN", "PAYMENT_OPERATIONS"},
                        {"RECONCILE_PEER_PAYMENT", "PAYMENT_OPERATIONS"},
                        {"EXECUTE_SCHEDULED_PAYMENT", "PAYMENT_OPERATIONS"},
                        {"OPEN_COMPLAINT", "CUSTOMER_DISPUTE"},
                        {"RESPOND_COMPLAINT", "CUSTOMER_DISPUTE"},
                        {"SECOND_REVIEW_COMPLAINT", "CUSTOMER_DISPUTE"},
                        {"ESCALATE_COMPLAINT", "CUSTOMER_DISPUTE"},
                        {"APPROVE_DISPUTE_REFUND", "PAYMENT_OPERATIONS"},
                        {"REQUEST_REVERSAL", "PAYMENT_OPERATIONS"},
                        {"VIEW_ACCOUNT", "ACCOUNT_READ"},
                        {"VIEW_INSTRUCTION", "PAYMENT_READ"},
                        {"VIEW_CASE", "CUSTOMER_DISPUTE"}
                }) {
                    grantInst(access, conn, runId, staffOpsPerson, "PAYMENT_OPERATOR", pair[0], pair[1], eff, issuerPerson, grantReviewer, corr);
                }

                // Tellers & Branch Manager B
                for (String act : List.of("OPEN_CASH_UNIT", "VIEW_CASH_UNIT", "CASH_DEPOSIT", "CASH_WITHDRAWAL", "RECORD_CASH_COUNT")) {
                    grantBranch(access, conn, runId, tellerAPerson, "HEAD_TELLER", act, "BRANCH_CASH_OPERATIONS", branchA, eff, issuerPerson, grantReviewer, corr);
                    grantBranch(access, conn, runId, tellerBPerson, "HEAD_TELLER", act, "BRANCH_CASH_OPERATIONS", branchB, eff, issuerPerson, grantReviewer, corr);
                }
                for (String act : List.of("VIEW_ACCOUNT", "VIEW_INSTRUCTION")) {
                    grantInst(access, conn, runId, tellerAPerson, "HEAD_TELLER", act, "ACCOUNT_READ", eff, issuerPerson, grantReviewer, corr);
                    grantInst(access, conn, runId, tellerBPerson, "HEAD_TELLER", act, "ACCOUNT_READ", eff, issuerPerson, grantReviewer, corr);
                }
                for (String act : List.of("OPEN_CASH_UNIT", "VIEW_CASH_UNIT", "RECORD_CASH_COUNT", "REVIEW_CASH_COUNT", "OPERATE_ATM_CASH", "RESERVE_ATM_CASH", "DISPENSE_ATM_CASH", "RESOLVE_ATM_CASH")) {
                    grantBranch(access, conn, runId, branchMgrBPerson, "BRANCH_MANAGER", act, "BRANCH_CASH_OPERATIONS", branchB, eff, issuerPerson, grantReviewer, corr);
                }
                grantBranch(access, conn, runId, branchMgrBPerson, "BRANCH_MANAGER", "RESOLVE_ATM_CASH", AtmService.PURPOSE_ATM_RECONCILIATION, branchB, eff, issuerPerson, grantReviewer, corr);
                grantInst(access, conn, runId, branchMgrBPerson, "BRANCH_MANAGER", "SECOND_REVIEW_COMPLAINT", "CUSTOMER_DISPUTE", eff, issuerPerson, grantReviewer, corr);
                grantInst(access, conn, runId, branchMgrBPerson, "BRANCH_MANAGER", "ESCALATE_COMPLAINT", "CUSTOMER_DISPUTE", eff, issuerPerson, grantReviewer, corr);
                grantBranch(access, conn, runId, tellerBPerson, "HEAD_TELLER", "RESERVE_ATM_CASH", "BRANCH_CASH_OPERATIONS", branchB, eff, issuerPerson, grantReviewer, corr);
                grantBranch(access, conn, runId, tellerBPerson, "HEAD_TELLER", "DISPENSE_ATM_CASH", "BRANCH_CASH_OPERATIONS", branchB, eff, issuerPerson, grantReviewer, corr);
                grantInst(access, conn, runId, branchMgrBPerson, "BRANCH_MANAGER", "VIEW_ACCOUNT", "ACCOUNT_READ", eff, issuerPerson, grantReviewer, corr);
                grantInst(access, conn, runId, branchMgrBPerson, "BRANCH_MANAGER", "VIEW_CASE", "CUSTOMER_DISPUTE", eff, issuerPerson, grantReviewer, corr);

                // Corporate preparer & signatory on corp-01-conv (with mandates!)
                grantAccount(access, conn, runId, corpPrepPerson, "COMPANY_PREPARER", "SUBMIT_PAYROLL", "CORPORATE_PAYMENTS", corpAcctId, 100_000_000L, 500_000_000L, eff, issuerPerson, grantReviewer, corr);
                grantAccount(access, conn, runId, corpPrepPerson, "COMPANY_PREPARER", "APPROVE_PAYROLL", "CORPORATE_PAYMENTS", corpAcctId, 100_000_000L, 500_000_000L, eff, issuerPerson, grantReviewer, corr);
                grantAccount(access, conn, runId, corpPrepPerson, "COMPANY_PREPARER", "SUBMIT_TRANSFER", "CORPORATE_PAYMENTS", corpAcctId, 100_000_000L, 500_000_000L, eff, issuerPerson, grantReviewer, corr);
                grantAccount(access, conn, runId, corpPrepPerson, "COMPANY_PREPARER", "VIEW_ACCOUNT", "ACCOUNT_READ", corpAcctId, null, null, eff, issuerPerson, grantReviewer, corr);
                grantAccount(access, conn, runId, corpPrepPerson, "COMPANY_PREPARER", "VIEW_INSTRUCTION", "PAYMENT_READ", corpAcctId, null, null, eff, issuerPerson, grantReviewer, corr);
                grantAccount(access, conn, runId, corpSignPerson, "COMPANY_SIGNATORY", "APPROVE_PAYROLL", "CORPORATE_PAYMENTS", corpAcctId, 100_000_000L, 500_000_000L, eff, issuerPerson, grantReviewer, corr);
                grantAccount(access, conn, runId, corpSignPerson, "COMPANY_SIGNATORY", "SUBMIT_TRANSFER", "CORPORATE_PAYMENTS", corpAcctId, 100_000_000L, 500_000_000L, eff, issuerPerson, grantReviewer, corr);
                grantAccount(access, conn, runId, corpSignPerson, "COMPANY_SIGNATORY", "APPROVE_REVERSAL", "PAYMENT_OPERATIONS", corpAcctId, null, null, eff, issuerPerson, grantReviewer, corr);
                grantAccount(access, conn, runId, corpSignPerson, "COMPANY_SIGNATORY", "VIEW_ACCOUNT", "ACCOUNT_READ", corpAcctId, null, null, eff, issuerPerson, grantReviewer, corr);
                grantAccount(access, conn, runId, corpSignPerson, "COMPANY_SIGNATORY", "VIEW_INSTRUCTION", "PAYMENT_READ", corpAcctId, null, null, eff, issuerPerson, grantReviewer, corr);

                PartyService partySvc = new PartyService(access);
                partySvc.linkPersonToAccount(conn, runId, UUID.randomUUID(), corpAcctId, corpPrepPerson, PartyCapacity.SIGNATORY, eff, staffOpsActor, SEED_INSTANT, corr);
                partySvc.linkPersonToAccount(conn, runId, UUID.randomUUID(), corpAcctId, corpSignPerson, PartyCapacity.SIGNATORY, eff, staffOpsActor, SEED_INSTANT, corr);
                access.issueMandate(conn, new MandateSpec(runId, UUID.randomUUID(), employerCoId, corpPrepPerson, corpAcctId, bank.access.Book.CONV, "APPROVE_PAYROLL", "ORG-1", 1, 100_000_000L, 1, 500_000_000L, eff, null, verifierPerson, corr));
                access.issueMandate(conn, new MandateSpec(runId, UUID.randomUUID(), employerCoId, corpSignPerson, corpAcctId, bank.access.Book.CONV, "APPROVE_PAYROLL", "ORG-1", 1, 100_000_000L, 1, 500_000_000L, eff, null, verifierPerson, corr));

                // Households & merchant scoped strictly to own accounts
                for (UUID acctId : List.of(hh01ConvAcctId, hh01IslAcctId, hh01SavAcctId)) {
                    grantAccount(access, conn, runId, hh01Person, "INDIVIDUAL_CUSTOMER", "VIEW_ACCOUNT", "ACCOUNT_READ", acctId, null, null, eff, issuerPerson, grantReviewer, corr);
                    grantAccount(access, conn, runId, hh01Person, "INDIVIDUAL_CUSTOMER", "VIEW_INSTRUCTION", "PAYMENT_READ", acctId, null, null, eff, issuerPerson, grantReviewer, corr);
                    grantAccount(access, conn, runId, hh01Person, "INDIVIDUAL_CUSTOMER", "SUBMIT_TRANSFER", "CUSTOMER_PAYMENTS", acctId, 50_000_000L, 100_000_000L, eff, issuerPerson, grantReviewer, corr);
                    grantAccount(access, conn, runId, hh01Person, "INDIVIDUAL_CUSTOMER", "SUBMIT_SCHEDULED_PAYMENT", "CUSTOMER_PAYMENTS", acctId, 50_000_000L, 100_000_000L, eff, issuerPerson, grantReviewer, corr);
                    grantAccount(access, conn, runId, hh01Person, "INDIVIDUAL_CUSTOMER", "CANCEL_SCHEDULED_PAYMENT", "CUSTOMER_PAYMENTS", acctId, null, null, eff, issuerPerson, grantReviewer, corr);
                }
                grantInst(access, conn, runId, hh01Person, "INDIVIDUAL_CUSTOMER", "OPEN_COMPLAINT", "CUSTOMER_DISPUTE", eff, issuerPerson, grantReviewer, corr);
                grantInst(access, conn, runId, hh01Person, "INDIVIDUAL_CUSTOMER", "OBJECT_COMPLAINT", "CUSTOMER_DISPUTE", eff, issuerPerson, grantReviewer, corr);
                grantAccount(access, conn, runId, hh02Person, "INDIVIDUAL_CUSTOMER", "VIEW_ACCOUNT", "ACCOUNT_READ", hh02ConvAcctId, null, null, eff, issuerPerson, grantReviewer, corr);
                grantAccount(access, conn, runId, hh02Person, "INDIVIDUAL_CUSTOMER", "VIEW_INSTRUCTION", "PAYMENT_READ", hh02ConvAcctId, null, null, eff, issuerPerson, grantReviewer, corr);
                grantAccount(access, conn, runId, merchPerson, "INDIVIDUAL_CUSTOMER", "VIEW_ACCOUNT", "ACCOUNT_READ", merchConvAcctId, null, null, eff, issuerPerson, grantReviewer, corr);
                grantAccount(access, conn, runId, merchPerson, "INDIVIDUAL_CUSTOMER", "VIEW_INSTRUCTION", "PAYMENT_READ", merchConvAcctId, null, null, eff, issuerPerson, grantReviewer, corr);

                // Treasury Dealer & Reviewer
                for (String act : List.of(
                        TreasuryService.ACTION_RECORD_CAPITAL, TreasuryService.ACTION_REGISTER_COLLATERAL,
                        TreasuryService.ACTION_ORIGINATE_FUNDING, TreasuryService.ACTION_APPROVE_FUNDING,
                        TreasuryService.ACTION_POST_TREASURY_ACCRUAL, TreasuryService.ACTION_PLACE_FUNDS,
                        TreasuryService.ACTION_REDEEM_PLACEMENT, TreasuryService.ACTION_REPAY_FUNDING,
                        TreasuryService.ACTION_UNLOCK_COLLATERAL)) {
                    grantInst(access, conn, runId, tdPerson, "TREASURY_DEALER", act, TreasuryService.PURPOSE_TREASURY, eff, issuerPerson, grantReviewer, corr);
                }
                for (String act : List.of(TreasuryService.ACTION_APPROVE_FUNDING, TreasuryService.ACTION_REPAY_FUNDING, TreasuryService.ACTION_UNLOCK_COLLATERAL)) {
                    grantInst(access, conn, runId, trPerson, "TREASURY_REVIEWER", act, TreasuryService.PURPOSE_TREASURY, eff, issuerPerson, grantReviewer, corr);
                }

                // Risk Analyst, Head of Risk, Compliance, AML, Privacy
                grantInst(access, conn, runId, raPerson, "RISK_ANALYST", RiskAndGovernanceService.ACTION_EVALUATE_RISK, RiskAndGovernanceService.PURPOSE_RISK, eff, issuerPerson, grantReviewer, corr);
                grantInst(access, conn, runId, raPerson, "RISK_ANALYST", RiskAndGovernanceService.ACTION_PUBLISH_BOARD_LIMIT, RiskAndGovernanceService.PURPOSE_BOARD_GOVERNANCE, eff, issuerPerson, grantReviewer, corr);
                grantInst(access, conn, runId, horPerson, "HEAD_OF_RISK", RiskAndGovernanceService.ACTION_EVALUATE_RISK, RiskAndGovernanceService.PURPOSE_RISK, eff, issuerPerson, grantReviewer, corr);
                grantInst(access, conn, runId, horPerson, "HEAD_OF_RISK", RiskAndGovernanceService.ACTION_TRIGGER_ESCALATION, RiskAndGovernanceService.PURPOSE_RISK, eff, issuerPerson, grantReviewer, corr);
                grantInst(access, conn, runId, horPerson, "HEAD_OF_RISK", RiskAndGovernanceService.ACTION_RECORD_RECOVERY, RiskAndGovernanceService.PURPOSE_RISK, eff, issuerPerson, grantReviewer, corr);
                grantInst(access, conn, runId, horPerson, "HEAD_OF_RISK", RiskAndGovernanceService.ACTION_RETEST_RECOVERY, RiskAndGovernanceService.PURPOSE_BOARD_GOVERNANCE, eff, issuerPerson, grantReviewer, corr);
                grantInst(access, conn, runId, compPerson, "COMPLIANCE_OFFICER", "PUBLISH_COMPLIANCE_REPORT", "COMPLIANCE_OVERSIGHT", eff, issuerPerson, grantReviewer, corr);
                grantInst(access, conn, runId, compPerson, "COMPLIANCE_OFFICER", "SECOND_REVIEW_COMPLAINT", "CUSTOMER_DISPUTE", eff, issuerPerson, grantReviewer, corr);
                grantInst(access, conn, runId, compPerson, "COMPLIANCE_OFFICER", "VIEW_CASE", "CUSTOMER_DISPUTE", eff, issuerPerson, grantReviewer, corr);
                grantInst(access, conn, runId, amlPerson, "AML_INVESTIGATOR", "VIEW_AML_CASE", "AML_INVESTIGATION", eff, issuerPerson, grantReviewer, corr);
                grantInst(access, conn, runId, amlPerson, "AML_REPORTING_OFFICER", "REPORT_AML_SUSPICION", "AML_REPORTING", eff, issuerPerson, grantReviewer, corr);
                grantInst(access, conn, runId, privPerson, "PRIVACY_REVIEWER", AccountPolicy.ACTION_READ_CLOSED_ACCOUNT, "LEGAL_DISCLOSURE", eff, issuerPerson, grantReviewer, corr);

                // Finance Maker & Controller (also credit authority for write-offs/reversals)
                for (String act : List.of(
                        FinancialReportingService.ACTION_RECONCILE_PEER, FinancialReportingService.ACTION_PROPOSE_ADJUSTMENT,
                        FinancialReportingService.ACTION_APPROVE_ADJUSTMENT, FinancialReportingService.ACTION_GENERATE_SNAPSHOT,
                        ProductGovernance.ACTION_ADJUST_ALLOWANCE, ProductGovernance.ACTION_APPROVE_CONTRACT,
                        ProductGovernance.ACTION_SERVICE_CONTRACT, ProductGovernance.ACTION_MANAGE_EXPOSURE)) {
                    String purp = act.startsWith("POST_CONTRACT") || act.startsWith("APPROVE_CONTRACT")
                            || ProductGovernance.ACTION_ADJUST_ALLOWANCE.equals(act)
                            ? ProductGovernance.PURPOSE_PRODUCT_SERVICING
                            : FinancialReportingService.PURPOSE_REPORTING;
                    if (ProductGovernance.ACTION_MANAGE_EXPOSURE.equals(act)) purp = ProductGovernance.PURPOSE_CREDIT_RISK;
                    grantInst(access, conn, runId, finMakerPerson, "FINANCE_ACCOUNTANT", act, purp, eff, issuerPerson, grantReviewer, corr);
                }
                Set<String> closeActions = Set.of(
                        CloseOrchestrator.ACTION_CLOSE_PERIOD,
                        CloseOrchestrator.ACTION_VIEW_PERIOD,
                        CloseOrchestrator.ACTION_VIEW_SNAPSHOT);
                for (String act : List.of(
                        FinancialReportingService.ACTION_APPROVE_ADJUSTMENT, FinancialReportingService.ACTION_GENERATE_SNAPSHOT,
                        FinancialReportingService.ACTION_PUBLISH_SNAPSHOT, QuarterAndYearCloseService.ACTION_RUN_CLOSE_CYCLE,
                        CloseOrchestrator.ACTION_CLOSE_PERIOD, CloseOrchestrator.ACTION_VIEW_PERIOD, CloseOrchestrator.ACTION_VIEW_SNAPSHOT)) {
                    String purp = closeActions.contains(act)
                            ? CloseOrchestrator.PURPOSE_FINANCE_CLOSE
                            : FinancialReportingService.PURPOSE_REPORTING;
                    grantInst(access, conn, runId, finCtrlPerson, "CONTROLLER", act, purp, eff, issuerPerson, grantReviewer, corr);
                }
                grantInst(access, conn, runId, finCtrlPerson, "CONTROLLER", ProductGovernance.ACTION_APPROVE_WRITEOFF, ProductGovernance.PURPOSE_PRODUCT_SERVICING, eff, issuerPerson, grantReviewer, corr);
                grantInst(access, conn, runId, finCtrlPerson, "CONTROLLER", "APPROVE_DISPUTE_REFUND", "PAYMENT_OPERATIONS", eff, issuerPerson, grantReviewer, corr);
                grantInst(access, conn, runId, finCtrlPerson, "CONTROLLER", "APPROVE_DISPUTE_REFUND", "CUSTOMER_DISPUTE", eff, issuerPerson, grantReviewer, corr);
                grantInst(access, conn, runId, finCtrlPerson, "CONTROLLER", "VIEW_CASE", "CUSTOMER_DISPUTE", eff, issuerPerson, grantReviewer, corr);
                grantInst(access, conn, runId, finCtrlPerson, "CONTROLLER", "APPROVE_REVERSAL", "PAYMENT_OPERATIONS", eff, issuerPerson, grantReviewer, corr);
                grantInst(access, conn, runId, finCtrlPerson, "CONTROLLER", "VIEW_CASH_UNIT", "BRANCH_CASH_OPERATIONS", eff, issuerPerson, grantReviewer, corr);
                grantInst(access, conn, runId, finCtrlPerson, "CONTROLLER", "REVIEW_CASH_COUNT", "BRANCH_CASH_OPERATIONS", eff, issuerPerson, grantReviewer, corr);

                // Governance NEDs + CEO + Audit + Supervisor + SimController + TechOps (strict separation!)
                for (UUID nedP : List.of(ned1Person, ned2Person, ned3Person)) {
                    for (String act : List.of(
                            RiskAndGovernanceService.ACTION_PUBLISH_BOARD_LIMIT,
                            RiskAndGovernanceService.ACTION_CHARTER_COMMITTEE,
                            RiskAndGovernanceService.ACTION_APPOINT_AUDITOR)) {
                        grantInst(access, conn, runId, nedP, "NON_EXECUTIVE_DIRECTOR", act, RiskAndGovernanceService.PURPOSE_BOARD_GOVERNANCE, eff, issuerPerson, grantReviewer, corr);
                    }
                }
                grantInst(access, conn, runId, ceoPerson, "CEO", RiskAndGovernanceService.ACTION_PUBLISH_BOARD_LIMIT, RiskAndGovernanceService.PURPOSE_BOARD_GOVERNANCE, eff, issuerPerson, grantReviewer, corr);
                grantInst(access, conn, runId, ceoPerson, "CEO", RiskAndGovernanceService.ACTION_RETEST_RECOVERY, RiskAndGovernanceService.PURPOSE_BOARD_GOVERNANCE, eff, issuerPerson, grantReviewer, corr);
                grantInst(access, conn, runId, ceoPerson, "CEO", "VIEW_EXECUTIVE_DASHBOARD", "MANAGEMENT_REPORTING", eff, issuerPerson, grantReviewer, corr);

                // Auditors (strictly separated: internal vs 2 distinct external; shareholder1 holds equity without EXTERNAL_AUDITOR grant or appointment)
                grantInst(access, conn, runId, intAudPerson, "INTERNAL_AUDITOR", FinancialReportingService.ACTION_INSPECT_STATEMENTS, "INTERNAL_AUDITOR", eff, issuerPerson, grantReviewer, corr);
                grantInst(access, conn, runId, intAudPerson, "INTERNAL_AUDITOR", RiskAndGovernanceService.ACTION_RETEST_RECOVERY, RiskAndGovernanceService.PURPOSE_BOARD_GOVERNANCE, eff, issuerPerson, grantReviewer, corr);
                for (UUID eaP : List.of(ea1Person, ea2Person)) {
                    grantWithCompany(access, conn, runId, eaP, "EXTERNAL_AUDITOR", FinancialReportingService.ACTION_INSPECT_STATEMENTS, "EXTERNAL_AUDIT", eff, issuerPerson, grantReviewer, corr, bankCompanyId);
                    grantWithCompany(access, conn, runId, eaP, "EXTERNAL_AUDITOR", "EXTERNAL_AUDIT_INSPECT", "EXTERNAL_AUDIT", eff, issuerPerson, grantReviewer, corr, bankCompanyId);
                    grantWithCompany(access, conn, runId, eaP, "EXTERNAL_AUDITOR", RiskAndGovernanceService.ACTION_RETEST_RECOVERY, RiskAndGovernanceService.PURPOSE_BOARD_GOVERNANCE, eff, issuerPerson, grantReviewer, corr, bankCompanyId);
                }

                grantInst(access, conn, runId, supPerson, "SUPERVISOR", FinancialReportingService.ACTION_INSPECT_STATEMENTS, FinancialReportingService.PURPOSE_SUPERVISION, eff, issuerPerson, grantReviewer, corr);
                grantInst(access, conn, runId, supPerson, "SUPERVISOR", RiskAndGovernanceService.ACTION_RETEST_RECOVERY, RiskAndGovernanceService.PURPOSE_BOARD_GOVERNANCE, eff, issuerPerson, grantReviewer, corr);
                grantInst(access, conn, runId, simCtrlPerson, "SIMULATION_CONTROLLER", "CONTROL_SIMULATION", "SIMULATION_CONTROL", eff, issuerPerson, grantReviewer, corr);
                grantInst(access, conn, runId, techOpsPerson, "SERVICE_OPERATOR", "VIEW_SERVICE_HEALTH", "PLATFORM_OPS", eff, issuerPerson, grantReviewer, corr);

                // ---- ORG-1 Committees, 3 NEDs, 2 External Auditors, Board Limits ----
                RiskAndGovernanceService riskSvc = new RiskAndGovernanceService(access, new TreasuryService(access));
                auditCommitteeId = UUID.randomUUID();
                UUID riskCommId = UUID.randomUUID();
                UUID nomCommId = UUID.randomUUID();
                UUID compCommId = UUID.randomUUID();
                org.createCommittee(conn, runId, auditCommitteeId, "AUDIT-COM", "ORG-1", 3);
                org.createCommittee(conn, runId, riskCommId, "RISK-COM", "ORG-1", 2);
                org.createCommittee(conn, runId, nomCommId, "NOM-REM-COM", "ORG-1", 2);
                org.createCommittee(conn, runId, compCommId, "COMP-ETH-COM", "ORG-1", 2);

                LocalDate termEnd = START_DATE.plusYears(3);
                org.addMembership(conn, runId, UUID.randomUUID(), auditCommitteeId, ned1Person, "NON_EXECUTIVE_DIRECTOR", START_DATE, termEnd);
                org.addMembership(conn, runId, UUID.randomUUID(), auditCommitteeId, ned2Person, "NON_EXECUTIVE_DIRECTOR", START_DATE, termEnd);
                org.addMembership(conn, runId, UUID.randomUUID(), auditCommitteeId, ned3Person, "NON_EXECUTIVE_DIRECTOR", START_DATE, termEnd);

                boardMeetingId = org.recordMeeting(conn, runId, UUID.randomUUID(), auditCommitteeId, SEED_INSTANT,
                        sha256Hex("i2-board-init".getBytes(StandardCharsets.UTF_8)), "CHARTER_APPROVED", ned1Actor, corr);

                RiskContext nedCtx = new RiskContext(runId, ned1Actor, corr, "ORG-1", START_CLOCK);
                riskSvc.charterCommittee(conn, nedCtx, auditCommitteeId, CommitteeType.AUDIT, 3, 3, boardMeetingId);
                riskSvc.charterCommittee(conn, nedCtx, riskCommId, CommitteeType.RISK, 3, 2, boardMeetingId);
                riskSvc.charterCommittee(conn, nedCtx, nomCommId, CommitteeType.NOMINATION_REMUNERATION, 3, 2, boardMeetingId);
                riskSvc.charterCommittee(conn, nedCtx, compCommId, CommitteeType.COMPLIANCE_ETHICS, 3, 2, boardMeetingId);

                riskSvc.appointExternalAuditor(conn, nedCtx, ea1Person, bankCompanyId, auditCommitteeId, "FIRM-CAIRO-AUDIT-1", START_DATE, termEnd, boardMeetingId);
                riskSvc.appointExternalAuditor(conn, nedCtx, ea2Person, bankCompanyId, auditCommitteeId, "FIRM-NILE-ASSURANCE-2", START_DATE, termEnd, boardMeetingId);

                riskSvc.publishBoardLimit(conn, nedCtx, "ORG-1", "LIM-LCR-CONS", "CONSOLIDATED", LimitKind.MIN_LCR_BPS, 10_000L, "BPS", START_DATE, boardMeetingId);
                riskSvc.publishBoardLimit(conn, nedCtx, "ORG-1", "LIM-NSFR-CONS", "CONSOLIDATED", LimitKind.MIN_NSFR_BPS, 10_000L, "BPS", START_DATE, boardMeetingId);
                riskSvc.publishBoardLimit(conn, nedCtx, "ORG-1", "LIM-CAP-CONS", "CONSOLIDATED", LimitKind.MIN_CAPITAL_RATIO_BPS, 1_250L, "BPS", START_DATE, boardMeetingId);
                riskSvc.publishBoardLimit(conn, nedCtx, "ORG-1", "LIM-CONC-CONV", "CONV", LimitKind.CONCENTRATION_CAP_BPS, 1_500L, "BPS", START_DATE, boardMeetingId);

                // ---- 5 Billion EGP Synthetic Paid-Up Capital (ONCE!) + Eligible Collateral + Initial Deposits ----
                TreasuryService treasurySvc = new TreasuryService(access);
                TreasuryContext tdCtx = new TreasuryContext(runId, tdActor, corr, "ORG-1", START_CLOCK);
                if (convCapPiastres > 0) {
                    treasurySvc.recordCapitalContribution(conn, tdCtx, bankCompanyId, branchA, Book.CONV, "3010", "CAP-EG02-CONV-001", convCapPiastres);
                }
                if (islCapPiastres > 0) {
                    treasurySvc.recordCapitalContribution(conn, tdCtx, bankCompanyId, branchA, Book.ISL, "3010", "CAP-EG02-ISL-001", islCapPiastres);
                }

                convCollatId = treasurySvc.registerCollateralAsset(conn, tdCtx, "GOV-SEC-01", Book.CONV, branchA,
                        CollateralKind.GOVERNMENT_SECURITY, 200_000_000_000L, 500, START_DATE.plusYears(2)).id();
                islCollatId = treasurySvc.registerCollateralAsset(conn, tdCtx, "SUKUK-01", Book.ISL, branchA,
                        CollateralKind.SUKUK, 50_000_000_000L, 500, START_DATE.plusYears(2)).id();

                // Initial credit reports for hh01 & corp
                ExposureControlService expSvc = new ExposureControlService(access);
                ProductContext finProdCtx = new ProductContext(runId, finMakerActor, corr, "ORG-1", START_CLOCK);
                expSvc.recordCreditReport(conn, finProdCtx, hh01PartyId, null, "CR-I2-HH01", 750, START_DATE.plusDays(400), null);
                expSvc.recordCreditReport(conn, finProdCtx, null, employerCoId, "CR-I2-CORP01", 780, START_DATE.plusDays(400), null);

                // Fund initial customer/corporate deposits via J04 (1100 settlement -> 2010/2020 deposits; never touches 3010!)
                UUID fundEv = LedgerService.createEvidence(conn, runId, "SETTLEMENT_FUNDING", "I2-INIT-DEPS", 1, openingSha, "SIM", systemActorId, corr);
                postDepositFunding(conn, runId, periodId, branchA, Book.CONV, "2010", corpAcctId, 50_000_000L, fundEv, "i2:fund:corp01", "FUND:CORP01", systemActorId, corr);
                postDepositFunding(conn, runId, periodId, branchA, Book.CONV, "2010", hh01ConvAcctId, 10_000_000L, fundEv, "i2:fund:hh01conv", "FUND:HH01CONV", systemActorId, corr);
                postDepositFunding(conn, runId, periodId, branchA, Book.ISL, "2010", hh01IslAcctId, 100_000_000L, fundEv, "i2:fund:hh01isl", "FUND:HH01ISL", systemActorId, corr);
                postDepositFunding(conn, runId, periodId, branchA, Book.CONV, "2020", hh01SavAcctId, 2_000_000L, fundEv, "i2:fund:hh01sav", "FUND:HH01SAV", systemActorId, corr);
                postDepositFunding(conn, runId, periodId, branchB, Book.CONV, "2010", hh02ConvAcctId, 3_000_000L, fundEv, "i2:fund:hh02conv", "FUND:HH02CONV", systemActorId, corr);
                postDepositFunding(conn, runId, periodId, branchA, Book.CONV, "2010", merchConvAcctId, 4_000_000L, fundEv, "i2:fund:merch01", "FUND:MERCH01", systemActorId, corr);

                // Configure simulated payment rail cutoffs
                PeerRailService peerSvc = new PeerRailService(access);
                RailsContext opsRailsCtx = new RailsContext(runId, staffOpsActor, corr, "seed-rail-1", "ORG-1", START_CLOCK);
                peerSvc.configureCutoff(conn, opsRailsCtx, PaymentRail.INSTANT, LocalTime.of(23, 30));
                peerSvc.configureCutoff(conn, opsRailsCtx, PaymentRail.BATCH, LocalTime.of(15, 0));
                peerSvc.configureCutoff(conn, opsRailsCtx, PaymentRail.GROSS, LocalTime.of(16, 30));

                // Issue debit card CD01 for hh01
                CardService cardSvc = new CardService(access);
                hh01CardId = cardSvc.issueCard(conn, opsRailsCtx, hh01ConvAcctId, CardKind.VIRTUAL_DEBIT,
                        "SIM-CARD-HH01-0001", START_DATE.plusYears(2), 5_000_000L).id();
                cardSvc.activateCard(conn, opsRailsCtx, hh01CardId);

                // Seed restricted AML investigation & initial compliance report & governance meeting
                amlCaseId = UUID.randomUUID();
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO controls.aml_investigation
                            (run, id, case_ref, subject_party, related_parties_json, findings_summary, status, created_by)
                        VALUES (?, ?, 'SIM-AML-2026-001', ?, '["merch-01","corp-01"]'::jsonb,
                                'Simulated structuring alert under EG09 review (synthetic)', 'OPEN', ?)
                        """)) {
                    ps.setObject(1, runId);
                    ps.setObject(2, amlCaseId);
                    ps.setObject(3, merchPartyId);
                    ps.setObject(4, amlActor);
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO controls.compliance_report
                            (run, id, report_ref, control_id, severity, summary, status, author_actor)
                        VALUES (?, ?, 'COMP-EG03-2026-Q1', 'EG03', 'MEDIUM',
                                'Quarterly ORG-1 Audit & Risk committee compliance review (simulated)', 'PUBLISHED', ?)
                        """)) {
                    ps.setObject(1, runId);
                    ps.setObject(2, UUID.randomUUID());
                    ps.setObject(3, compActor);
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO controls.governance_meeting
                            (run, id, committee_kind, meeting_date, agenda_json, attendees_json, recused_persons_json, quorum_met, minutes_digest)
                        VALUES (?, ?, 'AUDIT', ?, '["External Auditor Appointment","ORG-1 Limits"]'::jsonb,
                                '["NED-1","NED-2","NED-3","ExtAud-1","ExtAud-2"]'::jsonb, '[]'::jsonb, true, ?)
                        """)) {
                    ps.setObject(1, runId);
                    ps.setObject(2, UUID.randomUUID());
                    ps.setDate(3, Date.valueOf(START_DATE));
                    ps.setString(4, sha256Hex("audit-meeting-1".getBytes(StandardCharsets.UTF_8)));
                    ps.executeUpdate();
                }

                conn.commit();
            } catch (Exception ex) {
                conn.rollback();
                throw ex;
            }
        }

        // Open Vaults, Tills, and ATM-B via PaymentService and allocate cash from 1100 settlement assets (not 3010!)
        PaymentService payments = new PaymentService(ds, access);
        vaultAConvId = payments.openCashUnit(
                PaymentContext.of(runId, tellerAActor, START_CLOCK, "i2-open-vlt-a"),
                new OpenCashUnitRequest(branchA, CashUnitKind.VAULT, "VLT-A", Book.CONV, tellerAActor)).id();
        vaultBConvId = payments.openCashUnit(
                PaymentContext.of(runId, branchMgrBActor, START_CLOCK, "i2-open-vlt-b"),
                new OpenCashUnitRequest(branchB, CashUnitKind.VAULT, "VLT-B", Book.CONV, branchMgrBActor)).id();
        vaultAIslId = payments.openCashUnit(
                PaymentContext.of(runId, tellerAActor, START_CLOCK, "i2-open-vlt-a-isl"),
                new OpenCashUnitRequest(branchA, CashUnitKind.VAULT, "VLT-A-ISL", Book.ISL, tellerAActor)).id();
        tillAId = payments.openCashUnit(
                PaymentContext.of(runId, tellerAActor, START_CLOCK, "i2-open-till-a"),
                new OpenCashUnitRequest(branchA, CashUnitKind.TILL, "TILL-A", Book.CONV, tellerAActor)).id();
        tillBId = payments.openCashUnit(
                PaymentContext.of(runId, tellerBActor, START_CLOCK, "i2-open-till-b"),
                new OpenCashUnitRequest(branchB, CashUnitKind.TILL, "TILL-B", Book.CONV, tellerBActor)).id();
        atmBId = payments.openCashUnit(
                PaymentContext.of(runId, branchMgrBActor, START_CLOCK, "i2-open-atm-b"),
                new OpenCashUnitRequest(branchB, CashUnitKind.ATM, "ATM-B", Book.CONV, branchMgrBActor)).id();

        try (Connection conn = ds.getConnection()) {
            conn.setAutoCommit(false);
            try {
                // Allocate physical branch cash by reducing 1100 settlement asset (keeps 3010 Paid-in Capital = exact 5B EGP!)
                allocateCashFromSettlement(conn, runId, periodId, branchA, Book.CONV, "1010", vaultAConvId, 500_000_000L, "i2:cash:vlt-a", systemActorId, corr);
                allocateCashFromSettlement(conn, runId, periodId, branchB, Book.CONV, "1010", vaultBConvId, 500_000_000L, "i2:cash:vlt-b", systemActorId, corr);
                allocateCashFromSettlement(conn, runId, periodId, branchA, Book.ISL, "1010", vaultAIslId, 200_000_000L, "i2:cash:vlt-a-isl", systemActorId, corr);
                allocateCashFromSettlement(conn, runId, periodId, branchA, Book.CONV, "1020", tillAId, 50_000_000L, "i2:cash:till-a", systemActorId, corr);
                allocateCashFromSettlement(conn, runId, periodId, branchB, Book.CONV, "1020", tillBId, 50_000_000L, "i2:cash:till-b", systemActorId, corr);

                AtmService atmSvc = new AtmService(access);
                atmSvc.loadAtmFromVault(conn, new RailsContext(runId, branchMgrBActor, corr, "i2-atm-load-b", "ORG-1", START_CLOCK),
                        vaultBConvId, atmBId, "SHIP-ATM-B-001", 100_000_000L);
                conn.commit();
            } catch (Exception ex) {
                conn.rollback();
                throw ex;
            }
        }

        ObjectNode seed = MAPPER.createObjectNode();
        seed.put("runId", runId.toString());
        seed.put("policy", "ORG-1");
        seed.put("businessDate", START_DATE.toString());
        seed.put("periodId", periodId.toString());
        seed.put("bankCompanyId", bankCompanyId.toString());
        seed.put("auditCommitteeId", auditCommitteeId.toString());
        seed.put("boardMeetingId", boardMeetingId.toString());
        seed.put("branchAId", branchA.toString());
        seed.put("branchBId", branchB.toString());
        seed.put("branchCId", branchC.toString());
        seed.put("vaultAConvId", vaultAConvId.toString());
        seed.put("vaultBConvId", vaultBConvId.toString());
        seed.put("vaultAIslId", vaultAIslId.toString());
        seed.put("tillAId", tillAId.toString());
        seed.put("tillBId", tillBId.toString());
        seed.put("atmBId", atmBId.toString());
        seed.put("convCollateralId", convCollatId.toString());
        seed.put("islCollateralId", islCollatId.toString());
        seed.put("hh01CardId", hh01CardId.toString());
        seed.put("amlCaseId", amlCaseId.toString());
        seed.put("openingSha256", openingSha);
        seed.put("grantIssuerPerson", issuerPerson.toString());
        seed.put("grantReviewerPerson", grantReviewer.toString());
        seed.put("sh1PersonId", sh1Person.toString());
        seed.put("convCapitalPiastres", Long.toString(convCapPiastres));
        seed.put("islCapitalPiastres", Long.toString(islCapPiastres));

        ObjectNode accountsNode = seed.putObject("accounts");
        accountsNode.put("corp01", corpAcctId.toString());
        accountsNode.put("hh01Conv", hh01ConvAcctId.toString());
        accountsNode.put("hh01Isl", hh01IslAcctId.toString());
        accountsNode.put("hh01Sav", hh01SavAcctId.toString());
        accountsNode.put("hh02Conv", hh02ConvAcctId.toString());
        accountsNode.put("merch01", merchConvAcctId.toString());
        accountsNode.put("closed01", closedAcctId.toString());

        ObjectNode partiesNode = seed.putObject("parties");
        partiesNode.put("employerCo", employerCoId.toString());
        partiesNode.put("hh01", hh01PartyId.toString());
        partiesNode.put("hh02", hh02PartyId.toString());
        partiesNode.put("merch01", merchPartyId.toString());

        ObjectNode templatesNode = seed.putObject("templates");
        templatesNode.put("ac01Conv", tplAc01Conv.toString());
        templatesNode.put("ac01Isl", tplAc01Isl.toString());
        templatesNode.put("ac02Conv", tplAc02Conv.toString());
        templatesNode.put("ac03Conv", tplAc03Conv.toString());
        templatesNode.put("cr01Conv", tplCr01Conv.toString());
        templatesNode.put("cr03Conv", tplCr03Conv.toString());
        templatesNode.put("is01Isl", tplIs01Isl.toString());

        ObjectNode actorsNode = seed.putObject("actors");
        actorsNode.put("tellerA", tellerAActor.toString());
        actorsNode.put("tellerB", tellerBActor.toString());
        actorsNode.put("branchMgrB", branchMgrBActor.toString());
        actorsNode.put("staffOps", staffOpsActor.toString());
        actorsNode.put("corpPrep", corpPrepActor.toString());
        actorsNode.put("corpSign", corpSignActor.toString());
        actorsNode.put("hh01", hh01Actor.toString());
        actorsNode.put("hh02", hh02Actor.toString());
        actorsNode.put("merch01", merch01Actor.toString());
        actorsNode.put("treasuryDealer", tdActor.toString());
        actorsNode.put("treasuryReviewer", trActor.toString());
        actorsNode.put("riskAnalyst", raActor.toString());
        actorsNode.put("headOfRisk", horActor.toString());
        actorsNode.put("complianceOfficer", compActor.toString());
        actorsNode.put("amlOfficer", amlActor.toString());
        actorsNode.put("privacyOfficer", privActor.toString());
        actorsNode.put("financeMaker", finMakerActor.toString());
        actorsNode.put("financeController", finCtrlActor.toString());
        actorsNode.put("internalAuditor", intAudActor.toString());
        actorsNode.put("extAud1", ea1Actor.toString());
        actorsNode.put("extAud2", ea2Actor.toString());
        actorsNode.put("shareholder1", sh1Actor.toString());
        actorsNode.put("ceoExec", ceoActor.toString());
        actorsNode.put("supervisor", supActor.toString());
        actorsNode.put("simController", simCtrlActor.toString());
        actorsNode.put("techOps", techOpsActor.toString());
        actorsNode.put("nedChair", ned1Actor.toString());

        Files.createDirectories(outPath.toAbsolutePath().getParent());
        MAPPER.writerWithDefaultPrettyPrinter().writeValue(outPath.toFile(), seed);
        System.out.println("Seeded I2 institutional run " + runId + " (capital=" + (convCapPiastres + islCapPiastres) + " piastres)");
    }

    private static void postDepositFunding(
            Connection conn, UUID runId, UUID periodId, UUID branchId, Book book,
            String gl, UUID accountId, long amountPiastres, UUID evId, String effect, String ref,
            UUID actorId, UUID corr) throws SQLException {
        LedgerService.post(conn, new PostingRequest(
                runId, effect, JournalKind.ORDINARY, "J04", periodId, null, null,
                START_DATE, START_CLOCK, ref, "EGP", actorId, corr,
                List.of(
                        PostingLine.forGl("1100", book, branchId, Side.D, amountPiastres, LineDetailRef.evidence(evId)),
                        PostingLine.forAccount(gl, book, branchId, accountId, Side.C, amountPiastres)
                )));
    }

    private static void allocateCashFromSettlement(
            Connection conn, UUID runId, UUID periodId, UUID branchId, Book book,
            String cashGl, UUID cashUnitId, long amountPiastres, String effect,
            UUID actorId, UUID corr) throws SQLException {
        UUID evId = LedgerService.createEvidence(conn, runId, "CASH_ALLOCATION", effect, 1,
                sha256Hex(effect.getBytes(StandardCharsets.UTF_8)), "TREASURY", actorId, corr);
        LedgerService.post(conn, new PostingRequest(
                runId, effect, JournalKind.ORDINARY, "J01", periodId, null, null,
                START_DATE, START_CLOCK, "J01:CASH:" + effect, "EGP", actorId, corr,
                List.of(
                        PostingLine.forCashUnit(cashGl, book, branchId, cashUnitId, Side.D, amountPiastres),
                        PostingLine.forGl("1100", book, branchId, Side.C, amountPiastres, LineDetailRef.evidence(evId))
                )));
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE payments.cash_unit
                SET balance = balance + ?, version = version + 1, updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setLong(1, amountPiastres);
            ps.setObject(2, actorId);
            ps.setObject(3, corr);
            ps.setObject(4, runId);
            ps.setObject(5, cashUnitId);
            ps.executeUpdate();
        }
    }

    private static UUID seedApprovedTemplate(
            Connection conn, UUID runId, String code, Book book, String rule,
            LocalDate validFrom, UUID actor, UUID corr) throws SQLException {
        UUID id = UUID.randomUUID();
        OrganizationService org = new OrganizationService();
        UUID r1 = UUID.randomUUID(), r2 = UUID.randomUUID(), r3 = UUID.randomUUID();
        UUID r1a = UUID.randomUUID(), r2a = UUID.randomUUID(), r3a = UUID.randomUUID();
        org.createPerson(conn, runId, r1, "RiskRev-" + code + "-" + id, "ACTIVE", "SYN-IR1-" + id);
        org.createPerson(conn, runId, r2, "FinRev-" + code + "-" + id, "ACTIVE", "SYN-IR2-" + id);
        org.createPerson(conn, runId, r3, "ShariaRev-" + code + "-" + id, "ACTIVE", "SYN-IR3-" + id);
        org.createActor(conn, runId, r1a, "oidc:ir1:" + id, r1, ActorKind.HUMAN, "ACTIVE");
        org.createActor(conn, runId, r2a, "oidc:ir2:" + id, r2, ActorKind.HUMAN, "ACTIVE");
        org.createActor(conn, runId, r3a, "oidc:ir3:" + id, r3, ActorKind.HUMAN, "ACTIVE");

        OwnerType ownerType = "AC02".equals(code) ? OwnerType.COMPANY : OwnerType.INDIVIDUAL;
        String termsJson = TemplateTerms.currentAccount(
                ownerType, true, Set.of(),
                "Simulated ORG-1 " + code + " (" + book + ")",
                "محاكاة ORG-1 " + code + " (" + book + ")",
                List.of("BRANCH", "WEB", "MOBILE")).toJson();
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO products.template_version
                    (run, id, code, revision, book, terms, rule, valid_from, valid_to, status, actor, correlation)
                VALUES (?, ?, ?, 1, ?, ?::jsonb, ?, ?, NULL, 'DRAFT', ?, ?)
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, id);
            ps.setString(3, code);
            ps.setString(4, book.name());
            ps.setString(5, termsJson);
            ps.setString(6, rule);
            ps.setDate(7, Date.valueOf(validFrom));
            ps.setObject(8, actor);
            ps.setObject(9, corr);
            ps.executeUpdate();
        }
        insertReview(conn, runId, id, "RISK", r1, r1a, corr);
        insertReview(conn, runId, id, "FINANCE", r2, r2a, corr);
        if (book == Book.ISL) {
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
            String ref, UUID personId, UUID companyId, String status, LocalDate closed,
            UUID actor, UUID corr) throws SQLException {
        UUID accountId = UUID.randomUUID();
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO accounts.account
                    (run, id, reference, branch, book, currency, template, status, opened, closed, actor, correlation)
                VALUES (?, ?, ?, ?, ?, 'EGP', ?, 'ACTIVE', ?, NULL, ?, ?)
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, accountId);
            ps.setString(3, ref);
            ps.setObject(4, branchId);
            ps.setString(5, book.name());
            ps.setObject(6, templateId);
            ps.setDate(7, Date.valueOf(START_DATE));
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
            ps.setObject(3, accountId);
            ps.setObject(4, personId);
            ps.setObject(5, companyId);
            ps.setTimestamp(6, java.sql.Timestamp.from(SEED_INSTANT));
            ps.setObject(7, actor);
            ps.setObject(8, corr);
            ps.executeUpdate();
        }
        PositionService.createPosition(conn, runId, accountId, book, 0L, null, actor, corr);
        if ("CLOSED".equals(status)) {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE accounts.account
                    SET status = 'CLOSED', closed = ?, version = version + 1, updated_at = now()
                    WHERE run = ? AND id = ?
                    """)) {
                ps.setDate(1, Date.valueOf(closed != null ? closed : START_DATE));
                ps.setObject(2, runId);
                ps.setObject(3, accountId);
                ps.executeUpdate();
            }
        }
        return accountId;
    }

    private static void grantInst(
            AccessService access, Connection conn, UUID runId, UUID personId,
            String role, String action, String purpose, Instant eff, UUID issuer, UUID reviewer, UUID corr) throws SQLException {
        grantWithCompany(access, conn, runId, personId, role, action, purpose, eff, issuer, reviewer, corr, null);
    }

    private static void grantWithCompany(
            AccessService access, Connection conn, UUID runId, UUID personId,
            String role, String action, String purpose, Instant eff, UUID issuer, UUID reviewer, UUID corr, UUID company) throws SQLException {
        access.issueRoleGrant(conn, new RoleGrantSpec(
                runId, UUID.randomUUID(), personId, role, action, purpose, AccessPolicy.POLICY_ORG_1,
                GrantEffect.ALLOW, ScopeKind.INSTITUTION, null, null, null, null, null,
                false, null, eff, null, issuer, reviewer, corr, company));
    }

    private static void grantBranch(
            AccessService access, Connection conn, UUID runId, UUID personId,
            String role, String action, String purpose, UUID branchId, Instant eff, UUID issuer, UUID reviewer, UUID corr) throws SQLException {
        access.issueRoleGrant(conn, new RoleGrantSpec(
                runId, UUID.randomUUID(), personId, role, action, purpose, AccessPolicy.POLICY_ORG_1,
                GrantEffect.ALLOW, ScopeKind.BRANCH, branchId, null, null, null, null,
                false, null, eff, null, issuer, reviewer, corr, null));
    }

    private static void grantAccount(
            AccessService access, Connection conn, UUID runId, UUID personId,
            String role, String action, String purpose, UUID accountId,
            Long perTx, Long dailyCap, Instant eff, UUID issuer, UUID reviewer, UUID corr) throws SQLException {
        access.issueRoleGrant(conn, new RoleGrantSpec(
                runId, UUID.randomUUID(), personId, role, action, purpose, AccessPolicy.POLICY_ORG_1,
                GrantEffect.ALLOW, ScopeKind.ACCOUNT, null, null, accountId, perTx, dailyCap,
                false, null, eff, null, issuer, reviewer, corr, null));
    }

    private static String reqSub(JsonNode subjects, String key) {
        String s = subjects.path(key).path("subject").asText("");
        if (s.isBlank()) throw new IllegalArgumentException("Missing subject for " + key);
        return s;
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String requireEnv(String name) {
        String val = System.getenv(name);
        if (val == null || val.isBlank()) throw new IllegalStateException("Missing env " + name);
        return val;
    }
}
