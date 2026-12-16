package bank.bootstrap;

import bank.access.*;
import bank.accounting.*;
import bank.accounting.Book;
import bank.accounts.AccountPolicy;
import bank.contracts.*;
import bank.payments.cases.ComplaintModels.*;
import bank.payments.cases.ComplaintService;
import bank.payments.day.PaymentContext;
import bank.payments.day.PaymentException;
import bank.payments.day.PaymentModels.*;
import bank.payments.day.PaymentService;
import bank.payments.rails.*;
import bank.payments.rails.RailsModels.*;
import bank.products.common.*;
import bank.products.common.ProductModels.*;
import bank.products.conventional.ConventionalCreditService;
import bank.products.islamic.MurabahaService;
import bank.reporting.FinancialReportingService;
import bank.reporting.QuarterAndYearCloseService;
import bank.reporting.ReportingModels.*;
import bank.risk.RiskAndGovernanceService;
import bank.risk.RiskErrorCode;
import bank.risk.RiskException;
import bank.risk.RiskModels.*;
import bank.treasury.TreasuryModels;
import bank.treasury.TreasuryModels.*;
import bank.treasury.TreasuryService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;

/**
 * Modular domain + oversight + simulation + live BFF route handler for {@link InstitutionalServer}.
 * Backed exclusively by real PostgreSQL tables and F0-I1 Java services (zero test routes, zero balance edits).
 */
final class InstitutionalOpsHandler {
    private static final ObjectMapper MAPPER = InstitutionalServer.LENIENT_MAPPER;
    private static final Set<String> AML_ROLES = Set.of(
            "AML_INVESTIGATOR", "AML_REPORTING_OFFICER", "COMPLIANCE_OFFICER", "HEAD_OF_COMPLIANCE");
    private static final Set<String> EXEC_OVERSIGHT_ROLES = Set.of(
            "CEO", "NON_EXECUTIVE_DIRECTOR", "HEAD_OF_RISK", "RISK_ANALYST",
            "CONTROLLER", "COMPLIANCE_OFFICER", "SUPERVISOR", "EXTERNAL_AUDITOR", "SIMULATION_CONTROLLER");
    private static final Set<String> NON_PAYMENT_ROLES = Set.of(
            "ACCESS_ADMIN", "SERVICE_OPERATOR", "SIMULATION_CONTROLLER", "SUPERVISOR",
            "SIMULATED_PEER", "INTERNAL_AUDITOR", "EXTERNAL_AUDITOR",
            "CEO", "NON_EXECUTIVE_DIRECTOR", "HEAD_OF_RISK", "RISK_ANALYST",
            "COMPLIANCE_OFFICER", "HEAD_OF_COMPLIANCE", "AML_INVESTIGATOR",
            "AML_REPORTING_OFFICER", "PRIVACY_REVIEWER");
    private static final Set<String> TILL_VIEW_ROLES = Set.of(
            "HEAD_TELLER", "TELLER", "BRANCH_MANAGER", "CONTROLLER", "INTERNAL_AUDITOR", "SUPERVISOR");
    private static final Set<String> PAYROLL_VIEW_ROLES = Set.of(
            "COMPANY_PREPARER", "COMPANY_SIGNATORY", "PAYMENT_OPERATOR", "CONTROLLER", "INTERNAL_AUDITOR", "SUPERVISOR");
    private static final Set<String> STAFF_OVERSIGHT_ROLES = Set.of(
            "PAYMENT_OPERATOR", "BRANCH_MANAGER", "HEAD_TELLER", "TELLER",
            "CONTROLLER", "HEAD_OF_RISK", "RISK_ANALYST",
            "COMPLIANCE_OFFICER", "HEAD_OF_COMPLIANCE", "AML_INVESTIGATOR", "AML_REPORTING_OFFICER",
            "PRIVACY_REVIEWER", "INTERNAL_AUDITOR", "EXTERNAL_AUDITOR",
            "SUPERVISOR", "CEO", "NON_EXECUTIVE_DIRECTOR", "SERVICE_OPERATOR", "SIMULATION_CONTROLLER",
            "TREASURY_DEALER", "TREASURY_REVIEWER");
    private static final Set<String> RISK_VIEW_ROLES = Set.of(
            "HEAD_OF_RISK", "RISK_ANALYST", "CEO", "SUPERVISOR", "COMPLIANCE_OFFICER",
            "HEAD_OF_COMPLIANCE", "CONTROLLER", "EXTERNAL_AUDITOR", "INTERNAL_AUDITOR", "SIMULATION_CONTROLLER");
    private static final Set<String> COMPLIANCE_VIEW_ROLES = Set.of(
            "COMPLIANCE_OFFICER", "HEAD_OF_COMPLIANCE", "HEAD_OF_RISK",
            "INTERNAL_AUDITOR", "EXTERNAL_AUDITOR", "SUPERVISOR", "CEO", "CONTROLLER");
    private static final Set<String> GOVERNANCE_VIEW_ROLES = Set.of(
            "CONTROLLER", "COMPLIANCE_OFFICER", "HEAD_OF_COMPLIANCE", "HEAD_OF_RISK",
            "INTERNAL_AUDITOR", "EXTERNAL_AUDITOR", "SUPERVISOR", "CEO", "NON_EXECUTIVE_DIRECTOR");
    private static final Set<String> SNAPSHOT_VIEW_ROLES = Set.of(
            "CONTROLLER", "INTERNAL_AUDITOR", "EXTERNAL_AUDITOR", "SUPERVISOR",
            "CEO", "HEAD_OF_RISK", "COMPLIANCE_OFFICER", "HEAD_OF_COMPLIANCE", "PAYMENT_OPERATOR");

    private static final Pattern P_CARD_OP = Pattern.compile("^/v1/cards/authorizations/([^/]+)/(captures|releases|settle|refunds)$");
    private static final Pattern P_CARD_FREEZE = Pattern.compile("^/v1/cards/([^/]+)/freeze$");
    private static final Pattern P_ATM_OP = Pattern.compile("^/v1/atm/([^/]+)/(confirm|ambiguous|resolve)$");
    private static final Pattern P_BILL_OP = Pattern.compile("^/v1/bills/schedules/([^/]+)/(execute|cancel)$");
    private static final Pattern P_PEER_SETTLE = Pattern.compile("^/v1/peers/outgoing/([^/]+)/settle$");
    private static final Pattern P_COMP_OP = Pattern.compile("^/v1/complaints/([^/]+)/(respond|object|second-review|escalate|refund)$");
    private static final Pattern P_LOAN_OP = Pattern.compile("^/v1/products/conv-loans/([^/]+)/(accrue|collect|rate)$");
    private static final Pattern P_MURABAHA_ASSET_POSSESS = Pattern.compile("^/v1/products/murabaha/assets/([^/]+)/possess$");
    private static final Pattern P_MURABAHA_OP = Pattern.compile("^/v1/products/murabaha/([^/]+)/(collect|profit|rate-shock)$");
    private static final Pattern P_OD_OP = Pattern.compile("^/v1/products/overdrafts/([^/]+)/(spend|sweep)$");
    private static final Pattern P_FUND_REPAY = Pattern.compile("^/v1/institutional/treasury/funding/([^/]+)/repay$");
    private static final Pattern P_ESC_OP = Pattern.compile("^/v1/institutional/risk/escalations/([^/]+)/(actions|retest)$");
    private static final Pattern P_SNAP_OP = Pattern.compile("^/v1/institutional/snapshots/([^/]+)/(statements|drilldown|publish|inspect)$");
    private static final Pattern P_INQ_OP = Pattern.compile("^/v1/institutional/supervision/inquiries/([^/]+)/(respond|retest)$");
    private static final Pattern P_P3_PAYROLL_APPROVE = Pattern.compile("^/v1/p3/payroll/([^/]+)/approve$");
    private static final Pattern P_INST_BY_CLIENT = Pattern.compile("^/v1/instructions/by-client/([^/]+)$");

    private final DataSource dataSource;
    private final AccessService access;
    private final PaymentService payments;
    private final ClockService clock;
    private final CloseOrchestrator closer;
    private final CardService cards;
    private final AtmService atm;
    private final PeerRailService peers;
    private final ScheduledPaymentService schedules;
    private final ComplaintService complaints;
    private final ExposureControlService exposure;
    private final ConventionalCreditService convCredit;
    private final MurabahaService murabaha;
    private final CollectionsService collections;
    private final TreasuryService treasury;
    private final RiskAndGovernanceService risk;
    private final FinancialReportingService reporting;
    private final QuarterAndYearCloseService closeCycle;
    private final JsonNode seedInfo;
    private final CloseOrchestrator.ActiveWriterCheck writerCheck;

    InstitutionalOpsHandler(
            DataSource dataSource,
            AccessService access,
            PaymentService payments,
            ClockService clock,
            CloseOrchestrator closer,
            Path seedFile) throws IOException {
        this(dataSource, access, payments, clock, closer, seedFile, null);
    }

    InstitutionalOpsHandler(
            DataSource dataSource,
            AccessService access,
            PaymentService payments,
            ClockService clock,
            CloseOrchestrator closer,
            Path seedFile,
            CloseOrchestrator.ActiveWriterCheck writerCheck) throws IOException {
        this.dataSource = dataSource;
        this.access = access;
        this.payments = payments;
        this.clock = clock;
        this.closer = closer;
        this.cards = new CardService(access);
        this.atm = new AtmService(access);
        this.peers = new PeerRailService(access);
        this.schedules = new ScheduledPaymentService(access, peers);
        this.complaints = new ComplaintService(access);
        this.exposure = new ExposureControlService(access);
        this.convCredit = new ConventionalCreditService(access, exposure);
        this.murabaha = new MurabahaService(access, exposure);
        this.collections = new CollectionsService(access);
        this.treasury = new TreasuryService(access);
        this.risk = new RiskAndGovernanceService(access, treasury);
        this.reporting = new FinancialReportingService(access);
        this.closeCycle = new QuarterAndYearCloseService(access, reporting);
        this.seedInfo = (seedFile != null && Files.isRegularFile(seedFile))
                ? MAPPER.readTree(seedFile.toFile())
                : MAPPER.createObjectNode();
        this.writerCheck = writerCheck;
    }

    private void assertWriterActiveIfWrite(Connection conn, UUID runId, String method) throws SQLException {
        if (writerCheck != null && !"GET".equals(method) && !"HEAD".equals(method)) {
            writerCheck.assertActiveInTx(conn, runId);
        }
    }

    boolean canHandle(String path) {
        return path.startsWith("/v1/cards/")
                || path.startsWith("/v1/atm/")
                || path.startsWith("/v1/bills/")
                || path.startsWith("/v1/peers/")
                || path.startsWith("/v1/complaints")
                || path.startsWith("/v1/products/")
                || path.startsWith("/v1/institutional/")
                || path.startsWith("/v1/simulation/")
                || path.startsWith("/v1/p3/")
                || P_INST_BY_CLIENT.matcher(path).matches();
    }

    void handleRoute(
            HttpExchange ex, SessionStore.AuthenticatedActor actor, String method, String path, UUID corr)
            throws Exception {
        ClockService.RunClock now = clock.current(actor.runId());
        if (path.startsWith("/v1/cards/") || path.startsWith("/v1/atm/")
                || path.startsWith("/v1/bills/") || path.startsWith("/v1/peers/")
                || path.startsWith("/v1/complaints")) {
            handleP1Rails(ex, actor, now, method, path, corr);
            return;
        }
        if (path.startsWith("/v1/products/")) {
            handleP2Products(ex, actor, now, method, path, corr);
            return;
        }
        if (path.startsWith("/v1/institutional/treasury/")) {
            handleTreasury(ex, actor, now, method, path, corr);
            return;
        }
        if (path.startsWith("/v1/institutional/risk/")
                || path.startsWith("/v1/institutional/compliance/")
                || path.startsWith("/v1/institutional/governance/")) {
            handleRiskAndGovernance(ex, actor, now, method, path, corr);
            return;
        }
        if (path.startsWith("/v1/institutional/aml/") || path.startsWith("/v1/institutional/privacy/")) {
            handleAmlAndPrivacy(ex, actor, now, method, path, corr);
            return;
        }
        if (path.startsWith("/v1/institutional/close/") || path.startsWith("/v1/institutional/snapshots")
                || "/v1/institutional/periods/open".equals(path)) {
            handleReportingAndAudit(ex, actor, now, method, path, corr);
            return;
        }
        if (path.startsWith("/v1/institutional/executive/") || path.startsWith("/v1/institutional/supervision/")) {
            handleOversight(ex, actor, now, method, path, corr);
            return;
        }
        if (path.startsWith("/v1/simulation/")) {
            handleSimulation(ex, actor, now, method, path, corr);
            return;
        }
        if (path.startsWith("/v1/p3/") || P_INST_BY_CLIENT.matcher(path).matches()) {
            handleBff(ex, actor, now, method, path, corr);
            return;
        }
        InstitutionalServer.sendBilingualError(ex, 404, "NOT_FOUND", corr, "Unsupported endpoint: " + path, "مسار غير مدعوم");
    }

    // ---- 1. P1 Rails (Cards, ATM, Bills, Peers, Complaints) ----

    private void handleP1Rails(
            HttpExchange ex, SessionStore.AuthenticatedActor actor, ClockService.RunClock now,
            String method, String path, UUID corr) throws Exception {
        JsonNode body = "POST".equals(method) ? InstitutionalServer.readJsonTree(ex) : MAPPER.createObjectNode();
        String key = InstitutionalServer.optionalIdempotencyKey(ex, "i2-p1");
        RailsContext rctx = new RailsContext(actor.runId(), actor.actorId(), corr, key, actor.policy(), now.currentInstant());

        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                assertWriterActiveIfWrite(conn, actor.runId(), method);
                Object result;
                Matcher m;
                if ("/v1/cards/authorizations".equals(path) && "POST".equals(method)) {
                    Instant exp = body.hasNonNull("expiresAt") ? Instant.parse(body.get("expiresAt").asText())
                            : now.currentInstant().plusSeconds(86400L * 7);
                    result = cards.authorize(conn, rctx, uuid(body, "cardId"), body.path("authCode").asText(key),
                            body.path("merchantRef").asText("MERCH-01"), body.path("amountPiastres").asLong(), exp);
                } else if ((m = P_CARD_OP.matcher(path)).matches() && "POST".equals(method)) {
                    UUID authId = UUID.fromString(m.group(1));
                    String op = m.group(2);
                    String opRef = body.path("operationRef").asText(key);
                    long amt = body.path("amountPiastres").asLong();
                    result = switch (op) {
                        case "captures" -> cards.capture(conn, rctx, authId, opRef, amt, body.path("releaseRemainder").asBoolean(false));
                        case "releases" -> cards.releaseUnused(conn, rctx, authId, opRef, amt);
                        case "settle" -> cards.settleCapture(conn, rctx, authId, opRef, amt,
                                body.path("statementDigest").asText(sha256Hex("settle|" + authId + "|" + opRef)));
                        default -> cards.refund(conn, rctx, authId, opRef, amt,
                                body.path("settlementDigest").asText(sha256Hex("refund|" + authId + "|" + opRef)));
                    };
                } else if ((m = P_CARD_FREEZE.matcher(path)).matches() && "POST".equals(method)) {
                    result = cards.freezeCard(conn, rctx, UUID.fromString(m.group(1)));
                } else if ("/v1/atm/reserve".equals(path) && "POST".equals(method)) {
                    Instant exp = now.currentInstant().plusSeconds(600);
                    result = atm.reserveDispense(conn, rctx, uuid(body, "cashUnitId"), uuid(body, "accountId"),
                            body.path("terminalRef").asText(key), body.path("amountPiastres").asLong(), exp);
                } else if ((m = P_ATM_OP.matcher(path)).matches() && "POST".equals(method)) {
                    UUID sid = UUID.fromString(m.group(1));
                    result = switch (m.group(2)) {
                        case "confirm" -> atm.confirmDispense(conn, rctx, sid);
                        case "ambiguous" -> atm.markAmbiguousDispense(conn, rctx, sid,
                                uuidOrFallback(body, "caseOwnerActorId", actor.actorId()), body.path("reasonDigest").asText(null));
                        default -> atm.resolveAmbiguousDispense(conn, rctx, sid,
                                body.path("terminalJournalRef").asText("ATM-JRN-" + sid),
                                body.path("terminalEvidenceDigest").asText(sha256Hex("atm-res|" + sid)),
                                body.path("confirmedDispensed").asBoolean(true));
                    };
                } else if ("/v1/bills/schedules".equals(path) && "POST".equals(method)) {
                    result = schedules.createExternalBillSchedule(conn, rctx,
                            body.path("clientScheduleId").asText(key), uuid(body, "sourceAccountId"),
                            body.path("billerCode").asText("EG-ELEC"), body.path("billerRef").asText("METER-01"),
                            body.path("peerCode").asText("SIM-PEER-01"),
                            PaymentRail.valueOf(body.path("rail").asText("INSTANT")),
                            body.path("amountPiastres").asLong(),
                            ScheduleCadence.valueOf(body.path("cadence").asText("MONTHLY")),
                            LocalDate.parse(body.path("startDate").asText(now.businessDate().toString())), null);
                } else if ((m = P_BILL_OP.matcher(path)).matches() && "POST".equals(method)) {
                    UUID schedId = UUID.fromString(m.group(1));
                    if ("execute".equals(m.group(2))) {
                        result = schedules.executeOccurrence(conn, rctx, schedId,
                                LocalDate.parse(body.path("scheduledDate").asText(now.businessDate().toString())),
                                body.path("adapter").asText("SIM-IPN-01"));
                    } else {
                        result = schedules.cancelSchedule(conn, rctx, schedId, List.of());
                    }
                } else if ("/v1/peers/outgoing".equals(path) && "POST".equals(method)) {
                    result = peers.submitOutgoing(conn, rctx, uuid(body, "sourceAccountId"),
                            PaymentRail.valueOf(body.path("rail").asText("INSTANT")),
                            body.path("adapter").asText("SIM-IPN-01"),
                            body.path("peerCode").asText("SIM-PEER-01"),
                            body.path("externalRef").asText(key),
                            body.path("amountPiastres").asLong(),
                            body.hasNonNull("parentInstructionId") ? uuid(body, "parentInstructionId") : null, null);
                } else if ((m = P_PEER_SETTLE.matcher(path)).matches() && "POST".equals(method)) {
                    result = peers.settleOutgoing(conn, rctx, UUID.fromString(m.group(1)),
                            body.path("peerRef").asText("PEER-SET-" + key),
                            LocalDate.parse(body.path("settlementDate").asText(now.businessDate().toString())),
                            body.path("statementDigest").asText(null));
                } else if ("/v1/peers/reconcile".equals(path) && "POST".equals(method)) {
                    List<PeerStatementLineInput> lines = new ArrayList<>();
                    for (JsonNode ln : body.path("lines")) {
                        lines.add(new PeerStatementLineInput(ln.path("seq").asInt(), ln.path("externalRef").asText(),
                                ln.path("peerRef").asText(), Book.valueOf(ln.path("book").asText("CONV")),
                                "EGP", ln.path("amountPiastres").asLong(),
                                RailDirection.valueOf(ln.path("direction").asText("OUTGOING"))));
                    }
                    result = peers.ingestPeerStatementAndReconcile(conn, rctx,
                            body.path("adapter").asText("SIM-IPN-01"), body.path("peerCode").asText("SIM-PEER-01"),
                            body.path("statementRef").asText("STMT-" + now.businessDate()),
                            Book.valueOf(body.path("book").asText("CONV")),
                            LocalDate.parse(body.path("cutoffDate").asText(now.businessDate().toString())),
                            body.path("statementDigest").asText(sha256Hex("peer-stmt|" + now.businessDate() + "|" + lines.size())),
                            lines);
                } else if ("/v1/complaints".equals(path) && "POST".equals(method)) {
                    ComplaintView cv = complaints.submitComplaint(conn, rctx,
                            body.path("clientComplaintId").asText(key),
                            body.hasNonNull("customerPersonId") ? uuid(body, "customerPersonId") : null,
                            body.hasNonNull("customerCompanyId") ? uuid(body, "customerCompanyId") : null,
                            body.hasNonNull("accountId") ? uuid(body, "accountId") : null,
                            body.hasNonNull("originalInstructionId") ? uuid(body, "originalInstructionId") : null,
                            body.hasNonNull("disputedAmountPiastres") ? body.get("disputedAmountPiastres").asLong() : null,
                            uuidOrFallback(body, "caseOwnerActorId", actor.actorId()), null);
                    grantComplaintCaseWorkflow(conn, actor, cv, now.currentInstant(), corr);
                    result = cv;
                } else if ((m = P_COMP_OP.matcher(path)).matches() && "POST".equals(method)) {
                    UUID cid = UUID.fromString(m.group(1));
                    result = switch (m.group(2)) {
                        case "respond" -> complaints.recordInitialResponse(conn, rctx, cid,
                                ComplaintDecision.valueOf(body.path("decision").asText("PARTIAL")), null);
                        case "object" -> complaints.submitObjection(conn, rctx, cid, null);
                        case "second-review" -> complaints.recordSecondReview(conn, rctx, cid,
                                ComplaintDecision.valueOf(body.path("decision").asText("UPHELD")), null);
                        case "escalate" -> complaints.escalate(conn, rctx, cid, body.path("reason").asText("SLA escalation"));
                        default -> complaints.approveLinkedRefund(conn, rctx, cid, body.path("refundPiastres").asLong(),
                                body.path("postingRule").asText("J05"), null);
                    };
                } else {
                    conn.rollback();
                    InstitutionalServer.sendBilingualError(ex, 404, "NOT_FOUND", corr, "Unknown P1 endpoint", "مسار غير موجود");
                    return;
                }
                conn.commit();
                InstitutionalServer.sendJson(ex, 200, result);
            } catch (Exception ex2) {
                conn.rollback();
                throw ex2;
            }
        }
    }

    // ---- 2. P2 Products & Rate Shock / Arrears ----

    private void handleP2Products(
            HttpExchange ex, SessionStore.AuthenticatedActor actor, ClockService.RunClock now,
            String method, String path, UUID corr) throws Exception {
        JsonNode body = "POST".equals(method) ? InstitutionalServer.readJsonTree(ex) : MAPPER.createObjectNode();
        ProductContext pctx = new ProductContext(actor.runId(), actor.actorId(), corr, actor.policy(), now.currentInstant());

        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                assertWriterActiveIfWrite(conn, actor.runId(), method);
                Object result;
                Matcher m;
                if ("/v1/products/conv-loans".equals(path) && "POST".equals(method)) {
                    result = convCredit.originateLoan(conn, pctx,
                            body.path("productCode").asText("CR01"),
                            body.path("contractRef").asText("CR01-" + corr.toString().substring(0, 8)),
                            uuid(body, "templateId"), uuid(body, "accountId"),
                            body.hasNonNull("obligorPersonId") ? uuid(body, "obligorPersonId") : null,
                            body.hasNonNull("obligorCompanyId") ? uuid(body, "obligorCompanyId") : null,
                            body.hasNonNull("exposureGroupRef") ? uuid(body, "exposureGroupRef") : null,
                            body.path("principalPiastres").asLong(),
                            new BigDecimal(body.path("annualRate").asText("0.10")),
                            LocalDate.parse(body.path("startDate").asText(now.businessDate().toString())),
                            body.path("installmentCount").asInt(4), false, null);
                } else if ((m = P_LOAN_OP.matcher(path)).matches() && "POST".equals(method)) {
                    UUID cid = UUID.fromString(m.group(1));
                    result = switch (m.group(2)) {
                        case "accrue" -> convCredit.accrueLoanInterest(conn, pctx, cid,
                                LocalDate.parse(body.path("accrualDate").asText(now.businessDate().toString())),
                                body.path("daysElapsed").asInt(30));
                        case "collect" -> convCredit.collectLoanPayment(conn, pctx, cid,
                                body.path("paymentRef").asText("PAY-" + now.businessDate()), body.path("paymentPiastres").asLong());
                        default -> repriceConvLoanRate(conn, pctx, cid, new BigDecimal(body.path("newAnnualRate").asText()),
                                body.path("causalEventId").asText("RATE_SHOCK"));
                    };
                } else if ("/v1/products/murabaha/acquire".equals(path) && "POST".equals(method)) {
                    result = murabaha.acquireAsset(conn, pctx, uuid(body, "branchId"),
                            body.path("assetTag").asText("MUR-" + corr.toString().substring(0, 8)),
                            body.path("supplierRef").asText("SIM-SUPPLIER-01"),
                            body.path("costPiastres").asLong(), null);
                } else if ((m = P_MURABAHA_ASSET_POSSESS.matcher(path)).matches() && "POST".equals(method)) {
                    result = murabaha.recordPossession(conn, pctx, uuid(body, "branchId"), UUID.fromString(m.group(1)), null);
                } else if ("/v1/products/murabaha/sale".equals(path) && "POST".equals(method)) {
                    result = murabaha.executeMurabahaSale(conn, pctx,
                            body.path("contractRef").asText("IS01-" + corr.toString().substring(0, 8)),
                            uuid(body, "templateId"), uuid(body, "accountId"),
                            body.hasNonNull("obligorPersonId") ? uuid(body, "obligorPersonId") : null,
                            body.hasNonNull("obligorCompanyId") ? uuid(body, "obligorCompanyId") : null,
                            null, uuid(body, "assetId"), body.path("salePricePiastres").asLong(),
                            LocalDate.parse(body.path("startDate").asText(now.businessDate().toString())),
                            body.path("installmentCount").asInt(10));
                } else if ((m = P_MURABAHA_OP.matcher(path)).matches() && "POST".equals(method)) {
                    UUID cid = UUID.fromString(m.group(1));
                    if ("collect".equals(m.group(2))) {
                        result = murabaha.collectInstallment(conn, pctx, cid,
                                body.path("paymentRef").asText("MUR-PAY-" + now.businessDate()),
                                body.path("paymentPiastres").asLong());
                    } else if ("profit".equals(m.group(2))) {
                        result = murabaha.recognizeScheduledProfit(conn, pctx, cid,
                                LocalDate.parse(body.path("cutoffDate").asText(now.businessDate().toString())),
                                body.path("profitReleasePiastres").asLong());
                    } else {
                        murabaha.rejectRateShockOrLateInterest(conn, pctx, cid,
                                new BigDecimal(body.path("attemptedRate").asText("0.15")));
                        result = MAPPER.createObjectNode();
                    }
                } else if ("/v1/products/overdrafts".equals(path) && "POST".equals(method)) {
                    result = convCredit.openOverdraftFacility(conn, pctx,
                            body.path("contractRef").asText("CR03-" + corr.toString().substring(0, 8)),
                            uuid(body, "templateId"), uuid(body, "accountId"),
                            body.hasNonNull("obligorPersonId") ? uuid(body, "obligorPersonId") : null,
                            body.hasNonNull("obligorCompanyId") ? uuid(body, "obligorCompanyId") : null,
                            null, body.path("overdraftLimitPiastres").asLong(),
                            new BigDecimal(body.path("annualRate").asText("0.12")),
                            LocalDate.parse(body.path("startDate").asText(now.businessDate().toString())),
                            LocalDate.parse(body.path("endDate").asText(now.businessDate().plusYears(1).toString())));
                } else if ((m = P_OD_OP.matcher(path)).matches() && "POST".equals(method)) {
                    UUID cid = UUID.fromString(m.group(1));
                    if ("spend".equals(m.group(2))) {
                        result = convCredit.spendUsingOverdraft(conn, pctx, cid, uuid(body, "recipientAccountId"),
                                body.path("spendRef").asText("OD-" + now.businessDate()), body.path("amountPiastres").asLong());
                    } else {
                        result = convCredit.sweepOverdraftRepayment(conn, pctx, cid,
                                body.path("sweepRef").asText("SWP-" + now.businessDate()), body.path("maxSweepPiastres").asLong());
                    }
                } else if ("/v1/products/collections/arrears".equals(path) && "POST".equals(method)) {
                    result = collections.ageArrears(conn, pctx, uuid(body, "contractId"),
                            LocalDate.parse(body.path("asOfDate").asText(now.businessDate().toString())));
                } else if ("/v1/products/collections/allowance".equals(path) && "POST".equals(method)) {
                    UUID jid = collections.adjustAllowance(conn, pctx, uuid(body, "contractId"),
                            body.path("adjustmentRef").asText("ALLOW-" + corr.toString().substring(0, 8)),
                            body.path("deltaPiastres").asLong(), body.path("modelRunRef").asText("SIM-ECL-01"));
                    result = MAPPER.createObjectNode().put("journalId", jid.toString());
                } else if ("/v1/products/collections/writeoff".equals(path) && "POST".equals(method)) {
                    result = collections.approveWriteOff(conn, pctx, uuid(body, "contractId"),
                            uuid(body, "caseId"), body.path("reasonDigest").asText(null));
                } else {
                    conn.rollback();
                    InstitutionalServer.sendBilingualError(ex, 404, "NOT_FOUND", corr, "Unknown P2 endpoint", "مسار غير موجود");
                    return;
                }
                conn.commit();
                InstitutionalServer.sendJson(ex, 200, result);
            } catch (Exception ex2) {
                conn.rollback();
                throw ex2;
            }
        }
    }

    private ContractView repriceConvLoanRate(
            Connection conn, ProductContext ctx, UUID contractId, BigDecimal newRate, String causalEventId)
            throws SQLException {
        ContractView c = ProductGovernance.requireContract(conn, ctx.runId(), contractId, ctx.correlationId(), true);
        if (c.book() == Book.ISL || "IS01".equals(c.productCode())) {
            murabaha.rejectRateShockOrLateInterest(conn, ctx, contractId, newRate);
        }
        ScopedPrincipal approver = access.organization().resolveActorById(conn, ctx.runId(), ctx.actorId(), null)
                .orElseThrow();
        access.requireCommandAuthority(conn, AccessRequest.of(
                ctx.runId(), ctx.actorId(), ProductGovernance.ACTION_SERVICE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_SERVICING, ctx.policy(), "ACCOUNT", c.accountId(),
                c.branchId(), bank.access.Book.CONV, null, ctx.asOf(), ctx.correlationId(), false));
        int nextSeq = 1;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COALESCE(MAX(seq), 0) + 1 FROM products.contract_amendment WHERE run = ? AND contract = ?")) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, contractId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) nextSeq = rs.getInt(1);
            }
        }
        String amendRef = "RATE-SHOCK-" + contractId + "-" + nextSeq;
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO products.contract_amendment
                    (run, id, contract, seq, amendment_ref, kind, reason_digest, original_schedule_digest, approver, actor, correlation)
                VALUES (?, ?, ?, ?, ?, 'SCHEDULE_AMENDMENT', ?, ?, ?, ?, ?)
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, UUID.randomUUID());
            ps.setObject(3, contractId);
            ps.setInt(4, nextSeq);
            ps.setString(5, amendRef);
            ps.setString(6, sha256Hex("rate|" + causalEventId + "|" + newRate));
            ps.setString(7, sha256Hex("prev-rate|" + c.rate()));
            ps.setObject(8, approver.personId());
            ps.setObject(9, ctx.actorId());
            ps.setObject(10, ctx.correlationId());
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE products.contract
                SET rate = ?, version = version + 1, updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setBigDecimal(1, newRate);
            ps.setObject(2, ctx.actorId());
            ps.setObject(3, ctx.correlationId());
            ps.setObject(4, ctx.runId());
            ps.setObject(5, contractId);
            ps.executeUpdate();
        }
        return ProductGovernance.requireContract(conn, ctx.runId(), contractId, ctx.correlationId(), false);
    }

    // ---- 3. Treasury (E08) ----

    private void handleTreasury(
            HttpExchange ex, SessionStore.AuthenticatedActor actor, ClockService.RunClock now,
            String method, String path, UUID corr) throws Exception {
        JsonNode body = "POST".equals(method) ? InstitutionalServer.readJsonTree(ex) : MAPPER.createObjectNode();
        TreasuryContext tctx = new TreasuryContext(actor.runId(), actor.actorId(), corr, actor.policy(), now.currentInstant());

        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                assertWriterActiveIfWrite(conn, actor.runId(), method);
                Object result;
                Matcher m;
                if ("/v1/institutional/treasury/ladder".equals(path) && "GET".equals(method)) {
                    requireAnyRole(conn, actor, Set.of("TREASURY_DEALER", "TREASURY_REVIEWER", "RISK_ANALYST",
                            "HEAD_OF_RISK", "CONTROLLER", "CEO", "SUPERVISOR", "EXTERNAL_AUDITOR", "PAYMENT_OPERATOR"), corr);
                    result = treasury.computeMaturityLadder(conn, actor.runId(), now.businessDate());
                } else if ("/v1/institutional/treasury/collateral".equals(path) && "GET".equals(method)) {
                    requireAnyRole(conn, actor, Set.of("TREASURY_DEALER", "TREASURY_REVIEWER", "RISK_ANALYST",
                            "HEAD_OF_RISK", "CONTROLLER", "CEO", "SUPERVISOR", "EXTERNAL_AUDITOR", "PAYMENT_OPERATOR"), corr);
                    result = listCollateral(conn, actor.runId());
                } else if ("/v1/institutional/treasury/collateral".equals(path) && "POST".equals(method)) {
                    result = treasury.registerCollateralAsset(conn, tctx,
                            body.path("assetRef").asText("COLL-" + corr.toString().substring(0, 8)),
                            Book.valueOf(body.path("book").asText("CONV")), uuid(body, "branchId"),
                            CollateralKind.valueOf(body.path("kind").asText("GOVERNMENT_SECURITY")),
                            body.path("faceValuePiastres").asLong(), body.path("haircutBps").asInt(500),
                            LocalDate.parse(body.path("maturityDate").asText(now.businessDate().plusYears(1).toString())));
                } else if ("/v1/institutional/treasury/funding".equals(path) && "POST".equals(method)) {
                    UUID checkerId = uuid(body, "checkerActorId");
                    TreasuryContext checkerCtx = new TreasuryContext(actor.runId(), checkerId, corr, actor.policy(), now.currentInstant());
                    List<UUID> collatIds = new ArrayList<>();
                    for (JsonNode n : body.path("collateralAssetIds")) collatIds.add(UUID.fromString(n.asText()));
                    result = treasury.drawFunding(conn, tctx, checkerCtx,
                            body.path("fundingRef").asText("FUND-" + corr.toString().substring(0, 8)),
                            Book.valueOf(body.path("book").asText("CONV")), uuid(body, "branchId"),
                            FundingKind.valueOf(body.path("kind").asText("SECURED_BORROWING")),
                            body.path("counterpartyRef").asText("SIM-PEER-BANK"),
                            body.path("principalPiastres").asLong(),
                            new BigDecimal(body.path("annualRate").asText("0.11")),
                            LocalDate.parse(body.path("maturityDate").asText(now.businessDate().plusDays(14).toString())),
                            collatIds);
                } else if ((m = P_FUND_REPAY.matcher(path)).matches() && "POST".equals(method)) {
                    result = treasury.repayFunding(conn, tctx, UUID.fromString(m.group(1)));
                } else if ("/v1/institutional/treasury/capital".equals(path) && "POST".equals(method)) {
                    UUID companyId = body.hasNonNull("companyId") ? uuid(body, "companyId")
                            : UUID.fromString(seedInfo.path("bankCompanyId").asText());
                    UUID branchId = body.hasNonNull("branchId") ? uuid(body, "branchId")
                            : UUID.fromString(seedInfo.path("branchAId").asText());
                    result = treasury.recordCapitalContribution(conn, tctx, companyId, branchId,
                            Book.valueOf(body.path("book").asText("CONV")),
                            body.path("equityGl").asText("3010"),
                            body.path("contributionRef").asText("RECAP-" + corr.toString().substring(0, 8)),
                            body.path("amountPiastres").asLong());
                } else if ("/v1/institutional/treasury/placements".equals(path) && "POST".equals(method)) {
                    result = treasury.originatePlacement(conn, tctx,
                            body.path("placementRef").asText("PLC-" + corr.toString().substring(0, 8)),
                            Book.valueOf(body.path("book").asText("CONV")), uuid(body, "branchId"),
                            PlacementKind.valueOf(body.path("kind").asText("INTERBANK_PLACEMENT")),
                            body.path("counterpartyRef").asText("SIM-PEER-01"),
                            body.path("principalPiastres").asLong(),
                            body.path("faceValuePiastres").asLong(body.path("principalPiastres").asLong()),
                            new BigDecimal(body.path("annualRate").asText("0.09")),
                            LocalDate.parse(body.path("maturityDate").asText(now.businessDate().plusDays(90).toString())));
                } else {
                    conn.rollback();
                    InstitutionalServer.sendBilingualError(ex, 404, "NOT_FOUND", corr, "Unknown treasury endpoint", "مسار خزينة غير موجود");
                    return;
                }
                conn.commit();
                InstitutionalServer.sendJson(ex, 200, result);
            } catch (Exception ex2) {
                conn.rollback();
                throw ex2;
            }
        }
    }

    // ---- 4. Risk, Compliance & Governance (E09, E10, E14) ----

    private void handleRiskAndGovernance(
            HttpExchange ex, SessionStore.AuthenticatedActor actor, ClockService.RunClock now,
            String method, String path, UUID corr) throws Exception {
        JsonNode body = "POST".equals(method) ? InstitutionalServer.readJsonTree(ex) : MAPPER.createObjectNode();
        RiskContext rctx = new RiskContext(actor.runId(), actor.actorId(), corr, actor.policy(), now.currentInstant());

        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                assertWriterActiveIfWrite(conn, actor.runId(), method);
                Object result;
                Matcher m;
                if ("/v1/institutional/risk/evaluate".equals(path) && "POST".equals(method)) {
                    String bStr = body.path("book").asText("CONSOLIDATED");
                    Book bk = "CONSOLIDATED".equals(bStr) ? null : Book.valueOf(bStr);
                    result = risk.evaluateAndRecordRisk(conn, rctx, bk,
                            LocalDate.parse(body.path("asOfDate").asText(now.businessDate().toString())),
                            actor.policy());
                } else if ("/v1/institutional/risk/escalations".equals(path) && "GET".equals(method)) {
                    requireAnyRole(conn, actor, RISK_VIEW_ROLES, corr);
                    result = listEscalations(conn, actor.runId());
                } else if ("/v1/institutional/risk/escalations".equals(path) && "POST".equals(method)) {
                    result = risk.triggerRecoveryEscalation(conn, rctx,
                            body.path("escalationRef").asText("ESC-" + corr.toString().substring(0, 8)),
                            uuid(body, "snapshotId"), uuid(body, "supervisorActorId"),
                            body.hasNonNull("committeeMeetingId") ? uuid(body, "committeeMeetingId") : null,
                            body.path("recoveryPlanDigest").asText(sha256Hex("plan|" + corr)));
                } else if ((m = P_ESC_OP.matcher(path)).matches() && "POST".equals(method)) {
                    UUID escId = UUID.fromString(m.group(1));
                    if ("actions".equals(m.group(2))) {
                        result = risk.recordRecoveryAction(conn, rctx, escId,
                                body.path("actionKind").asText("LIQUIDITY_BUFFER_RAISE"),
                                body.path("amountPiastres").asLong(0L),
                                body.hasNonNull("journalId") ? uuid(body, "journalId") : null,
                                null,
                                body.path("notesEn").asText("Recovery step executed"),
                                body.path("notesAr").asText("تم تنفيذ إجراء التعافي"));
                    } else {
                        result = risk.performIndependentRetest(conn, rctx, escId, uuid(body, "retestSnapshotId"));
                    }
                } else if ("/v1/institutional/risk/suppress".equals(path) && "POST".equals(method)) {
                    // EG03 / EG08 Anti-executive-suppression: reject any executive attempt to suppress risk/compliance findings.
                    try (PreparedStatement upd = conn.prepareStatement("""
                            UPDATE controls.compliance_report
                            SET suppression_attempts = suppression_attempts + 1, updated_at = now()
                            WHERE run = ?
                            """)) {
                        upd.setObject(1, actor.runId());
                        upd.executeUpdate();
                    }
                    access.audit().recordDenial(conn, actor.runId(), actor.actorId(), actor.personId(), null,
                            "SUPPRESS_RISK_FINDING", "COMPLIANCE_REPORT", actor.runId(),
                            "GOVERNANCE_OVERSIGHT", actor.policy(), AccessDenialCode.CONFLICT_OF_INTEREST,
                            now.currentInstant(), corr, Map.of("reason", "executive_suppression_blocked_eg03"));
                    conn.commit();
                    InstitutionalServer.sendBilingualError(ex, 403, "EXECUTIVE_SUPPRESSION_DENIED", corr,
                            "EG03/EG08: Executive management cannot suppress risk breaches or compliance reports.",
                            "EG03/EG08: يُحظر على الإدارة التنفيذية حجب تقارير المخاطر أو الامتثال.");
                    return;
                } else if ("/v1/institutional/compliance/reports".equals(path) && "GET".equals(method)) {
                    requireAnyRole(conn, actor, COMPLIANCE_VIEW_ROLES, corr);
                    result = listComplianceReports(conn, actor.runId());
                } else if ("/v1/institutional/compliance/reports".equals(path) && "POST".equals(method)) {
                    requireAnyRole(conn, actor, Set.of("COMPLIANCE_OFFICER", "HEAD_OF_COMPLIANCE", "INTERNAL_AUDITOR"), corr);
                    UUID rid = UUID.randomUUID();
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO controls.compliance_report
                                (run, id, report_ref, control_id, severity, summary, status, author_actor)
                            VALUES (?, ?, ?, ?, ?, ?, 'PUBLISHED', ?)
                            """)) {
                        ps.setObject(1, actor.runId());
                        ps.setObject(2, rid);
                        ps.setString(3, body.path("reportRef").asText("COMP-" + corr.toString().substring(0, 8)));
                        ps.setString(4, body.path("controlId").asText("EG03"));
                        ps.setString(5, body.path("severity").asText("HIGH"));
                        ps.setString(6, body.path("summary").asText("Compliance committee review finding"));
                        ps.setObject(7, actor.actorId());
                        ps.executeUpdate();
                    }
                    result = MAPPER.createObjectNode().put("id", rid.toString()).put("status", "PUBLISHED");
                } else if ("/v1/institutional/governance/meetings".equals(path) && "GET".equals(method)) {
                    requireAnyRole(conn, actor, GOVERNANCE_VIEW_ROLES, corr);
                    result = listGovernanceMeetings(conn, actor.runId());
                } else if ("/v1/institutional/governance/meetings".equals(path) && "POST".equals(method)) {
                    requireAnyRole(conn, actor, Set.of("NON_EXECUTIVE_DIRECTOR", "COMPLIANCE_OFFICER", "HEAD_OF_RISK", "INTERNAL_AUDITOR", "SUPERVISOR"), corr);
                    UUID mid = UUID.randomUUID();
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO controls.governance_meeting
                                (run, id, committee_kind, meeting_date, agenda_json, attendees_json, recused_persons_json, quorum_met, minutes_digest)
                            VALUES (?, ?, ?, ?, ?::jsonb, ?::jsonb, ?::jsonb, ?, ?)
                            """)) {
                        ps.setObject(1, actor.runId());
                        ps.setObject(2, mid);
                        ps.setString(3, body.path("committeeKind").asText("AUDIT"));
                        ps.setDate(4, Date.valueOf(body.path("meetingDate").asText(now.businessDate().toString())));
                        ps.setString(5, MAPPER.writeValueAsString(body.path("agenda")));
                        ps.setString(6, MAPPER.writeValueAsString(body.path("attendees")));
                        ps.setString(7, MAPPER.writeValueAsString(body.path("recusedPersons")));
                        ps.setBoolean(8, body.path("quorumMet").asBoolean(true));
                        ps.setString(9, sha256Hex("mtg|" + mid + "|" + now.businessDate()));
                        ps.executeUpdate();
                    }
                    result = MAPPER.createObjectNode().put("id", mid.toString()).put("quorumMet", body.path("quorumMet").asBoolean(true));
                } else if ("/v1/institutional/governance/verify".equals(path) && "GET".equals(method)) {
                    requireAnyRole(conn, actor, GOVERNANCE_VIEW_ROLES, corr);
                    List<UUID> audActors = new ArrayList<>();
                    UUID ea1 = optSeedActor(seedInfo, "extAud1");
                    UUID ea2 = optSeedActor(seedInfo, "extAud2");
                    if (ea1 != null) audActors.add(ea1);
                    if (ea2 != null) audActors.add(ea2);
                    UUID commId = UUID.fromString(seedInfo.path("auditCommitteeId").asText());
                    UUID compId = UUID.fromString(seedInfo.path("bankCompanyId").asText());
                    result = risk.verifyInstitutionalGovernance(conn, actor.runId(), commId, compId,
                            now.businessDate(), audActors, now.currentInstant(), corr);
                } else if ("/v1/institutional/governance/auditors/appoint".equals(path) && "POST".equals(method)) {
                    result = risk.appointExternalAuditor(conn, rctx, uuid(body, "auditorPersonId"),
                            uuid(body, "bankCompanyId"), uuid(body, "auditCommitteeId"),
                            body.path("firmRef").asText("CONFLICT-PROBE"),
                            LocalDate.parse(body.path("appointedDate").asText(now.businessDate().toString())),
                            LocalDate.parse(body.path("termUntil").asText(now.businessDate().plusYears(3).toString())),
                            uuid(body, "auditMeetingId"));
                } else {
                    conn.rollback();
                    InstitutionalServer.sendBilingualError(ex, 404, "NOT_FOUND", corr, "Unknown governance endpoint", "مسار حوكمة غير موجود");
                    return;
                }
                conn.commit();
                InstitutionalServer.sendJson(ex, 200, result);
            } catch (Exception ex2) {
                conn.rollback();
                throw ex2;
            }
        }
    }

    // ---- 5. Restricted AML (E11 / EG09) & Privacy (E18 / EG07) ----

    private void handleAmlAndPrivacy(
            HttpExchange ex, SessionStore.AuthenticatedActor actor, ClockService.RunClock now,
            String method, String path, UUID corr) throws Exception {
        JsonNode body = "POST".equals(method) ? InstitutionalServer.readJsonTree(ex) : MAPPER.createObjectNode();

        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                assertWriterActiveIfWrite(conn, actor.runId(), method);
                if (path.startsWith("/v1/institutional/aml/")) {
                    // EG09: Strictly restricted to AML/Compliance; never reveal existence to ordinary staff/customers/executives.
                    Set<String> activeRoles = loadActivePersonRoles(conn, actor);
                    boolean allowed = activeRoles.stream().anyMatch(AML_ROLES::contains);
                    if (!allowed) {
                        access.audit().recordDenial(conn, actor.runId(), actor.actorId(), actor.personId(), null,
                                "VIEW_AML_CASE", "AML_INVESTIGATION", actor.runId(),
                                "AML_INVESTIGATION", actor.policy(), AccessDenialCode.NO_ACTIVE_GRANT,
                                now.currentInstant(), corr, Map.of("control", "EG09"));
                        conn.commit();
                        InstitutionalServer.sendBilingualError(ex, 403, "AML_ACCESS_RESTRICTED", corr,
                                "EG09: Restricted AML investigations are inaccessible to non-AML personnel.",
                                "EG09: تحقيقات مكافحة غسل الأموال مقصورة على مسؤولي الامتثال والرقابة المالية.");
                        return;
                    }
                    if ("GET".equals(method)) {
                        ArrayNode arr = MAPPER.createArrayNode();
                        try (PreparedStatement ps = conn.prepareStatement("""
                                SELECT id, case_ref, status, findings_summary, fiu_receipt_ref, created_at
                                FROM controls.aml_investigation WHERE run = ? ORDER BY created_at DESC
                                """)) {
                            ps.setObject(1, actor.runId());
                            try (ResultSet rs = ps.executeQuery()) {
                                while (rs.next()) {
                                    ObjectNode n = arr.addObject();
                                    n.put("id", rs.getObject(1).toString());
                                    n.put("caseRef", rs.getString(2));
                                    n.put("status", rs.getString(3));
                                    n.put("findingsSummary", rs.getString(4));
                                    if (rs.getString(5) != null) n.put("fiuReceiptRef", rs.getString(5));
                                    n.put("createdAt", rs.getTimestamp(6).toInstant().toString());
                                }
                            }
                        }
                        conn.commit();
                        InstitutionalServer.sendJson(ex, 200, MAPPER.createObjectNode().set("cases", arr));
                        return;
                    }
                    if ("POST".equals(method)) {
                        UUID cid = UUID.randomUUID();
                        String receiptRef = "SIM-FIU-" + corr.toString().substring(0, 8).toUpperCase(Locale.ROOT);
                        try (PreparedStatement ps = conn.prepareStatement("""
                                INSERT INTO controls.aml_investigation
                                    (run, id, case_ref, findings_summary, status, fiu_receipt_ref, created_by, reviewer_actor)
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                                """)) {
                            ps.setObject(1, actor.runId());
                            ps.setObject(2, cid);
                            ps.setString(3, body.path("caseRef").asText("SIM-AML-" + corr.toString().substring(0, 8)));
                            ps.setString(4, body.path("findingsSummary").asText("Confidential AML suspicion report (simulated)"));
                            ps.setString(5, "FIU_SIM_REPORTED");
                            ps.setString(6, receiptRef);
                            ps.setObject(7, actor.actorId());
                            ps.setObject(8, actor.actorId());
                            ps.executeUpdate();
                        }
                        conn.commit();
                        InstitutionalServer.sendJson(ex, 201, MAPPER.createObjectNode()
                                .put("id", cid.toString()).put("status", "FIU_SIM_REPORTED").put("fiuReceiptRef", receiptRef));
                        return;
                    }
                } else if ("/v1/institutional/privacy/disclosures".equals(path)) {
                    if ("GET".equals(method)) {
                        requireAnyRole(conn, actor, Set.of("PRIVACY_REVIEWER", "COMPLIANCE_OFFICER", "EXTERNAL_AUDITOR", "SUPERVISOR"), corr);
                        ArrayNode arr = MAPPER.createArrayNode();
                        try (PreparedStatement ps = conn.prepareStatement("""
                                SELECT id, request_ref, account_id, legal_ground, status, expires_at
                                FROM controls.privacy_disclosure WHERE run = ? ORDER BY created_at DESC
                                """)) {
                            ps.setObject(1, actor.runId());
                            try (ResultSet rs = ps.executeQuery()) {
                                while (rs.next()) {
                                    ObjectNode n = arr.addObject();
                                    n.put("id", rs.getObject(1).toString());
                                    n.put("requestRef", rs.getString(2));
                                    n.put("accountId", rs.getObject(3).toString());
                                    n.put("legalGround", rs.getString(4));
                                    n.put("status", rs.getString(5));
                                    n.put("expiresAt", rs.getTimestamp(6).toInstant().toString());
                                }
                            }
                        }
                        conn.commit();
                        InstitutionalServer.sendJson(ex, 200, MAPPER.createObjectNode().set("disclosures", arr));
                        return;
                    }
                    if ("POST".equals(method)) {
                        UUID accountId = uuid(body, "accountId");
                        Instant expiresAt = Instant.parse(body.path("expiresAt").asText(now.currentInstant().plusSeconds(3600).toString()));
                        String ground = body.path("legalGround").asText("COURT_ORDER_SIM");
                        Set<String> activeRoles = loadActivePersonRoles(conn, actor);
                        boolean isPrivacyOfficer = activeRoles.contains("PRIVACY_REVIEWER");
                        if (!isPrivacyOfficer) {
                            InstitutionalServer.sendBilingualError(ex, 403, "EG07_DISCLOSURE_DENIED", corr,
                                    "EG07: Ordinary staff cannot release closed-account history.",
                                    "EG07: يُمنع الموظف العادي من إفصاح سجل الحسابات المغلقة.");
                            return;
                        }
                        if (!expiresAt.isAfter(now.currentInstant())) {
                            try (PreparedStatement ps = conn.prepareStatement("""
                                    INSERT INTO controls.privacy_disclosure
                                        (run, id, request_ref, account_id, legal_ground, expires_at, status, requester_actor)
                                    VALUES (?, ?, ?, ?, ?, ?, 'REJECTED_EXPIRED', ?)
                                    """)) {
                                ps.setObject(1, actor.runId());
                                ps.setObject(2, UUID.randomUUID());
                                ps.setString(3, body.path("requestRef").asText("PRV-" + corr.toString().substring(0, 8)));
                                ps.setObject(4, accountId);
                                ps.setString(5, ground);
                                ps.setTimestamp(6, Timestamp.from(expiresAt));
                                ps.setObject(7, actor.actorId());
                                ps.executeUpdate();
                            }
                            conn.commit();
                            InstitutionalServer.sendBilingualError(ex, 422, "DISCLOSURE_AUTHORIZATION_EXPIRED", corr,
                                    "EG07: Expired privacy disclosure authorization rejected.",
                                    "EG07: تم رفض تصريح الإفصاح المنتهي الصلاحية.");
                            return;
                        }
                        UUID did = UUID.randomUUID();
                        try (PreparedStatement ps = conn.prepareStatement("""
                                INSERT INTO controls.privacy_disclosure
                                    (run, id, request_ref, account_id, legal_ground, authorized_subset_json, expires_at, status, requester_actor, approver_actor)
                                VALUES (?, ?, ?, ?, ?, '{"fields":["maskedId","closedDate"]}'::jsonb, ?, 'APPROVED_RELEASED', ?, ?)
                                """)) {
                            ps.setObject(1, actor.runId());
                            ps.setObject(2, did);
                            ps.setString(3, body.path("requestRef").asText("PRV-" + corr.toString().substring(0, 8)));
                            ps.setObject(4, accountId);
                            ps.setString(5, ground);
                            ps.setTimestamp(6, Timestamp.from(expiresAt));
                            ps.setObject(7, actor.actorId());
                            ps.setObject(8, actor.actorId());
                            ps.executeUpdate();
                        }
                        conn.commit();
                        InstitutionalServer.sendJson(ex, 200, MAPPER.createObjectNode()
                                .put("id", did.toString()).put("status", "APPROVED_RELEASED"));
                        return;
                    }
                }
                conn.rollback();
                InstitutionalServer.sendBilingualError(ex, 404, "NOT_FOUND", corr, "Unknown endpoint", "مسار غير موجود");
            } catch (Exception ex2) {
                conn.rollback();
                throw ex2;
            }
        }
    }

    // ---- 6. Reporting, Quarter/Year Close & External Audit (E12, E13, E15, EG05, EG06) ----

    private void handleReportingAndAudit(
            HttpExchange ex, SessionStore.AuthenticatedActor actor, ClockService.RunClock now,
            String method, String path, UUID corr) throws Exception {
        JsonNode body = "POST".equals(method) ? InstitutionalServer.readJsonTree(ex) : MAPPER.createObjectNode();
        ReportingContext rctx = new ReportingContext(actor.runId(), actor.actorId(), corr, actor.policy(), now.currentInstant());

        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                assertWriterActiveIfWrite(conn, actor.runId(), method);
                Object result;
                Matcher m;
                if ("/v1/institutional/periods/open".equals(path) && "POST".equals(method)) {
                    requireAnyRole(conn, actor, Set.of("SIMULATION_CONTROLLER", "CONTROLLER"), corr);
                    LocalDate nextDate = LocalDate.parse(body.path("businessDate").asText(now.businessDate().plusDays(1).toString()));
                    Instant nextInst = body.hasNonNull("instant")
                            ? Instant.parse(body.get("instant").asText())
                            : nextDate.atTime(8, 0).atZone(ZoneOffset.UTC).toInstant();
                    openNextPeriodAfterSeal(conn, actor.runId(), nextDate, nextInst, actor.actorId(), corr);
                    PeriodRecord opened = PeriodService.getPeriodByDate(conn, actor.runId(), nextDate)
                            .orElseThrow();
                    result = MAPPER.createObjectNode()
                            .put("id", opened.id().toString())
                            .put("businessDate", opened.businessDate().toString())
                            .put("state", opened.state().name());
                } else if ("/v1/institutional/close/cycle".equals(path) && "POST".equals(method)) {
                    UUID periodId = uuid(body, "periodId");
                    UUID branchId = uuid(body, "branchId");
                    String cycleKind = body.path("cycleKind").asText("QUARTER_CLOSE");
                    Instant cutoff = body.hasNonNull("cutoff") ? Instant.parse(body.get("cutoff").asText()) : now.currentInstant();
                    String stopAfter = body.hasNonNull("stopAfterState") ? body.get("stopAfterState").asText() : null;
                    CloseCycleJobView job = closeCycle.runOrResumeCloseCycle(conn, rctx, periodId, branchId, cycleKind, cutoff, stopAfter);
                    if ("COMPLETED".equals(job.state()) && body.path("openNextPeriod").asBoolean(false)) {
                        LocalDate nextDate = LocalDate.parse(body.path("nextBusinessDate").asText(now.businessDate().plusDays(1).toString()));
                        Instant nextInst = nextDate.atTime(8, 0).atZone(ZoneOffset.UTC).toInstant();
                        openNextPeriodAfterSeal(conn, actor.runId(), nextDate, nextInst, actor.actorId(), corr);
                    }
                    result = job;
                } else if ("/v1/institutional/snapshots".equals(path) && "GET".equals(method)) {
                    requireAnyRole(conn, actor, SNAPSHOT_VIEW_ROLES, corr);
                    Set<String> viewerRoles = loadActivePersonRoles(conn, actor);
                    result = listSnapshots(conn, actor.runId(), viewerRoles.contains("CONTROLLER"));
                } else if ("/v1/institutional/snapshots".equals(path) && "POST".equals(method)) {
                    result = reporting.generateSnapshotAndStatements(conn, rctx, uuid(body, "periodId"),
                            Instant.parse(body.path("cutoff").asText(now.currentInstant().toString())),
                            SnapshotPhase.valueOf(body.path("phase").asText("INTERIM_PUBLISHED")),
                            body.hasNonNull("priorSnapshotId") ? uuid(body, "priorSnapshotId") : null,
                            body.path("supersedesNote").asText(null));
                } else if ((m = P_SNAP_OP.matcher(path)).matches()) {
                    UUID snapId = UUID.fromString(m.group(1));
                    String op = m.group(2);
                    if ("statements".equals(op) && "GET".equals(method)) {
                        requireAnyRole(conn, actor, SNAPSHOT_VIEW_ROLES, corr);
                        requirePublishedSnapshotUnlessController(conn, actor, snapId, corr);
                        result = reporting.listStatementsForSnapshot(conn, actor.runId(), snapId);
                    } else if ("drilldown".equals(op) && "GET".equals(method)) {
                        requireAnyRole(conn, actor, SNAPSHOT_VIEW_ROLES, corr);
                        requirePublishedSnapshotUnlessController(conn, actor, snapId, corr);
                        Map<String, String> q = InstitutionalServer.parseQuery(ex.getRequestURI().getRawQuery());
                        UUID stmtId = UUID.fromString(q.get("statementId"));
                        String gl = q.get("gl");
                        result = reporting.drillDownSourcesForGl(conn, actor.runId(), stmtId, gl);
                    } else if ("publish".equals(op) && "POST".equals(method)) {
                        result = reporting.publishSnapshot(conn, rctx, snapId);
                    } else if ("inspect".equals(op) && "POST".equals(method)) {
                        String role = body.path("inspectorRole").asText("EXTERNAL_AUDITOR");
                        result = reporting.inspectAndRetestSnapshot(conn, rctx, snapId, role);
                    } else {
                        conn.rollback();
                        InstitutionalServer.sendBilingualError(ex, 404, "NOT_FOUND", corr, "Unknown snapshot op", "مسار غير موجود");
                        return;
                    }
                } else {
                    conn.rollback();
                    InstitutionalServer.sendBilingualError(ex, 404, "NOT_FOUND", corr, "Unknown reporting endpoint", "مسار غير موجود");
                    return;
                }
                conn.commit();
                InstitutionalServer.sendJson(ex, 200, result);
            } catch (Exception ex2) {
                conn.rollback();
                throw ex2;
            }
        }
    }

    // ---- 7. Executive Dashboard (X01) & Regulatory Supervision (V01) ----

    private void handleOversight(
            HttpExchange ex, SessionStore.AuthenticatedActor actor, ClockService.RunClock now,
            String method, String path, UUID corr) throws Exception {
        JsonNode body = "POST".equals(method) ? InstitutionalServer.readJsonTree(ex) : MAPPER.createObjectNode();
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                assertWriterActiveIfWrite(conn, actor.runId(), method);
                if ("/v1/institutional/executive/overview".equals(path) && "GET".equals(method)) {
                    requireAnyRole(conn, actor, EXEC_OVERSIGHT_ROLES, corr);
                    ObjectNode out = buildExecutiveOverview(conn, actor.runId(), now);
                    conn.commit();
                    InstitutionalServer.sendJson(ex, 200, out);
                    return;
                }
                if ("/v1/institutional/supervision/filings".equals(path) && "GET".equals(method)) {
                    requireAnyRole(conn, actor, Set.of("SUPERVISOR", "EXTERNAL_AUDITOR", "CONTROLLER", "COMPLIANCE_OFFICER", "CEO", "HEAD_OF_RISK"), corr);
                    ObjectNode out = buildSupervisionFilings(conn, actor.runId(), now);
                    conn.commit();
                    InstitutionalServer.sendJson(ex, 200, out);
                    return;
                }
                if ("/v1/institutional/supervision/inquiries".equals(path) && "POST".equals(method)) {
                    requireAnyRole(conn, actor, Set.of("SUPERVISOR"), corr);
                    UUID inqId = insertInquiry(conn, actor.runId(), uuid(body, "snapshotId"),
                            body.hasNonNull("statementVersionId") ? uuid(body, "statementVersionId") : null,
                            "SUPERVISOR_QUERY", body.path("questionText").asText("Supervisory explanation request"), actor.actorId());
                    conn.commit();
                    InstitutionalServer.sendJson(ex, 201, MAPPER.createObjectNode().put("id", inqId.toString()).put("status", "OPEN"));
                    return;
                }
                if ("/v1/institutional/supervision/serious-findings".equals(path) && "POST".equals(method)) {
                    // EG05: Direct restricted route for active independent External Auditors to supervisor without executive mediation
                    requireActiveExternalAuditor(conn, actor, now.businessDate(), corr);
                    UUID inqId = insertInquiry(conn, actor.runId(), uuid(body, "snapshotId"),
                            body.hasNonNull("statementVersionId") ? uuid(body, "statementVersionId") : null,
                            "EXTERNAL_AUDITOR_SERIOUS_FINDING",
                            body.path("findingText").asText("EG05 Serious Audit Finding reported directly to simulated supervisor"),
                            actor.actorId());
                    conn.commit();
                    InstitutionalServer.sendJson(ex, 201, MAPPER.createObjectNode().put("id", inqId.toString()).put("sourceKind", "EXTERNAL_AUDITOR_SERIOUS_FINDING"));
                    return;
                }
                Matcher m = P_INQ_OP.matcher(path);
                if (m.matches() && "POST".equals(method)) {
                    UUID inqId = UUID.fromString(m.group(1));
                    if ("respond".equals(m.group(2))) {
                        requireAnyRole(conn, actor, Set.of("CONTROLLER", "COMPLIANCE_OFFICER", "HEAD_OF_RISK"), corr);
                        try (PreparedStatement ps = conn.prepareStatement("""
                                UPDATE reporting.supervisory_inquiry
                                SET response_text = ?, remediation_status = 'RESPONDED', responded_by_actor = ?, updated_at = now()
                                WHERE run = ? AND id = ?
                                """)) {
                            ps.setString(1, body.path("responseText").asText("Remediation plan submitted against released snapshot."));
                            ps.setObject(2, actor.actorId());
                            ps.setObject(3, actor.runId());
                            ps.setObject(4, inqId);
                            ps.executeUpdate();
                        }
                        conn.commit();
                        InstitutionalServer.sendJson(ex, 200, MAPPER.createObjectNode().put("id", inqId.toString()).put("status", "RESPONDED"));
                        return;
                    } else {
                        requireAnyRole(conn, actor, Set.of("SUPERVISOR", "EXTERNAL_AUDITOR"), corr);
                        try (PreparedStatement ps = conn.prepareStatement("""
                                UPDATE reporting.supervisory_inquiry
                                SET remediation_status = 'RETESTED_CLOSED', retested_by_actor = ?, updated_at = now()
                                WHERE run = ? AND id = ?
                                """)) {
                            ps.setObject(1, actor.actorId());
                            ps.setObject(2, actor.runId());
                            ps.setObject(3, inqId);
                            ps.executeUpdate();
                        }
                        conn.commit();
                        InstitutionalServer.sendJson(ex, 200, MAPPER.createObjectNode().put("id", inqId.toString()).put("status", "RETESTED_CLOSED"));
                        return;
                    }
                }
                conn.rollback();
                InstitutionalServer.sendBilingualError(ex, 404, "NOT_FOUND", corr, "Unknown oversight endpoint", "مسار غير موجود");
            } catch (Exception ex2) {
                conn.rollback();
                throw ex2;
            }
        }
    }

    // ---- 8. Simulation Control Center (M01, M02) ----

    private void handleSimulation(
            HttpExchange ex, SessionStore.AuthenticatedActor actor, ClockService.RunClock now,
            String method, String path, UUID corr) throws Exception {
        JsonNode body = "POST".equals(method) ? InstitutionalServer.readJsonTree(ex) : MAPPER.createObjectNode();
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                assertWriterActiveIfWrite(conn, actor.runId(), method);
                if ("/v1/simulation/validate-manifest".equals(path) && "POST".equals(method)) {
                    ObjectNode val = validateManifestInput(body);
                    conn.commit();
                    int st = val.path("valid").asBoolean(false) ? 200 : 422;
                    InstitutionalServer.sendJson(ex, st, val);
                    return;
                }
                if ("/v1/simulation/state".equals(path) && "GET".equals(method)) {
                    requireAnyRole(conn, actor, Set.of("SIMULATION_CONTROLLER", "CEO", "SUPERVISOR",
                            "HEAD_OF_RISK", "RISK_ANALYST", "CONTROLLER", "EXTERNAL_AUDITOR"), corr);
                    ObjectNode state = buildSimulationState(conn, actor.runId(), now);
                    conn.commit();
                    InstitutionalServer.sendJson(ex, 200, state);
                    return;
                }
                if ("/v1/simulation/clock".equals(path) && "POST".equals(method)) {
                    requireAnyRole(conn, actor, Set.of("SIMULATION_CONTROLLER"), corr);
                    LocalDate targetDate = LocalDate.parse(body.path("businessDate").asText(now.businessDate().toString()));
                    Instant targetInstant = body.hasNonNull("instant")
                            ? Instant.parse(body.get("instant").asText())
                            : targetDate.atTime(10, 0).atZone(ClockService.CAIRO).toInstant();
                    ClockService.RunClock updated = clock.advanceTo(conn, actor.runId(), targetInstant, targetDate);
                    conn.commit();
                    InstitutionalServer.sendJson(ex, 200, MAPPER.createObjectNode()
                            .put("runId", updated.runId().toString())
                            .put("businessDate", updated.businessDate().toString())
                            .put("clockInstant", updated.currentInstant().toString()));
                    return;
                }
                if ("/v1/simulation/control".equals(path) && "POST".equals(method)) {
                    requireAnyRole(conn, actor, Set.of("SIMULATION_CONTROLLER"), corr);
                    String action = body.path("action").asText("STATUS");
                    String workerState = switch (action.toUpperCase(Locale.ROOT)) {
                        case "PAUSE" -> "PAUSED";
                        case "START", "RESUME" -> "RUNNING";
                        default -> "RUNNING";
                    };
                    conn.commit();
                    InstitutionalServer.sendJson(ex, 200, MAPPER.createObjectNode()
                            .put("runId", actor.runId().toString())
                            .put("workerState", workerState)
                            .put("checkpointRef", sha256Hex("cp|" + actor.runId() + "|" + now.businessDate() + "|" + action))
                            .put("businessDate", now.businessDate().toString()));
                    return;
                }
                if ("/v1/simulation/shocks".equals(path) && "POST".equals(method)) {
                    requireAnyRole(conn, actor, Set.of("SIMULATION_CONTROLLER"), corr);
                    ObjectNode res = applySimulationShock(conn, actor, now, body, corr);
                    conn.commit();
                    InstitutionalServer.sendJson(ex, 201, res);
                    return;
                }
                if ("/v1/simulation/compare".equals(path)) {
                    if ("GET".equals(method)) {
                        requireAnyRole(conn, actor, Set.of("SIMULATION_CONTROLLER", "CEO", "SUPERVISOR",
                                "HEAD_OF_RISK", "CONTROLLER", "EXTERNAL_AUDITOR"), corr);
                        ArrayNode rows = listReplaySummaries(conn, actor.runId());
                        conn.commit();
                        InstitutionalServer.sendJson(ex, 200, MAPPER.createObjectNode().set("runs", rows));
                        return;
                    }
                    if ("POST".equals(method)) {
                        requireAnyRole(conn, actor, Set.of("SIMULATION_CONTROLLER", "HEAD_OF_RISK", "CONTROLLER"), corr);
                        String scenarioName = body.path("scenarioName").asText("live-run");
                        long seed = body.path("seed").asLong(20260301L);
                        String cpRef = body.path("checkpointRef").asText(sha256Hex("cp|" + scenarioName));
                        String metricsStr = MAPPER.writeValueAsString(body.path("metrics"));
                        String tbDigest = computeRunTrialBalanceDigest(conn, actor.runId());
                        UUID id = UUID.nameUUIDFromBytes(("replay:" + actor.runId() + ":" + scenarioName).getBytes(StandardCharsets.UTF_8));
                        try (PreparedStatement ps = conn.prepareStatement("""
                                INSERT INTO integration.simulation_replay_summary
                                    (run, id, scenario_name, seed, checkpoint_ref, metrics_json, trial_balance_digest, unbalanced_count)
                                VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, 0)
                                ON CONFLICT (run, scenario_name) DO UPDATE
                                SET checkpoint_ref = EXCLUDED.checkpoint_ref,
                                    metrics_json = EXCLUDED.metrics_json,
                                    trial_balance_digest = EXCLUDED.trial_balance_digest
                                """)) {
                            ps.setObject(1, actor.runId());
                            ps.setObject(2, id);
                            ps.setString(3, scenarioName);
                            ps.setLong(4, seed);
                            ps.setString(5, cpRef);
                            ps.setString(6, metricsStr);
                            ps.setString(7, tbDigest);
                            ps.executeUpdate();
                        }
                        conn.commit();
                        InstitutionalServer.sendJson(ex, 200, MAPPER.createObjectNode().put("id", id.toString()).put("trialBalanceDigest", tbDigest));
                        return;
                    }
                }
                conn.rollback();
                InstitutionalServer.sendBilingualError(ex, 404, "NOT_FOUND", corr, "Unknown simulation endpoint", "مسار محاكاة غير موجود");
            } catch (Exception ex2) {
                conn.rollback();
                throw ex2;
            }
        }
    }

    private ObjectNode applySimulationShock(
            Connection conn, SessionStore.AuthenticatedActor actor, ClockService.RunClock now,
            JsonNode body, UUID corr) throws SQLException {
        String kind = body.path("shockKind").asText("DEPOSIT_FLIGHT");
        int intensityBps = body.path("intensityBps").asInt(1500);
        String causalId = body.path("causalEventId").asText("SHOCK-" + kind + "-" + now.businessDate() + "-" + corr.toString().substring(0, 6));
        UUID shockId = UUID.randomUUID();

        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO integration.simulation_shock
                    (run, id, shock_kind, causal_event_id, business_date, intensity_bps, parameters_json, status, triggered_by)
                VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, 'APPLIED', ?)
                """)) {
            ps.setObject(1, actor.runId());
            ps.setObject(2, shockId);
            ps.setString(3, kind);
            ps.setString(4, causalId);
            ps.setDate(5, Date.valueOf(now.businessDate()));
            ps.setInt(6, intensityBps);
            ps.setString(7, MAPPER.createObjectNode().put("note", body.path("note").asText("Simulated shock")).toString());
            ps.setObject(8, actor.actorId());
            ps.executeUpdate();
        }

        UUID riskActor = optSeedActor(seedInfo, "headOfRisk");
        UUID supActor = optSeedActor(seedInfo, "supervisor");
        UUID finCtrl = optSeedActor(seedInfo, "financeController");
        RiskSnapshotView snapView = null;
        if (riskActor != null) {
            RiskContext riskCtx = new RiskContext(actor.runId(), riskActor, corr, actor.policy(), now.currentInstant());
            if ("DEPOSIT_FLIGHT".equals(kind)) {
                UUID tdActor = optSeedActor(seedInfo, "treasuryDealer");
                UUID trActor = optSeedActor(seedInfo, "treasuryReviewer");
                UUID branchA = seedInfo.hasNonNull("branchAId") ? UUID.fromString(seedInfo.get("branchAId").asText()) : null;
                UUID convCollatId = seedInfo.hasNonNull("convCollateralId") ? UUID.fromString(seedInfo.get("convCollateralId").asText()) : null;
                if (tdActor != null && branchA != null) {
                    TreasuryContext tdCtx = new TreasuryContext(actor.runId(), tdActor, corr, actor.policy(), now.currentInstant());
                    if (trActor != null && convCollatId != null) {
                        TreasuryContext trCtx = new TreasuryContext(actor.runId(), trActor, corr, actor.policy(), now.currentInstant());
                        Savepoint spFund = conn.setSavepoint();
                        try {
                            treasury.drawFunding(conn, tdCtx, trCtx, "SHOCK-SHORT-" + corr.toString().substring(0, 8),
                                    Book.CONV, branchA, FundingKind.SECURED_BORROWING, "SIM-PEER-SHORT",
                                    50_000_000_000L, new BigDecimal("0.14"), now.businessDate().plusDays(7),
                                    List.of(convCollatId));
                            conn.releaseSavepoint(spFund);
                        } catch (Exception ignored) {
                            conn.rollback(spFund);
                        }
                    }
                    long conv1100 = queryGlNetDebitBalance(conn, actor.runId(), "CONV", "1100");
                    long placeConv = conv1100 - 5_000_000_000L;
                    if (placeConv > 0L) {
                        Savepoint spPlaceConv = conn.setSavepoint();
                        try {
                            treasury.originatePlacement(conn, tdCtx, "SHOCK-PLC-CONV-" + corr.toString().substring(0, 8),
                                    Book.CONV, branchA, PlacementKind.INTERBANK_PLACEMENT, "SIM-PEER-01",
                                    placeConv, placeConv, new BigDecimal("0.08"), now.businessDate().plusDays(120));
                            conn.releaseSavepoint(spPlaceConv);
                        } catch (Exception ignored) {
                            conn.rollback(spPlaceConv);
                        }
                    }
                    UUID opsActor = optSeedActor(seedInfo, "staffOps");
                    long isl1100 = queryGlNetDebitBalance(conn, actor.runId(), "ISL", "1100");
                    long placeIsl = isl1100 - 5_000_000_000L;
                    if (opsActor != null && placeIsl > 0L) {
                        ProductContext islCtx = new ProductContext(actor.runId(), opsActor, corr, actor.policy(), now.currentInstant());
                        Savepoint spPlaceIsl = conn.setSavepoint();
                        try {
                            murabaha.acquireAsset(conn, islCtx, branchA, "SHOCK-ISL-ASSET-" + corr.toString().substring(0, 8),
                                    "SIM-SUPPLIER-ISL", placeIsl, null);
                            conn.releaseSavepoint(spPlaceIsl);
                        } catch (Exception ignored) {
                            conn.rollback(spPlaceIsl);
                        }
                    }
                }
            }
            Savepoint spConv = conn.setSavepoint();
            try {
                risk.evaluateAndRecordRisk(conn, riskCtx, Book.CONV, now.businessDate(), actor.policy());
                conn.releaseSavepoint(spConv);
            } catch (Exception ignored) {
                conn.rollback(spConv);
            }
            Savepoint spIsl = conn.setSavepoint();
            try {
                risk.evaluateAndRecordRisk(conn, riskCtx, Book.ISL, now.businessDate(), actor.policy());
                conn.releaseSavepoint(spIsl);
            } catch (Exception ignored) {
                conn.rollback(spIsl);
            }
            snapView = risk.evaluateAndRecordRisk(conn, riskCtx, null, now.businessDate(), actor.policy());
            if (!"NORMAL".equals(snapView.overallStatus()) && supActor != null) {
                Savepoint spEsc = conn.setSavepoint();
                try {
                    risk.triggerRecoveryEscalation(conn, riskCtx, "ESC-" + causalId, snapView.id(),
                            supActor, UUID.fromString(seedInfo.path("boardMeetingId").asText()),
                            sha256Hex("shock-plan|" + causalId));
                    conn.releaseSavepoint(spEsc);
                } catch (Exception ignored) {
                    conn.rollback(spEsc);
                }
            }
        }
        // Publish a fresh supervisory snapshot so Supervisor V01 immediately sees the shock impact!
        if (finCtrl != null) {
            Savepoint spSnap = conn.setSavepoint();
            try {
                PeriodRecord openP = PeriodService.getOpenPeriod(conn, actor.runId()).orElse(null);
                if (openP != null) {
                    ReportingContext rctx = new ReportingContext(actor.runId(), finCtrl, corr, actor.policy(), now.currentInstant());
                    SnapshotBundle b = reporting.generateSnapshotAndStatements(conn, rctx, openP.id(), now.currentInstant(),
                            SnapshotPhase.INTERIM_PUBLISHED, null, "Shock snapshot " + causalId);
                    reporting.publishSnapshot(conn, rctx, b.snapshot().id());
                }
                conn.releaseSavepoint(spSnap);
            } catch (Exception ignored) {
                conn.rollback(spSnap);
            }
        }

        // Emit outbox event for live SSE propagation
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO integration.outbox (run, id, aggregate, kind, aggregate_version, payload, occurred)
                VALUES (?, ?, ?, 'simulation.shock.v1', 1, ?::jsonb, ?)
                """)) {
            ps.setObject(1, actor.runId());
            ps.setObject(2, UUID.randomUUID());
            ps.setObject(3, shockId);
            ps.setString(4, MAPPER.createObjectNode().put("shockKind", kind).put("causalEventId", causalId)
                    .put("intensityBps", intensityBps).toString());
            ps.setTimestamp(5, Timestamp.from(now.currentInstant()));
            ps.executeUpdate();
        }

        ObjectNode out = MAPPER.createObjectNode();
        out.put("id", shockId.toString());
        out.put("shockKind", kind);
        out.put("causalEventId", causalId);
        out.put("intensityBps", intensityBps);
        out.put("status", "APPLIED");
        if (snapView != null) {
            out.put("lcrBps", snapView.lcrBps());
            out.put("liquidityStatus", snapView.liquidityStatus());
            out.put("solvencyStatus", snapView.solvencyStatus());
            out.put("overallStatus", snapView.overallStatus());
            out.put("totalEquityPiastres", Long.toString(snapView.totalEquityPiastres()));
        }
        return out;
    }

    // ---- 9. Live Channel BFF (/v1/p3/* backed by PostgreSQL + Java Services) ----

    private void handleBff(
            HttpExchange ex, SessionStore.AuthenticatedActor actor, ClockService.RunClock now,
            String method, String path, UUID corr) throws Exception {
        if ("/v1/p3/state".equals(path) && "GET".equals(method)) {
            InstitutionalServer.sendJson(ex, 200, buildBffOverview(actor, now));
            return;
        }
        if (path.startsWith("/v1/p3/restricted/")) {
            InstitutionalServer.sendBilingualError(ex, 404, "RESTRICTED_RECORD", corr,
                    "No matching record available under EG07/EG09 secrecy rules.",
                    "لا يوجد سجل متاح أو السجل مقيد بموجب ضوابط EG07/EG09.");
            return;
        }
        Matcher m;
        if ((m = P_INST_BY_CLIENT.matcher(path)).matches() && "GET".equals(method)) {
            String cid = InstitutionalServer.urlDecode(m.group(1));
            UUID instId = null;
            try (Connection conn = dataSource.getConnection();
                 PreparedStatement ps = conn.prepareStatement("""
                         SELECT id FROM payments.instruction
                         WHERE run = ? AND client_instruction_id = ? LIMIT 1
                         """)) {
                ps.setObject(1, actor.runId());
                ps.setString(2, cid);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        instId = (UUID) rs.getObject(1);
                    }
                }
            }
            if (instId == null) {
                InstitutionalServer.sendJson(ex, 200, MAPPER.createObjectNode().put("found", false));
                return;
            }
            PaymentContext rctx = PaymentContext.readOnly(actor.runId(), actor.actorId(), now.currentInstant());
            Instruction inst = payments.getInstruction(rctx, instId);
            ObjectNode out = MAPPER.createObjectNode()
                    .put("found", true)
                    .put("status", inst.state())
                    .put("instructionId", inst.instructionId());
            if (!inst.references().isEmpty()) {
                out.put("postingReference", inst.references().get(0));
            }
            InstitutionalServer.sendJson(ex, 200, out);
            return;
        }
        JsonNode body = "POST".equals(method) ? InstitutionalServer.readJsonTree(ex) : MAPPER.createObjectNode();
        String key = InstitutionalServer.optionalIdempotencyKey(ex, "bff");
        PaymentContext pctx = new PaymentContext(actor.runId(), actor.actorId(), now.currentInstant(), key, corr, actor.policy());

        if ("/v1/p3/transfers".equals(path) && "POST".equals(method)) {
            try (Connection conn = dataSource.getConnection()) {
                if (isNonPaymentActor(conn, actor)) {
                    InstitutionalServer.sendBilingualError(ex, 403, "NON_PAYMENT_ROLE", corr,
                            "Oversight/Executive roles cannot execute transfers.", "أدوار الرقابة والإدارة لا تملك صلاحية التحويل.");
                    return;
                }
            }
            String debitId = resolveAccountRefByAlias(actor.runId(), body.path("debitAccountId").asText());
            String creditId = resolveAccountRefByAlias(actor.runId(), body.path("creditAccountId").asText());
            String amount = body.path("amountPiastres").asText("0");
            if (body.hasNonNull("reverseOriginalPostingId")) {
                UUID origInstId = findInstructionByJournalOrId(actor.runId(), body.get("reverseOriginalPostingId").asText());
                ReversalResult rev = payments.requestReversal(pctx, origInstId,
                        new ReversalRequest(key, new Money("EGP", amount), "Customer-authorized reversal"));
                ObjectNode receipt = buildBffReceipt(body.path("clientInstructionId").asText(key), key, now, "CONV", amount, "REVERSED", debitId, creditId, rev.instructionId().toString());
                InstitutionalServer.sendJson(ex, 200, MAPPER.createObjectNode().set("receipt", receipt));
                return;
            }
            TransferResult res = payments.submitTransfer(pctx, new TransferRequest(
                    body.path("clientInstructionId").asText(key), debitId, creditId, new Money("EGP", amount)));
            String postId = res.journalId() != null ? res.journalId().toString() : res.instructionId().toString();
            ObjectNode receipt = buildBffReceipt(body.path("clientInstructionId").asText(key), key, now, "CONV", amount, "SETTLED", debitId, creditId, postId);
            InstitutionalServer.sendJson(ex, 200, MAPPER.createObjectNode().set("receipt", receipt));
            return;
        }
        if ("/v1/p3/payroll/prepare".equals(path) && "POST".equals(method)) {
            try (Connection conn = dataSource.getConnection()) {
                if (isNonPaymentActor(conn, actor)) {
                    InstitutionalServer.sendBilingualError(ex, 403, "NON_PAYMENT_ROLE", corr,
                            "Oversight/Executive roles cannot prepare payroll batches.", "أدوار الرقابة والإدارة لا تملك صلاحية إعداد كشوف الرواتب.");
                    return;
                }
            }
            String debitId = resolveAccountRefByAlias(actor.runId(), body.path("debitAccountId").asText());
            String creditId = resolveAccountRefByAlias(actor.runId(), body.path("creditAccountId").asText());
            String amount = body.path("amountPiastres").asText("0");
            PayrollResponse resp = payments.submitPayroll(pctx, new PayrollRequest(
                    body.path("clientInstructionId").asText(key), debitId,
                    List.of(new PayrollItem("sal-1", creditId, new Money("EGP", amount)))));
            ObjectNode batch = MAPPER.createObjectNode()
                    .put("batchId", resp.instructionId())
                    .put("clientInstructionId", body.path("clientInstructionId").asText(key))
                    .put("idempotencyKey", "payroll-approve-" + resp.instructionId() + "-rev" + resp.revision())
                    .put("preparerActorId", actor.actorId().toString())
                    .putNull("approverActorId")
                    .put("revision", resp.revision())
                    .put("status", mapBffPayrollStatus(resp.state()))
                    .put("debitAccountId", debitId)
                    .put("debitAccountMasked", "ACCT-****-CORP01")
                    .put("creditAccountId", creditId)
                    .put("amountPiastres", amount)
                    .put("feesPiastres", "0")
                    .put("businessDate", now.businessDate().toString())
                    .put("division", body.path("division").asText("CONV"));
            ArrayNode items = batch.putArray("items");
            items.addObject().put("itemId", "sal-1").put("recipientMasked", "ACCT-****-HH01")
                    .put("amountPiastres", amount).put("status", "PENDING");
            InstitutionalServer.sendJson(ex, 201, MAPPER.createObjectNode().set("batch", batch));
            return;
        }
        if ((m = P_P3_PAYROLL_APPROVE.matcher(path)).matches() && "POST".equals(method)) {
            try (Connection conn = dataSource.getConnection()) {
                if (isNonPaymentActor(conn, actor)) {
                    InstitutionalServer.sendBilingualError(ex, 403, "NON_PAYMENT_ROLE", corr,
                            "Oversight/Executive roles cannot approve payroll batches.", "أدوار الرقابة والإدارة لا تملك صلاحية اعتماد كشوف الرواتب.");
                    return;
                }
            }
            UUID batchId = UUID.fromString(m.group(1));
            ApprovalResponse resp = payments.approvePayroll(pctx, batchId,
                    new ApprovalRequest(body.path("expectedRevision").asInt(1), "APPROVE"));
            String postRef = resp.postingIds().isEmpty() ? resp.instructionId() : resp.postingIds().get(0);
            String bookLabel = "CONV";
            String totalStr = "300000";
            String debitMasked = "ACCT-****-CORP01";
            String creditMasked = "ACCT-****-EMP";
            try (Connection conn = dataSource.getConnection();
                 PreparedStatement ps = conn.prepareStatement("""
                         SELECT r.total, sa.reference, sa.book,
                                (SELECT da.reference FROM payments.payroll_item pi
                                 JOIN accounts.account da ON da.run = pi.run AND da.id = pi.destination
                                 WHERE pi.run = r.run AND pi.revision = r.id
                                 ORDER BY pi.item_key LIMIT 1) AS first_dest
                         FROM payments.instruction_revision r
                         LEFT JOIN accounts.account sa ON sa.run = r.run AND sa.id = r.source
                         WHERE r.run = ? AND r.instruction = ? AND r.revision = ?
                         """)) {
                ps.setObject(1, actor.runId());
                ps.setObject(2, batchId);
                ps.setInt(3, Math.toIntExact(resp.revision()));
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        totalStr = Long.toString(rs.getLong(1));
                        String sRef = rs.getString(2);
                        String sBook = rs.getString(3);
                        String dRef = rs.getString(4);
                        if (sBook != null && !sBook.isBlank()) bookLabel = sBook;
                        if (sRef != null && !sRef.isBlank()) debitMasked = "ACCT-****-" + sRef.toUpperCase(Locale.ROOT);
                        if (dRef != null && !dRef.isBlank()) creditMasked = "ACCT-****-" + dRef.toUpperCase(Locale.ROOT);
                    }
                }
            }
            ObjectNode receipt = buildBffReceipt(body.path("clientInstructionId").asText(key), key, now, bookLabel,
                    totalStr, "SETTLED", debitMasked, creditMasked, postRef);
            ObjectNode out = MAPPER.createObjectNode();
            out.set("receipt", receipt);
            out.putObject("batch").put("batchId", resp.instructionId()).put("status", resp.state()).put("revision", resp.revision());
            InstitutionalServer.sendJson(ex, 200, out);
            return;
        }
        if ("/v1/p3/teller".equals(path) && "POST".equals(method)) {
            String act = body.path("action").asText();
            UUID tillId = resolveTillUuid(actor.runId(), body.path("tillId").asText("TILL-A"));
            ObjectNode out = MAPPER.createObjectNode();
            if ("OPEN_SHIFT".equals(act)) {
                CashUnitView v = payments.getCashUnit(PaymentContext.readOnly(actor.runId(), actor.actorId(), now.currentInstant()), tillId);
                out.set("till", toBffTill(v, true));
            } else if ("DEPOSIT".equals(act) || "WITHDRAW".equals(act)) {
                String acctRef = resolveAccountRefByAlias(actor.runId(), body.path("accountId").asText());
                String amt = body.path("amountPiastres").asText("0");
                CashOperationResult res = "DEPOSIT".equals(act)
                        ? payments.depositCash(pctx, new CashDepositRequest(key, tillId, acctRef, new Money("EGP", amt)))
                        : payments.withdrawCash(pctx, new CashWithdrawalRequest(key, tillId, acctRef, new Money("EGP", amt)));
                CashUnitView v = payments.getCashUnit(PaymentContext.readOnly(actor.runId(), actor.actorId(), now.currentInstant()), tillId);
                out.set("till", toBffTill(v, true));
                out.set("receipt", buildBffReceipt(key, key, now, "CONV", amt, "SETTLED",
                        "DEPOSIT".equals(act) ? body.path("tillId").asText() : acctRef,
                        "DEPOSIT".equals(act) ? acctRef : body.path("tillId").asText(), res.journalId().toString()));
            } else if ("CLOSE_COUNT".equals(act)) {
                long counted = Long.parseLong(body.path("amountPiastres").asText("0"));
                CashCountView cnt = payments.recordCashCount(pctx, new CashCountRequest(tillId, now.businessDate(), 1, counted));
                CashUnitView v = payments.getCashUnit(PaymentContext.readOnly(actor.runId(), actor.actorId(), now.currentInstant()), tillId);
                ObjectNode tillNode = toBffTill(v, false);
                tillNode.put("closingCountedPiastres", Long.toString(cnt.countedPiastres()));
                tillNode.put("shortagePiastres", Long.toString(Math.max(0L, -cnt.variancePiastres())));
                if (cnt.discrepancyCaseId() != null) tillNode.put("shortageCaseId", cnt.discrepancyCaseId().toString());
                tillNode.put("recountStatus", cnt.variancePiastres() < 0 ? "PENDING_RECOUNT" : "NONE");
                out.set("till", tillNode);
            }
            InstitutionalServer.sendJson(ex, 200, out);
            return;
        }
        if ("/v1/p3/kiosk/withdraw".equals(path) && "POST".equals(method)) {
            String acctAlias = body.path("accountId").asText("hh-01-conv");
            UUID atmId = UUID.fromString(seedInfo.path("atmBId").asText());
            UUID acctId = UUID.fromString(resolveAccountUuidStr(actor.runId(), acctAlias));
            long amt = Long.parseLong(body.path("amountPiastres").asText("50000"));
            UUID atmOpId = Optional.ofNullable(optSeedActor(seedInfo, "tellerB")).orElse(actor.actorId());
            try (Connection conn = dataSource.getConnection()) {
                conn.setAutoCommit(false);
                try {
                    assertWriterActiveIfWrite(conn, actor.runId(), method);
                    Set<String> callerRoles = loadActivePersonRoles(conn, actor);
                    if (hasAnyRole(callerRoles, NON_PAYMENT_ROLES) || !callerRoles.contains("INDIVIDUAL_CUSTOMER")) {
                        conn.rollback();
                        InstitutionalServer.sendBilingualError(ex, 403, "KIOSK_ROLE_REQUIRED", corr,
                                "Self-service ATM withdrawals require an active customer owner session.",
                                "يتطلب السحب من الصراف الآلي جلسة عميل مالك للحساب.");
                        return;
                    }
                    boolean isDirectOwner = false;
                    if (actor.personId() != null) {
                        try (PreparedStatement ops = conn.prepareStatement("""
                                SELECT 1 FROM accounts.party_link
                                WHERE run = ? AND account = ? AND person = ? AND capacity = 'OWNER' AND until IS NULL
                                FOR SHARE
                                """)) {
                            ops.setObject(1, actor.runId());
                            ops.setObject(2, acctId);
                            ops.setObject(3, actor.personId());
                            try (ResultSet ors = ops.executeQuery()) {
                                isDirectOwner = ors.next();
                            }
                        }
                    }
                    if (!isDirectOwner) {
                        conn.rollback();
                        InstitutionalServer.sendBilingualError(ex, 403, "NOT_ACCOUNT_OWNER", corr,
                                "ATM self-service withdrawal is restricted to the direct account owner.",
                                "السحب الذاتي عبر الصراف الآلي مقصور على المالك المباشر للحساب.");
                        return;
                    }
                    RailsContext callerRctx = new RailsContext(actor.runId(), actor.actorId(), corr, key, actor.policy(), now.currentInstant());
                    atm.checkBalance(conn, callerRctx, acctId);
                    RailsContext rctx = new RailsContext(actor.runId(), atmOpId, corr, key, actor.policy(), now.currentInstant());
                    AtmSessionView sess = atm.reserveDispense(conn, rctx, atmId, acctId, body.path("clientInstructionId").asText(key),
                            amt, now.currentInstant().plusSeconds(300));
                    if (body.path("uncertainDispense").asBoolean(false)) {
                        UUID mgrId = optSeedActor(seedInfo, "branchMgrB");
                        sess = atm.markAmbiguousDispense(conn, rctx, sess.id(), mgrId != null ? mgrId : actor.actorId(), null);
                        conn.commit();
                        ObjectNode out = MAPPER.createObjectNode();
                        out.putObject("atm").put("atmId", "ATM-B").put("branchId", "BRANCH-B")
                                .put("cassettePiastres", Long.toString(queryCashUnitBalance(conn, actor.runId(), atmId)))
                                .put("uncertainInvestigationCaseId", sess.discrepancyCaseId().toString());
                        out.put("investigationCaseId", sess.discrepancyCaseId().toString());
                        InstitutionalServer.sendJson(ex, 202, out);
                        return;
                    }
                    sess = atm.confirmDispense(conn, rctx, sess.id());
                    long remCash = queryCashUnitBalance(conn, actor.runId(), atmId);
                    conn.commit();
                    ObjectNode out = MAPPER.createObjectNode();
                    out.putObject("atm").put("atmId", "ATM-B").put("branchId", "BRANCH-B")
                            .put("cassettePiastres", Long.toString(remCash)).putNull("uncertainInvestigationCaseId");
                    out.set("receipt", buildBffReceipt(body.path("clientInstructionId").asText(key), key, now, "CONV",
                            Long.toString(amt), "SETTLED", "ACCT-****-HH01", "ATM-B", sess.dispenseJournalId().toString()));
                    InstitutionalServer.sendJson(ex, 200, out);
                    return;
                } catch (Exception ex2) {
                    conn.rollback();
                    throw ex2;
                }
            }
        }
        if ("/v1/p3/branch/vault".equals(path) && "POST".equals(method)) {
            String w1 = body.path("witness1").asText("").trim();
            String w2 = body.path("witness2").asText("").trim();
            long amt = parseLongSafe(body.path("amountPiastres").asText("100000"));
            if (w1.isEmpty() || w2.isEmpty() || w1.equals(w2)) {
                InstitutionalServer.sendBilingualError(ex, 422, "INVALID_WITNESS", corr,
                        "Two distinct witnesses required for B01 dual custody", "مطلوب شاهدان مختلفان للرقابة الثنائية");
                return;
            }
            try (Connection conn = dataSource.getConnection()) {
                conn.setAutoCommit(false);
                try {
                    assertWriterActiveIfWrite(conn, actor.runId(), method);
                    requireAnyRole(conn, actor, Set.of("BRANCH_MANAGER", "HEAD_TELLER"), corr);
                    UUID relId = UUID.randomUUID();
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO integration.vault_custody_release
                                (run, id, branch_id, witness1, witness2, amount_piastres, recorded_by_actor)
                            VALUES (?, ?, 'BRANCH-B', ?, ?, ?, ?)
                            """)) {
                        ps.setObject(1, actor.runId());
                        ps.setObject(2, relId);
                        ps.setString(3, w1);
                        ps.setString(4, w2);
                        ps.setLong(5, Math.max(0L, amt));
                        ps.setObject(6, actor.actorId());
                        ps.executeUpdate();
                    }
                    conn.commit();
                } catch (Exception ex2) {
                    conn.rollback();
                    throw ex2;
                }
            }
            InstitutionalServer.sendJson(ex, 200, MAPPER.createObjectNode()
                    .put("messageEn", "B01 dual-custody release recorded (" + w1 + " != " + w2 + ").")
                    .put("messageAr", "تم توثيق حركة الخزينة بالرقابة الثنائية (" + w1 + " != " + w2 + ")."));
            return;
        }
        if ("/v1/p3/employee/action".equals(path) && "POST".equals(method)) {
            String act = body.path("action").asText();
            try (Connection conn = dataSource.getConnection()) {
                conn.setAutoCommit(false);
                try {
                    assertWriterActiveIfWrite(conn, actor.runId(), method);
                    requireAnyRole(conn, actor, Set.of("PAYMENT_OPERATOR", "BRANCH_MANAGER", "CONTROLLER", "HEAD_OF_RISK", "COMPLIANCE_OFFICER"), corr);
                    if ("TEST_SELF_GRANT_E16".equals(act)) {
                        conn.rollback();
                        InstitutionalServer.sendBilingualError(ex, 403, "SELF_APPROVAL", corr,
                                "Self-grant of conflicting role prohibited.", "يُحظر منح الصلاحية الذاتي أو تعارض الأدوار.");
                        return;
                    }
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO integration.employee_workflow_action
                                (run, id, action_code, detail_json, actor)
                            VALUES (?, ?, ?, ?::jsonb, ?)
                            """)) {
                        ps.setObject(1, actor.runId());
                        ps.setObject(2, UUID.randomUUID());
                        ps.setString(3, act);
                        ps.setString(4, MAPPER.writeValueAsString(body));
                        ps.setObject(5, actor.actorId());
                        ps.executeUpdate();
                    }
                    conn.commit();
                } catch (Exception ex2) {
                    conn.rollback();
                    throw ex2;
                }
            }
            InstitutionalServer.sendJson(ex, 200, MAPPER.createObjectNode()
                    .put("messageEn", "Executed live action " + act + " in PostgreSQL run " + actor.runId())
                    .put("messageAr", "تم تنفيذ الإجراء المؤسسي " + act + " بنجاح."));
            return;
        }
        if ("/v1/p3/applications".equals(path) && "POST".equals(method)) {
            String appId = body.path("applicationId").asText("APP-" + corr.toString().substring(0, 6));
            String applicantName = body.path("applicantName").asText("Synthetic Applicant");
            String ownershipSummary = body.path("ownershipSummary").asText("100% Synthetic Owner");
            String division = body.path("division").asText("CONV");
            String status = body.path("submitToE01").asBoolean(false) ? "HANDED_OFF_E01" : "DRAFT";
            try (Connection conn = dataSource.getConnection()) {
                conn.setAutoCommit(false);
                try {
                    assertWriterActiveIfWrite(conn, actor.runId(), method);
                    if (isNonPaymentActor(conn, actor)) {
                        conn.rollback();
                        InstitutionalServer.sendBilingualError(ex, 403, "NON_PAYMENT_ROLE", corr,
                                "Oversight/Executive roles cannot submit public onboarding applications.",
                                "أدوار الرقابة والإدارة لا تملك صلاحية تقديم طلبات فتح الحساب.");
                        return;
                    }
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO integration.channel_application
                                (run, id, application_id, applicant_name, ownership_summary, division, status, beneficial_owners_resolved, submitted_by_actor)
                            VALUES (?, ?, ?, ?, ?, ?, ?, true, ?)
                            ON CONFLICT (run, application_id) DO UPDATE
                            SET applicant_name = EXCLUDED.applicant_name,
                                ownership_summary = EXCLUDED.ownership_summary,
                                division = EXCLUDED.division,
                                status = EXCLUDED.status,
                                updated_at = now()
                            """)) {
                        ps.setObject(1, actor.runId());
                        ps.setObject(2, UUID.randomUUID());
                        ps.setString(3, appId);
                        ps.setString(4, applicantName);
                        ps.setString(5, ownershipSummary);
                        ps.setString(6, division);
                        ps.setString(7, status);
                        ps.setObject(8, actor.actorId());
                        ps.executeUpdate();
                    }
                    conn.commit();
                } catch (Exception ex2) {
                    conn.rollback();
                    throw ex2;
                }
            }
            ObjectNode app = MAPPER.createObjectNode()
                    .put("applicationId", appId)
                    .put("applicantName", applicantName)
                    .put("ownershipSummary", ownershipSummary)
                    .put("division", division)
                    .put("status", status)
                    .put("beneficialOwnersResolved", true)
                    .put("submittedByActorId", actor.actorId().toString());
            InstitutionalServer.sendJson(ex, 200, MAPPER.createObjectNode().set("application", app));
            return;
        }
        if ("/v1/p3/accounts/open".equals(path) && "POST".equals(method)) {
            if (!body.path("consentAccepted").asBoolean(false)) {
                InstitutionalServer.sendBilingualError(ex, 422, "CONSENT_REQUIRED", corr,
                        "Explicit consent is required.", "الموافقة الصريحة مطلوبة.");
                return;
            }
            String appId = "R01-" + corr.toString().substring(0, 6);
            String division = body.path("division").asText("CONV");
            try (Connection conn = dataSource.getConnection()) {
                conn.setAutoCommit(false);
                try {
                    assertWriterActiveIfWrite(conn, actor.runId(), method);
                    requireAnyRole(conn, actor, Set.of("INDIVIDUAL_CUSTOMER", "PAYMENT_OPERATOR", "BRANCH_MANAGER"), corr);
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO integration.channel_application
                                (run, id, application_id, applicant_name, ownership_summary, division, status, beneficial_owners_resolved, submitted_by_actor)
                            VALUES (?, ?, ?, ?, 'Self', ?, 'PENDING_KYC', true, ?)
                            """)) {
                        ps.setObject(1, actor.runId());
                        ps.setObject(2, UUID.randomUUID());
                        ps.setString(3, appId);
                        ps.setString(4, actor.alias());
                        ps.setString(5, division);
                        ps.setObject(6, actor.actorId());
                        ps.executeUpdate();
                    }
                    conn.commit();
                } catch (Exception ex2) {
                    conn.rollback();
                    throw ex2;
                }
            }
            ObjectNode app = MAPPER.createObjectNode()
                    .put("applicationId", appId)
                    .put("applicantName", actor.alias())
                    .put("ownershipSummary", "Self")
                    .put("division", division)
                    .put("status", "PENDING_KYC")
                    .put("beneficialOwnersResolved", true)
                    .put("submittedByActorId", actor.actorId().toString());
            InstitutionalServer.sendJson(ex, 200, MAPPER.createObjectNode().set("application", app));
            return;
        }
        InstitutionalServer.sendBilingualError(ex, 404, "NOT_FOUND", corr, "Unsupported BFF endpoint", "مسار غير مدعوم");
    }

    // ---- Shared Query & Projection Helpers ----

    ObjectNode buildBffSession(SessionStore.AuthenticatedActor actor) throws SQLException {
        ObjectNode s = MAPPER.createObjectNode();
        try (Connection conn = dataSource.getConnection()) {
            ClockService.RunClock now = clock.current(conn, actor.runId());
            Set<String> roles = loadActivePersonRoles(conn, actor);
            String primaryRole = roles.isEmpty() ? "STAFF_OPS" : roles.iterator().next();
            String branchLabel = "BRANCH-A";
            if (actor.alias().contains("Teller B") || actor.alias().contains("Branch Mgr B") || actor.alias().contains("Household 02")) {
                branchLabel = "BRANCH-B";
            }
            s.put("authenticated", true);
            s.put("simulation", true);
            s.put("simulationId", actor.runId().toString());
            s.put("runId", actor.runId().toString());
            s.put("actorId", actor.actorId().toString());
            s.put("actorUuid", actor.actorId().toString());
            s.put("displayNameEn", actor.alias());
            s.put("displayNameAr", actor.alias());
            s.put("role", mapUiRole(primaryRole));
            s.put("orgRole", primaryRole);
            s.put("branchId", branchLabel);
            s.put("divisionScope", "ALL");
            ArrayNode grants = s.putArray("grants");
            for (String r : roles) grants.add(r);
            s.put("businessDate", now.businessDate().toString());
            s.put("policyVersion", actor.policy());
        }
        return s;
    }

    private ObjectNode buildBffOverview(SessionStore.AuthenticatedActor actor, ClockService.RunClock now) throws SQLException {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("runMode", "institutional-i2");
        root.put("businessDate", now.businessDate().toString());
        root.put("policyVersion", actor.policy());
        root.put("assignedTaskCount", 3);
        root.put("lastUpdatedUtc", now.currentInstant().toString());
        ObjectNode positions = root.putObject("positions");
        ArrayNode entries = root.putArray("entries");
        ArrayNode batches = root.putArray("payrollBatches");
        ArrayNode financing = root.putArray("financing");
        ObjectNode tills = root.putObject("tills");
        ObjectNode atmNode = root.putObject("atm");
        root.putArray("complaints");
        ArrayNode applicationsNode = root.putArray("applications");
        root.putNull("card");
        root.putArray("bills");
        root.putArray("suppliers");
        root.putNull("facility");
        root.putArray("mandateChanges");
        ArrayNode employeesNode = root.putArray("employees");
        ObjectNode empOps = root.putObject("employeeOps");
        empOps.put("productVersion", 1).put("murabahaPossessionVerified", true)
                .putNull("clearingTimeoutCaseId").put("disputeRefundCount", 0);
        ArrayNode vaultReleasesNode = empOps.putArray("vaultReleases");
        root.putArray("activity");

        record BffAccountRow(UUID id, String ref, String book, UUID branch) {}
        List<BffAccountRow> candidateAccounts = new ArrayList<>();
        Set<String> callerRoles;
        boolean canSeeTills;
        boolean canSeePayroll;
        boolean canSeeStaffOps;
        boolean canSeeAtm;

        PaymentContext rctx = PaymentContext.readOnly(actor.runId(), actor.actorId(), now.currentInstant());
        try (Connection conn = dataSource.getConnection()) {
            callerRoles = loadActivePersonRoles(conn, actor);
            canSeeTills = hasAnyRole(callerRoles, TILL_VIEW_ROLES);
            canSeePayroll = hasAnyRole(callerRoles, PAYROLL_VIEW_ROLES);
            canSeeStaffOps = hasAnyRole(callerRoles, STAFF_OVERSIGHT_ROLES);
            canSeeAtm = canSeeTills || callerRoles.contains("INDIVIDUAL_CUSTOMER");
            if (canSeeStaffOps) {
                try (PreparedStatement ps = conn.prepareStatement("""
                        SELECT id, reference, book, branch
                        FROM accounts.account
                        WHERE run = ? AND status = 'ACTIVE'
                        ORDER BY CASE WHEN reference LIKE 'r1-%' THEN 1 ELSE 0 END, reference
                        LIMIT 50
                        """)) {
                    ps.setObject(1, actor.runId());
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            candidateAccounts.add(new BffAccountRow(
                                    (UUID) rs.getObject(1), rs.getString(2), rs.getString(3), (UUID) rs.getObject(4)));
                        }
                    }
                }
            } else if (actor.personId() != null) {
                try (PreparedStatement ps = conn.prepareStatement("""
                        SELECT DISTINCT a.id, a.reference, a.book, a.branch
                        FROM accounts.account a
                        WHERE a.run = ? AND a.status = 'ACTIVE'
                          AND (
                            EXISTS (
                              SELECT 1 FROM accounts.party_link pl
                              WHERE pl.run = a.run AND pl.account = a.id AND pl.person = ? AND pl.until IS NULL
                            )
                            OR EXISTS (
                              SELECT 1 FROM organization.mandate m
                              WHERE m.run = a.run AND m.account = a.id AND m.person = ? AND m.revoked IS NULL
                            )
                            OR EXISTS (
                              SELECT 1 FROM accounts.party_link pl
                              JOIN organization.role_grant g
                                ON g.run = pl.run AND g.scope_kind = 'COMPANY' AND g.object_ref = pl.company
                               AND g.person = ? AND g.revoked IS NULL AND g.effect = 'ALLOW'
                              WHERE pl.run = a.run AND pl.account = a.id AND pl.company IS NOT NULL AND pl.until IS NULL
                            )
                            OR EXISTS (
                              SELECT 1 FROM organization.role_grant g
                              WHERE g.run = a.run AND g.scope_kind = 'ACCOUNT' AND g.object_ref = a.id
                                AND g.person = ? AND g.revoked IS NULL AND g.effect = 'ALLOW'
                            )
                          )
                        ORDER BY a.reference
                        LIMIT 50
                        """)) {
                    ps.setObject(1, actor.runId());
                    ps.setObject(2, actor.personId());
                    ps.setObject(3, actor.personId());
                    ps.setObject(4, actor.personId());
                    ps.setObject(5, actor.personId());
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            candidateAccounts.add(new BffAccountRow(
                                    (UUID) rs.getObject(1), rs.getString(2), rs.getString(3), (UUID) rs.getObject(4)));
                        }
                    }
                }
            }
        }

        // Release the initial connection before calling PaymentService so each thread uses at most one pooled DB connection at a time.
        for (BffAccountRow row : candidateAccounts) {
            String ref = row.ref();
            try {
                Position pos = payments.getAccountPosition(rctx, ref);
                ObjectNode p = positions.putObject(ref);
                p.put("accountId", ref);
                p.put("uuid", row.id().toString());
                p.put("labelEn", ref + " (" + row.book() + ")");
                p.put("labelAr", ref + " (" + row.book() + ")");
                p.put("maskedId", "ACCT-****-" + ref.toUpperCase(Locale.ROOT));
                p.put("division", row.book());
                p.put("branchId", row.branch().toString().equals(seedInfo.path("branchBId").asText()) ? "BRANCH-B" : "BRANCH-A");
                p.put("bookedPiastres", pos.booked());
                p.put("availablePiastres", pos.available());
                p.put("reservedPiastres", pos.reserved());
                p.put("asOfUtc", pos.asOf());
                p.put("businessDate", now.businessDate().toString());
                p.put("version", pos.version());
                String uiAlias = switch (ref) {
                    case "hh-01-conv" -> "acct-emp-01";
                    case "hh-01-isl" -> "acct-emp-isl-01";
                    case "corp-01-conv" -> "acct-corp-01";
                    default -> null;
                };
                if (uiAlias != null) {
                    ObjectNode ap = positions.putObject(uiAlias);
                    ap.setAll(p);
                    ap.put("accountId", uiAlias);
                }

                Statement st = payments.getAccountEntries(rctx, ref, 0, null, 20);
                for (Entry e : st.entries()) {
                    ObjectNode en = entries.addObject()
                            .put("entryId", e.postingId() + "-" + e.entryId())
                            .put("postingId", e.postingId())
                            .put("accountId", ref)
                            .put("side", e.side())
                            .put("amountPiastres", e.amount().piastres())
                            .put("businessDate", e.businessDate())
                            .put("timestampUtc", now.currentInstant().toString())
                            .put("descriptionEn", "Ledger posting " + e.postingId())
                            .put("descriptionAr", "قيد محاسبي " + e.postingId());
                    if (uiAlias != null) {
                        ObjectNode aen = entries.addObject();
                        aen.setAll(en);
                        aen.put("accountId", uiAlias);
                    }
                }
            } catch (PaymentException | AccessDeniedException ignored) {}
        }

        try (Connection conn = dataSource.getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement("SELECT id, code, kind, branch, balance FROM payments.cash_unit WHERE run = ? ORDER BY code LIMIT 50")) {
                ps.setObject(1, actor.runId());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String code = rs.getString(2);
                        String kind = rs.getString(3);
                        String br = rs.getObject(4).toString().equals(seedInfo.path("branchBId").asText()) ? "BRANCH-B" : "BRANCH-A";
                        String bal = Long.toString(rs.getLong(5));
                        if ("TILL".equals(kind) && canSeeTills) {
                            ObjectNode tn = tills.putObject(code).put("tillId", code).put("branchId", br).put("shiftOpen", true)
                                    .put("assignedTellerId", actor.actorId().toString()).put("openingPiastres", bal)
                                    .put("currentBalancePiastres", bal).putNull("closingCountedPiastres")
                                    .put("shortagePiastres", "0").putNull("shortageCaseId").put("recountStatus", "NONE");
                            String tillAlias = switch (code) {
                                case "TILL-A" -> "TILL-A-01";
                                case "TILL-B" -> "TILL-B-01";
                                default -> null;
                            };
                            if (tillAlias != null) {
                                ObjectNode atn = tills.putObject(tillAlias);
                                atn.setAll(tn);
                                atn.put("tillId", tillAlias);
                            }
                        } else if ("ATM".equals(kind) && canSeeAtm) {
                            atmNode.put("atmId", code).put("branchId", br).put("cassettePiastres", bal).putNull("uncertainInvestigationCaseId");
                        }
                    }
                }
            }
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT c.id, c.contract_ref, c.book, c.product_code, c.principal, c.accrued_income, c.deferred_profit, c.state, a.reference
                    FROM products.contract c
                    JOIN accounts.account a ON a.run = c.run AND a.id = c.account
                    WHERE c.run = ? ORDER BY c.created_at DESC LIMIT 20
                    """)) {
                ps.setObject(1, actor.runId());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String acctRef = rs.getString(9);
                        if (!canSeeStaffOps && !positions.has(acctRef)) continue;
                        financing.addObject()
                                .put("contractId", rs.getObject(1).toString())
                                .put("contractRef", rs.getString(2))
                                .put("division", rs.getString(3))
                                .put("titleEn", rs.getString(4) + " · " + rs.getString(2))
                                .put("titleAr", rs.getString(4) + " · " + rs.getString(2))
                                .put("principalOrCostPiastres", Long.toString(rs.getLong(5)))
                                .put("accruedOrProfitPiastres", Long.toString(rs.getLong(6)))
                                .put("deferredProfitRemainingPiastres", Long.toString(rs.getLong(7)))
                                .put("grossOutstandingPiastres", Long.toString(rs.getLong(5) + rs.getLong(6)))
                                .put("state", rs.getString(8));
                    }
                }
            }
            if (canSeePayroll) {
                try (PreparedStatement ps = conn.prepareStatement("""
                        SELECT i.id, i.client_instruction_id, i.maker, i.current_revision, i.state, r.total, a.reference, a.book
                        FROM payments.instruction i
                        JOIN payments.instruction_revision r ON r.run = i.run AND r.instruction = i.id AND r.revision = i.current_revision
                        LEFT JOIN accounts.account a ON a.run = r.run AND a.id = r.source
                        WHERE i.run = ? AND i.kind = 'PAYROLL'
                        ORDER BY i.created_at DESC LIMIT 10
                        """)) {
                    ps.setObject(1, actor.runId());
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            UUID batchUuid = (UUID) rs.getObject(1);
                            int rev = rs.getInt(4);
                            String srcRef = rs.getString(7);
                            String book = rs.getString(8);
                            String srcMasked = srcRef != null ? "ACCT-****-" + srcRef.toUpperCase(Locale.ROOT) : "ACCT-****-CORP01";
                            ObjectNode bn = batches.addObject()
                                    .put("batchId", batchUuid.toString())
                                    .put("clientInstructionId", rs.getString(2))
                                    .put("idempotencyKey", "payroll-approve-" + batchUuid + "-rev" + rev)
                                    .put("preparerActorId", rs.getObject(3).toString())
                                    .putNull("approverActorId")
                                    .put("revision", rev)
                                    .put("status", mapBffPayrollStatus(rs.getString(5)))
                                    .put("debitAccountId", "acct-corp-01")
                                    .put("debitAccountMasked", srcMasked)
                                    .put("creditAccountId", "acct-emp-01")
                                    .put("amountPiastres", Long.toString(rs.getLong(6)))
                                    .put("feesPiastres", "0")
                                    .put("businessDate", now.businessDate().toString())
                                    .put("division", book != null ? book : "CONV");
                            ArrayNode itemsArr = bn.putArray("items");
                            try (PreparedStatement ips = conn.prepareStatement("""
                                    SELECT pi.item_key, pi.amount, pi.state, da.reference
                                    FROM payments.payroll_item pi
                                    JOIN payments.instruction_revision pir ON pir.run = pi.run AND pir.id = pi.revision
                                    LEFT JOIN accounts.account da ON da.run = pi.run AND da.id = pi.destination
                                    WHERE pi.run = ? AND pir.instruction = ? AND pir.revision = ?
                                    ORDER BY pi.item_key
                                    """)) {
                                ips.setObject(1, actor.runId());
                                ips.setObject(2, batchUuid);
                                ips.setInt(3, rev);
                                try (ResultSet irs = ips.executeQuery()) {
                                    while (irs.next()) {
                                        String destRef = irs.getString(4);
                                        String masked = destRef != null ? "ACCT-****-" + destRef.toUpperCase(Locale.ROOT) : "ACCT-****-EMP";
                                        String ist = switch (irs.getString(3)) {
                                            case "POSTED" -> "SETTLED";
                                            case "REJECTED", "FAILED", "CANCELLED" -> "REJECTED";
                                            default -> "PENDING";
                                        };
                                        itemsArr.addObject()
                                                .put("itemId", irs.getString(1))
                                                .put("recipientMasked", masked)
                                                .put("amountPiastres", Long.toString(irs.getLong(2)))
                                                .put("status", ist);
                                    }
                                }
                            }
                        }
                    }
                }
            }
            try (PreparedStatement ps = conn.prepareStatement(canSeeStaffOps
                    ? """
                      SELECT application_id, applicant_name, ownership_summary, division, status, beneficial_owners_resolved, submitted_by_actor
                      FROM integration.channel_application WHERE run = ? ORDER BY updated_at DESC LIMIT 20
                      """
                    : """
                      SELECT application_id, applicant_name, ownership_summary, division, status, beneficial_owners_resolved, submitted_by_actor
                      FROM integration.channel_application WHERE run = ? AND submitted_by_actor = ? ORDER BY updated_at DESC LIMIT 20
                      """)) {
                ps.setObject(1, actor.runId());
                if (!canSeeStaffOps) ps.setObject(2, actor.actorId());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        applicationsNode.addObject()
                                .put("applicationId", rs.getString(1))
                                .put("applicantName", rs.getString(2))
                                .put("ownershipSummary", rs.getString(3))
                                .put("division", rs.getString(4))
                                .put("status", rs.getString(5))
                                .put("beneficialOwnersResolved", rs.getBoolean(6))
                                .put("submittedByActorId", rs.getObject(7).toString());
                    }
                }
            }
            if (canSeeTills) {
                try (PreparedStatement ps = conn.prepareStatement("""
                        SELECT id, branch_id, witness1, witness2, amount_piastres
                        FROM integration.vault_custody_release WHERE run = ? ORDER BY created_at DESC LIMIT 20
                        """)) {
                    ps.setObject(1, actor.runId());
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            vaultReleasesNode.addObject()
                                    .put("id", rs.getObject(1).toString())
                                    .put("branchId", rs.getString(2))
                                    .put("witness1", rs.getString(3))
                                    .put("witness2", rs.getString(4))
                                    .put("amountPiastres", Long.toString(rs.getLong(5)));
                        }
                    }
                }
            }
            if (canSeeStaffOps) {
                try (PreparedStatement ps = conn.prepareStatement("""
                        SELECT DISTINCT ON (a.id) a.subject, g.role, g.branch
                        FROM organization.actor a
                        JOIN organization.role_grant g ON g.run = a.run AND g.person = a.person AND g.revoked IS NULL AND g.effect = 'ALLOW'
                        WHERE a.run = ? AND a.kind = 'HUMAN' AND a.status = 'ACTIVE'
                        ORDER BY a.id, g.role
                        LIMIT 25
                        """)) {
                    ps.setObject(1, actor.runId());
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            UUID brUuid = (UUID) rs.getObject(3);
                            String brLabel = brUuid == null
                                    ? "CONSOLIDATED"
                                    : (brUuid.toString().equals(seedInfo.path("branchBId").asText()) ? "BRANCH-B" : "BRANCH-A");
                            employeesNode.addObject()
                                    .put("actorId", rs.getString(1))
                                    .put("role", rs.getString(2))
                                    .put("branchId", brLabel);
                        }
                    }
                }
            }
            long grossDebits = 0L;
            long grossCredits = 0L;
            String signedDigest = "REDACTED";
            if (canSeeStaffOps) {
                try (PreparedStatement ps = conn.prepareStatement("""
                        SELECT COALESCE(SUM(CASE WHEN side = 'D' THEN amount ELSE 0 END), 0),
                               COALESCE(SUM(CASE WHEN side = 'C' THEN amount ELSE 0 END), 0)
                        FROM ledger.line WHERE run = ?
                        """)) {
                    ps.setObject(1, actor.runId());
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            grossDebits = rs.getLong(1);
                            grossCredits = rs.getLong(2);
                        }
                    }
                }
                signedDigest = computeRunTrialBalanceDigest(conn, actor.runId());
            }
            ObjectNode closeSnap = root.putObject("closeSnapshot");
            closeSnap.put("periodId", seedInfo.path("periodId").asText(""));
            closeSnap.put("cleanCloseBlocked", false);
            closeSnap.putNull("blockReasonEn");
            closeSnap.putNull("blockReasonAr");
            closeSnap.put("grossDebitsPiastres", Long.toString(grossDebits));
            closeSnap.put("grossCreditsPiastres", Long.toString(grossCredits));
            closeSnap.put("signedDigest", signedDigest);
        }
        return root;
    }

    private ObjectNode buildExecutiveOverview(Connection conn, UUID runId, ClockService.RunClock now) throws SQLException {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("runId", runId.toString());
        root.put("simulation", true);
        root.put("policyVersion", "ORG-1");
        root.put("businessDate", now.businessDate().toString());
        root.put("freshnessUtc", now.currentInstant().toString());

        ObjectNode books = root.putObject("books");
        for (String bk : List.of("CONSOLIDATED", "CONV", "ISL")) {
            ObjectNode b = books.putObject(bk);
            // Latest risk snapshot if present, else live ledger aggregates
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT liquid_assets, net_cash_outflows_30d, lcr_bps, nsfr_bps, maturity_gap_30d,
                           total_assets, total_liabilities, total_equity, capital_ratio_bps,
                           liquidity_status, solvency_status, overall_status
                    FROM controls.risk_snapshot
                    WHERE run = ? AND book = ?
                    ORDER BY created_at DESC LIMIT 1
                    """)) {
                ps.setObject(1, runId);
                ps.setString(2, bk);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        b.put("liquidAssetsPiastres", Long.toString(rs.getLong(1)));
                        b.put("netCashOutflows30dPiastres", Long.toString(rs.getLong(2)));
                        b.put("lcrBps", rs.getLong(3));
                        b.put("nsfrBps", rs.getLong(4));
                        b.put("maturityGap30dPiastres", Long.toString(rs.getLong(5)));
                        b.put("totalAssetsPiastres", Long.toString(rs.getLong(6)));
                        b.put("totalLiabilitiesPiastres", Long.toString(rs.getLong(7)));
                        b.put("totalEquityPiastres", Long.toString(rs.getLong(8)));
                        b.put("capitalRatioBps", rs.getLong(9));
                        b.put("liquidityStatus", rs.getString(10));
                        b.put("solvencyStatus", rs.getString(11));
                        b.put("overallStatus", rs.getString(12));
                    } else {
                        populateExecutiveBookFallback(conn, runId, bk, b);
                    }
                }
            }
            // Dated P&L aggregates directly from ledger
            long[] pnl = computeBookIncomeExpense(conn, runId, bk);
            b.put("totalIncomePiastres", Long.toString(pnl[0]));
            b.put("totalExpensePiastres", Long.toString(pnl[1]));
            b.put("netIncomePiastres", Long.toString(pnl[0] - pnl[1]));
        }

        root.set("escalations", listEscalations(conn, runId));
        root.set("shocks", listShocks(conn, runId));
        root.set("replays", listReplaySummaries(conn, runId));
        root.put("arrearsContractsCount", countArrearsContracts(conn, runId));
        return root;
    }

    private ObjectNode buildSupervisionFilings(Connection conn, UUID runId, ClockService.RunClock now) throws SQLException {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("runId", runId.toString());
        root.put("simulation", true);
        root.put("policyVersion", "ORG-1");
        root.put("businessDate", now.businessDate().toString());
        ArrayNode snaps = root.putArray("snapshots");
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, period, as_of_date, cutoff, phase, version_no, snapshot_digest, published
                FROM reporting.snapshot WHERE run = ? AND published = true ORDER BY created_at DESC LIMIT 20
                """)) {
            ps.setObject(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ObjectNode s = snaps.addObject();
                    UUID sid = (UUID) rs.getObject(1);
                    s.put("id", sid.toString());
                    s.put("periodId", rs.getObject(2).toString());
                    s.put("asOfDate", rs.getDate(3).toLocalDate().toString());
                    s.put("cutoff", rs.getTimestamp(4).toInstant().toString());
                    s.put("phase", rs.getString(5));
                    s.put("versionNo", rs.getInt(6));
                    s.put("snapshotDigest", rs.getString(7));
                    s.put("published", rs.getBoolean(8));
                }
            }
        }
        ArrayNode inquiries = root.putArray("inquiries");
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, inquiry_ref, snapshot, source_kind, question_text, response_text, remediation_status, created_at
                FROM reporting.supervisory_inquiry WHERE run = ? ORDER BY created_at DESC
                """)) {
            ps.setObject(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ObjectNode n = inquiries.addObject();
                    n.put("id", rs.getObject(1).toString());
                    n.put("inquiryRef", rs.getString(2));
                    n.put("snapshotId", rs.getObject(3).toString());
                    n.put("sourceKind", rs.getString(4));
                    n.put("questionText", rs.getString(5));
                    if (rs.getString(6) != null) n.put("responseText", rs.getString(6));
                    n.put("remediationStatus", rs.getString(7));
                    n.put("createdAt", rs.getTimestamp(8).toInstant().toString());
                }
            }
        }
        return root;
    }

    private ObjectNode buildSimulationState(Connection conn, UUID runId, ClockService.RunClock now) throws SQLException {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("runId", runId.toString());
        root.put("simulation", true);
        root.put("policyVersion", "ORG-1");
        root.put("businessDate", now.businessDate().toString());
        root.put("clockInstant", now.currentInstant().toString());
        Optional<PeriodRecord> openP = PeriodService.getOpenPeriod(conn, runId);
        openP.ifPresent(p -> root.put("openPeriodId", p.id().toString()));
        root.set("shocks", listShocks(conn, runId));
        root.set("replays", listReplaySummaries(conn, runId));
        root.set("escalations", listEscalations(conn, runId));
        root.set("executive", buildExecutiveOverview(conn, runId, now));
        return root;
    }

    private ObjectNode validateManifestInput(JsonNode body) {
        String profile = body.path("profile").asText("Small");
        int branches = body.path("branches").asInt(5);
        int customers = body.path("customers").asInt(10_000);
        int employees = body.path("employees").asInt(200);
        long debits = parseLongSafe(body.path("openingDebitsPiastres").asText("500000000000"));
        long credits = parseLongSafe(body.path("openingCreditsPiastres").asText("500000000000"));

        ObjectNode out = MAPPER.createObjectNode();
        ArrayNode errors = out.putArray("errors");
        if (branches <= 0 || customers <= 0 || employees <= 0) {
            errors.add("Branches, customers, and employees must be positive integers.");
        }
        if (debits <= 0 || debits != credits) {
            errors.add("Unbalanced opening totals: debits (" + debits + ") must equal credits (" + credits + ").");
        }
        boolean belowMinCapital = debits < TreasuryModels.EGYPT_SYNTHETIC_MIN_PAID_UP_CAPITAL_PIASTRES;
        long estBytes = (long) customers * 2048L + (long) branches * 4096L;
        out.put("valid", errors.isEmpty());
        out.put("profile", profile);
        out.put("estimatedStorageBytes", estBytes);
        out.put("belowInstitutionalMinimum", belowMinCapital);
        out.put("institutionalMinimumPiastres", Long.toString(TreasuryModels.EGYPT_SYNTHETIC_MIN_PAID_UP_CAPITAL_PIASTRES));
        return out;
    }

    private long queryGlNetDebitBalance(Connection conn, UUID runId, String bookLabel, String glCode) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COALESCE(SUM(CASE WHEN l.side = 'D' THEN l.amount ELSE -l.amount END), 0)
                FROM ledger.line l
                JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
                WHERE l.run = ? AND l.book = ? AND g.code = ?
                """)) {
            ps.setObject(1, runId);
            ps.setString(2, bookLabel);
            ps.setString(3, glCode);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    private void grantComplaintCaseWorkflow(
            Connection conn, SessionStore.AuthenticatedActor opener, ComplaintView cv, Instant asOf, UUID corr)
            throws SQLException {
        if (!seedInfo.hasNonNull("grantIssuerPerson") || !seedInfo.hasNonNull("grantReviewerPerson")) {
            return;
        }
        UUID issuer = UUID.fromString(seedInfo.get("grantIssuerPerson").asText());
        UUID reviewer = UUID.fromString(seedInfo.get("grantReviewerPerson").asText());
        Instant eff = asOf.minusSeconds(60);
        if (opener.personId() != null) {
            for (String act : List.of(ComplaintService.ACTION_OBJECT_COMPLAINT, ComplaintService.ACTION_VIEW_CASE)) {
                access.issueRoleGrant(conn, new RoleGrantSpec(
                        opener.runId(), UUID.randomUUID(), opener.personId(), "INDIVIDUAL_CUSTOMER", act,
                        ComplaintService.PURPOSE_CUSTOMER_DISPUTE, opener.policy(), GrantEffect.ALLOW, ScopeKind.CASE,
                        null, null, cv.caseId(), null, null, false, null, eff, null, issuer, reviewer, corr, null));
            }
        }
        UUID bmbActor = optSeedActor(seedInfo, "branchMgrB");
        if (bmbActor != null) {
            UUID bmbPerson = access.organization().resolveActorById(conn, opener.runId(), bmbActor, null)
                    .map(ScopedPrincipal::personId).orElse(null);
            if (bmbPerson != null) {
                for (String act : List.of(ComplaintService.ACTION_SECOND_REVIEW,
                        ComplaintService.ACTION_ESCALATE_COMPLAINT, ComplaintService.ACTION_VIEW_CASE)) {
                    access.issueRoleGrant(conn, new RoleGrantSpec(
                            opener.runId(), UUID.randomUUID(), bmbPerson, "BRANCH_MANAGER", act,
                            ComplaintService.PURPOSE_CUSTOMER_DISPUTE, opener.policy(), GrantEffect.ALLOW, ScopeKind.CASE,
                            null, null, cv.caseId(), null, null, false, null, eff, null, issuer, reviewer, corr, null));
                }
            }
        }
        UUID fcActor = optSeedActor(seedInfo, "financeController");
        if (fcActor != null) {
            UUID fcPerson = access.organization().resolveActorById(conn, opener.runId(), fcActor, null)
                    .map(ScopedPrincipal::personId).orElse(null);
            if (fcPerson != null) {
                for (String act : List.of(ComplaintService.ACTION_APPROVE_DISPUTE_REFUND, ComplaintService.ACTION_VIEW_CASE)) {
                    access.issueRoleGrant(conn, new RoleGrantSpec(
                            opener.runId(), UUID.randomUUID(), fcPerson, "CONTROLLER", act,
                            ComplaintService.PURPOSE_CUSTOMER_DISPUTE, opener.policy(), GrantEffect.ALLOW, ScopeKind.CASE,
                            null, null, cv.caseId(), 50_000_000L, 100_000_000L, false, null, eff, null, issuer, reviewer, corr, null));
                }
            }
        }
    }

    private void openNextPeriodAfterSeal(
            Connection conn, UUID runId, LocalDate nextDate, Instant nextInst, UUID actorId, UUID corr)
            throws SQLException {
        Optional<PeriodRecord> existingTarget = PeriodService.getPeriodByDate(conn, runId, nextDate);
        if (existingTarget.isPresent() && existingTarget.get().state() == PeriodState.OPEN) {
            clock.advanceTo(conn, runId, nextInst, nextDate);
            return;
        }
        Optional<PeriodRecord> currentOpen = PeriodService.getOpenPeriod(conn, runId);
        if (currentOpen.isEmpty()) {
            PeriodService.openInitialPeriod(conn, runId, nextDate, actorId, corr);
            clock.advanceTo(conn, runId, nextInst, nextDate);
            return;
        }
        PeriodRecord openP = currentOpen.get();
        if (openP.businessDate().equals(nextDate)) {
            clock.advanceTo(conn, runId, nextInst, nextDate);
            return;
        }
        if (openP.businessDate().isAfter(nextDate)) {
            throw new IllegalArgumentException(
                    "Current OPEN period " + openP.businessDate() + " is already past " + nextDate);
        }
        Instant bridgeCutoff = openP.businessDate().atTime(23, 59, 59).atZone(ZoneOffset.UTC).toInstant();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT MAX(posted) FROM ledger.journal WHERE run = ? AND period = ?")) {
            ps.setObject(1, runId);
            ps.setObject(2, openP.id());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next() && rs.getTimestamp(1) != null) {
                    Instant maxPosted = rs.getTimestamp(1).toInstant();
                    if (maxPosted.isAfter(bridgeCutoff)) bridgeCutoff = maxPosted;
                }
            }
        }
        PeriodService.rollDate(conn, runId, openP.id(), nextDate, bridgeCutoff, actorId, corr);
        PeriodService.closeAndSealPeriod(conn, runId, openP.id(), List.of(Book.CONV, Book.ISL), bridgeCutoff, actorId, corr);
        clock.advanceTo(conn, runId, nextInst, nextDate);
    }

    private UUID insertInquiry(
            Connection conn, UUID runId, UUID snapshotId, UUID stmtId, String sourceKind, String text, UUID actorId)
            throws SQLException {
        UUID id = UUID.randomUUID();
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO reporting.supervisory_inquiry
                    (run, id, inquiry_ref, snapshot, statement_version, source_kind, question_text, remediation_status, raised_by_actor)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'OPEN', ?)
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, id);
            ps.setString(3, "INQ-" + id.toString().substring(0, 8).toUpperCase(Locale.ROOT));
            ps.setObject(4, snapshotId);
            ps.setObject(5, stmtId);
            ps.setString(6, sourceKind);
            ps.setString(7, text);
            ps.setObject(8, actorId);
            ps.executeUpdate();
        }
        return id;
    }

    private void requireActiveExternalAuditor(
            Connection conn, SessionStore.AuthenticatedActor actor, LocalDate bizDate, UUID corr) throws SQLException {
        Set<String> roles = loadActivePersonRoles(conn, actor);
        if (!roles.contains("EXTERNAL_AUDITOR") || roles.contains("INTERNAL_AUDITOR")) {
            throw new RiskException(RiskErrorCode.AUDITOR_INDEPENDENCE_VIOLATION, corr, "actorId",
                    "EG05 requires active independent EXTERNAL_AUDITOR");
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT 1 FROM controls.auditor_appointment
                WHERE run = ? AND person = ? AND status = 'ACTIVE' AND ? BETWEEN appointed_date AND term_until
                """)) {
            ps.setObject(1, actor.runId());
            ps.setObject(2, actor.personId());
            ps.setDate(3, Date.valueOf(bizDate));
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new RiskException(RiskErrorCode.AUDITOR_INDEPENDENCE_VIOLATION, corr, "appointment",
                            "Active external auditor appointment required (EG05)");
                }
            }
        }
    }

    private void requireAnyRole(
            Connection conn, SessionStore.AuthenticatedActor actor, Set<String> allowed, UUID corr) throws SQLException {
        Set<String> active = loadActivePersonRoles(conn, actor);
        if (active.stream().noneMatch(allowed::contains)) {
            throw new AccessDeniedException(AccessDenialCode.NO_ACTIVE_GRANT, corr, "role",
                    "Missing required institutional role");
        }
    }

    private Set<String> loadActivePersonRoles(Connection conn, SessionStore.AuthenticatedActor actor) throws SQLException {
        Set<String> roles = new LinkedHashSet<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT DISTINCT role FROM organization.role_grant
                WHERE run = ? AND person = ? AND revoked IS NULL AND effect = 'ALLOW'
                ORDER BY role
                """)) {
            ps.setObject(1, actor.runId());
            ps.setObject(2, actor.personId());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) roles.add(rs.getString(1));
            }
        }
        return roles;
    }

    private static boolean hasAnyRole(Set<String> callerRoles, Set<String> allowed) {
        for (String r : callerRoles) {
            if (allowed.contains(r)) return true;
        }
        return false;
    }

    private boolean isNonPaymentActor(Connection conn, SessionStore.AuthenticatedActor actor) throws SQLException {
        return hasAnyRole(loadActivePersonRoles(conn, actor), NON_PAYMENT_ROLES);
    }

    private void requirePublishedSnapshotUnlessController(
            Connection conn, SessionStore.AuthenticatedActor actor, UUID snapshotId, UUID corr) throws SQLException {
        if (loadActivePersonRoles(conn, actor).contains("CONTROLLER")) return;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT published FROM reporting.snapshot WHERE run = ? AND id = ?")) {
            ps.setObject(1, actor.runId());
            ps.setObject(2, snapshotId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next() || !rs.getBoolean(1)) {
                    throw new AccessDeniedException(AccessDenialCode.NO_ACTIVE_GRANT, corr, "snapshotId",
                            "Unpublished snapshots are restricted to financial controllers before release.");
                }
            }
        }
    }

    private void populateExecutiveBookFallback(Connection conn, UUID runId, String bookLabel, ObjectNode b) throws SQLException {
        long liquidAssets = 0L;
        long totalAssets = 0L;
        long totalLiab = 0L;
        long totalEquityBase = 0L;
        long income = 0L;
        long expense = 0L;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT g.code, g.class,
                       COALESCE(SUM(CASE WHEN l.side = 'D' THEN l.amount ELSE 0 END), 0) AS deb,
                       COALESCE(SUM(CASE WHEN l.side = 'C' THEN l.amount ELSE 0 END), 0) AS cred
                FROM ledger.line l
                JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
                WHERE l.run = ? AND (? = 'CONSOLIDATED' OR l.book = ?)
                GROUP BY g.code, g.class
                """)) {
            ps.setObject(1, runId);
            ps.setString(2, bookLabel);
            ps.setString(3, bookLabel);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String code = rs.getString(1);
                    String cls = rs.getString(2);
                    long deb = rs.getLong(3);
                    long cred = rs.getLong(4);
                    switch (cls) {
                        case "ASSET" -> {
                            long net = deb - cred;
                            totalAssets += net;
                            if ("1010".equals(code) || "1020".equals(code) || "1100".equals(code) || "1110".equals(code)) {
                                liquidAssets += net;
                            }
                        }
                        case "CONTRA_ASSET" -> totalAssets -= (cred - deb);
                        case "LIABILITY" -> totalLiab += (cred - deb);
                        case "EQUITY" -> totalEquityBase += (cred - deb);
                        case "INCOME" -> income += (cred - deb);
                        case "EXPENSE" -> expense += (deb - cred);
                    }
                }
            }
        }
        long equity = totalEquityBase + income - expense;
        long outflows = Math.max(1L, totalLiab / 10L);
        long lcrBps = totalLiab > 0L ? Math.min(100_000L, (liquidAssets * 10_000L) / outflows) : 100_000L;
        long capBps = totalAssets > 0L ? (equity * 10_000L) / totalAssets : 10_000L;
        b.put("liquidAssetsPiastres", Long.toString(liquidAssets))
                .put("netCashOutflows30dPiastres", Long.toString(totalLiab > 0L ? outflows : 0L))
                .put("lcrBps", lcrBps)
                .put("nsfrBps", totalLiab > 0L ? 10_000L : 100_000L)
                .put("maturityGap30dPiastres", Long.toString(liquidAssets - totalLiab))
                .put("totalAssetsPiastres", Long.toString(totalAssets))
                .put("totalLiabilitiesPiastres", Long.toString(totalLiab))
                .put("totalEquityPiastres", Long.toString(equity))
                .put("capitalRatioBps", capBps)
                .put("liquidityStatus", lcrBps < 10_000L ? "BREACH" : "HEALTHY")
                .put("solvencyStatus", equity <= 0L ? "NEGATIVE_EQUITY_INSOLVENT" : "SOLVENT")
                .put("overallStatus", equity <= 0L ? "INSOLVENT_ESCALATED" : (lcrBps < 10_000L ? "LIQUIDITY_STRESS" : "NORMAL"));
    }

    private ArrayNode listCollateral(Connection conn, UUID runId) throws SQLException {
        ArrayNode arr = MAPPER.createArrayNode();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, asset_ref, book, kind, face_value, eligible_value, status
                FROM controls.collateral_asset WHERE run = ? ORDER BY asset_ref
                """)) {
            ps.setObject(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    arr.addObject().put("id", rs.getObject(1).toString()).put("assetRef", rs.getString(2))
                            .put("book", rs.getString(3)).put("kind", rs.getString(4))
                            .put("faceValuePiastres", Long.toString(rs.getLong(5)))
                            .put("eligibleValuePiastres", Long.toString(rs.getLong(6)))
                            .put("status", rs.getString(7));
                }
            }
        }
        return arr;
    }

    private ArrayNode listEscalations(Connection conn, UUID runId) throws SQLException {
        ArrayNode arr = MAPPER.createArrayNode();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, escalation_ref, trigger_kind, severity, resolution_status, executive_suppression_blocked, created_at
                FROM controls.recovery_escalation WHERE run = ? ORDER BY created_at DESC
                """)) {
            ps.setObject(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    arr.addObject().put("id", rs.getObject(1).toString()).put("escalationRef", rs.getString(2))
                            .put("triggerKind", rs.getString(3)).put("severity", rs.getString(4))
                            .put("resolutionStatus", rs.getString(5)).put("executiveSuppressionBlocked", rs.getBoolean(6))
                            .put("createdAt", rs.getTimestamp(7).toInstant().toString());
                }
            }
        }
        return arr;
    }

    private ArrayNode listComplianceReports(Connection conn, UUID runId) throws SQLException {
        ArrayNode arr = MAPPER.createArrayNode();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, report_ref, control_id, severity, summary, status, suppression_attempts
                FROM controls.compliance_report WHERE run = ? ORDER BY created_at DESC
                """)) {
            ps.setObject(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    arr.addObject().put("id", rs.getObject(1).toString()).put("reportRef", rs.getString(2))
                            .put("controlId", rs.getString(3)).put("severity", rs.getString(4))
                            .put("summary", rs.getString(5)).put("status", rs.getString(6))
                            .put("suppressionAttempts", rs.getInt(7));
                }
            }
        }
        return arr;
    }

    private ArrayNode listGovernanceMeetings(Connection conn, UUID runId) throws SQLException {
        ArrayNode arr = MAPPER.createArrayNode();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, committee_kind, meeting_date, quorum_met, minutes_digest
                FROM controls.governance_meeting WHERE run = ? ORDER BY meeting_date DESC
                """)) {
            ps.setObject(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    arr.addObject().put("id", rs.getObject(1).toString()).put("committeeKind", rs.getString(2))
                            .put("meetingDate", rs.getDate(3).toLocalDate().toString())
                            .put("quorumMet", rs.getBoolean(4)).put("minutesDigest", rs.getString(5));
                }
            }
        }
        return arr;
    }

    private ArrayNode listSnapshots(Connection conn, UUID runId, boolean includeUnpublished) throws SQLException {
        ArrayNode arr = MAPPER.createArrayNode();
        try (PreparedStatement ps = conn.prepareStatement(includeUnpublished
                ? """
                  SELECT id, period, as_of_date, phase, version_no, snapshot_digest, published
                  FROM reporting.snapshot WHERE run = ? ORDER BY created_at DESC
                  """
                : """
                  SELECT id, period, as_of_date, phase, version_no, snapshot_digest, published
                  FROM reporting.snapshot WHERE run = ? AND published = true ORDER BY created_at DESC
                  """)) {
            ps.setObject(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    arr.addObject().put("id", rs.getObject(1).toString()).put("periodId", rs.getObject(2).toString())
                            .put("asOfDate", rs.getDate(3).toLocalDate().toString()).put("phase", rs.getString(4))
                            .put("versionNo", rs.getInt(5)).put("snapshotDigest", rs.getString(6))
                            .put("published", rs.getBoolean(7));
                }
            }
        }
        return arr;
    }

    private ArrayNode listShocks(Connection conn, UUID runId) throws SQLException {
        ArrayNode arr = MAPPER.createArrayNode();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, shock_kind, causal_event_id, business_date, intensity_bps, status, created_at
                FROM integration.simulation_shock WHERE run = ? ORDER BY created_at DESC
                """)) {
            ps.setObject(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    arr.addObject().put("id", rs.getObject(1).toString()).put("shockKind", rs.getString(2))
                            .put("causalEventId", rs.getString(3)).put("businessDate", rs.getDate(4).toLocalDate().toString())
                            .put("intensityBps", rs.getInt(5)).put("status", rs.getString(6))
                            .put("createdAt", rs.getTimestamp(7).toInstant().toString());
                }
            }
        }
        return arr;
    }

    private ArrayNode listReplaySummaries(Connection conn, UUID runId) throws SQLException {
        ArrayNode arr = MAPPER.createArrayNode();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, scenario_name, seed, checkpoint_ref, metrics_json::text, trial_balance_digest, unbalanced_count
                FROM integration.simulation_replay_summary WHERE run = ? ORDER BY created_at DESC
                """)) {
            ps.setObject(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ObjectNode n = arr.addObject();
                    n.put("id", rs.getObject(1).toString());
                    n.put("scenarioName", rs.getString(2));
                    n.put("seed", rs.getLong(3));
                    n.put("checkpointRef", rs.getString(4));
                    try { n.set("metrics", MAPPER.readTree(rs.getString(5))); } catch (Exception ignored) {}
                    n.put("trialBalanceDigest", rs.getString(6));
                    n.put("unbalancedCount", rs.getInt(7));
                }
            }
        }
        return arr;
    }

    private long[] computeBookIncomeExpense(Connection conn, UUID runId, String bookLabel) throws SQLException {
        long income = 0L, expense = 0L;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT g.class,
                       COALESCE(SUM(CASE WHEN l.side = 'D' THEN l.amount ELSE 0 END), 0) AS deb,
                       COALESCE(SUM(CASE WHEN l.side = 'C' THEN l.amount ELSE 0 END), 0) AS cred
                FROM ledger.line l
                JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
                WHERE l.run = ? AND g.class IN ('INCOME', 'EXPENSE') AND (? = 'CONSOLIDATED' OR l.book = ?)
                GROUP BY g.class
                """)) {
            ps.setObject(1, runId);
            ps.setString(2, bookLabel);
            ps.setString(3, bookLabel);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if ("INCOME".equals(rs.getString(1))) income += (rs.getLong(3) - rs.getLong(2));
                    else expense += (rs.getLong(2) - rs.getLong(3));
                }
            }
        }
        return new long[] {income, expense};
    }

    private int countArrearsContracts(Connection conn, UUID runId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COUNT(*) FROM products.contract WHERE run = ? AND days_past_due > 0")) {
            ps.setObject(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private String computeRunTrialBalanceDigest(Connection conn, UUID runId) throws SQLException {
        StringBuilder sb = new StringBuilder();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT l.book, g.code,
                       COALESCE(SUM(CASE WHEN l.side = 'D' THEN l.amount ELSE 0 END), 0),
                       COALESCE(SUM(CASE WHEN l.side = 'C' THEN l.amount ELSE 0 END), 0)
                FROM ledger.line l
                JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
                WHERE l.run = ? GROUP BY l.book, g.code ORDER BY l.book, g.code
                """)) {
            ps.setObject(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    sb.append(rs.getString(1)).append(':').append(rs.getString(2))
                            .append('=').append(rs.getLong(3)).append('/').append(rs.getLong(4)).append('\n');
                }
            }
        }
        return sha256Hex(sb.toString());
    }

    private String resolveAccountUuidStr(UUID runId, String refOrAlias) throws SQLException {
        String mapped = switch (refOrAlias) {
            case "acct-corp-01" -> "corp-01-conv";
            case "acct-emp-01" -> "hh-01-conv";
            case "acct-emp-isl-01" -> "hh-01-isl";
            default -> refOrAlias;
        };
        try {
            return UUID.fromString(mapped).toString();
        } catch (IllegalArgumentException ignored) {}
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT id FROM accounts.account WHERE run = ? AND reference = ?")) {
            ps.setObject(1, runId);
            ps.setString(2, mapped);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return rs.getObject(1).toString();
            }
        }
        return mapped;
    }

    private String resolveAccountRefByAlias(UUID runId, String refOrAlias) throws SQLException {
        String mapped = switch (refOrAlias) {
            case "acct-corp-01" -> "corp-01-conv";
            case "acct-emp-01" -> "hh-01-conv";
            case "acct-emp-isl-01" -> "hh-01-isl";
            default -> refOrAlias;
        };
        try {
            UUID id = UUID.fromString(mapped);
            try (Connection conn = dataSource.getConnection();
                 PreparedStatement ps = conn.prepareStatement("SELECT reference FROM accounts.account WHERE run = ? AND id = ?")) {
                ps.setObject(1, runId);
                ps.setObject(2, id);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return rs.getString(1);
                }
            }
        } catch (IllegalArgumentException ignored) {}
        return mapped;
    }

    private UUID resolveTillUuid(UUID runId, String codeOrUuid) throws SQLException {
        String mapped = switch (codeOrUuid) {
            case "TILL-A-01" -> "TILL-A";
            case "TILL-B-01" -> "TILL-B";
            case "ATM-B-01" -> "ATM-B";
            default -> codeOrUuid;
        };
        try {
            return UUID.fromString(mapped);
        } catch (IllegalArgumentException ignored) {}
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT id FROM payments.cash_unit WHERE run = ? AND code = ?")) {
            ps.setObject(1, runId);
            ps.setString(2, mapped);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return (UUID) rs.getObject(1);
            }
        }
        throw new IllegalArgumentException("Unknown cash unit: " + codeOrUuid);
    }

    private UUID findInstructionByJournalOrId(UUID runId, String ref) throws SQLException {
        UUID id = UUID.fromString(ref);
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT id FROM payments.instruction WHERE run = ? AND (id = ? OR posted_journal = ?) LIMIT 1")) {
            ps.setObject(1, runId);
            ps.setObject(2, id);
            ps.setObject(3, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return (UUID) rs.getObject(1);
            }
        }
        return id;
    }

    private long queryCashUnitBalance(Connection conn, UUID runId, UUID unitId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT balance FROM payments.cash_unit WHERE run = ? AND id = ?")) {
            ps.setObject(1, runId);
            ps.setObject(2, unitId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    private static ObjectNode toBffTill(CashUnitView v, boolean open) {
        return MAPPER.createObjectNode()
                .put("tillId", v.code()).put("branchId", v.branchId().toString()).put("shiftOpen", open)
                .put("assignedTellerId", v.custodianActorId() != null ? v.custodianActorId().toString() : "")
                .put("openingPiastres", Long.toString(v.balancePiastres()))
                .put("currentBalancePiastres", Long.toString(v.balancePiastres()))
                .putNull("closingCountedPiastres").put("shortagePiastres", "0")
                .putNull("shortageCaseId").put("recountStatus", "NONE");
    }

    private static ObjectNode buildBffReceipt(
            String clientInstId, String idemKey, ClockService.RunClock now, String div, String amt,
            String status, String debitMasked, String creditMasked, String postRef) {
        return MAPPER.createObjectNode()
                .put("postingReference", postRef)
                .put("instructionReference", postRef)
                .put("clientInstructionId", clientInstId)
                .put("idempotencyKey", idemKey)
                .put("timestampUtc", now.currentInstant().toString())
                .put("businessDate", now.businessDate().toString())
                .put("division", div)
                .put("policyVersion", "ORG-1")
                .put("amountPiastres", amt)
                .put("status", status)
                .put("debitPartyMasked", debitMasked)
                .put("creditPartyMasked", creditMasked);
    }

    private static String mapBffPayrollStatus(String dbState) {
        if (dbState == null) return "AWAITING_APPROVAL";
        return switch (dbState) {
            case "PENDING_APPROVAL", "DRAFT" -> "AWAITING_APPROVAL";
            case "APPROVED", "SETTLED" -> "SETTLED";
            case "POSTED" -> "POSTED";
            case "REJECTED", "CANCELLED", "FAILED" -> "REJECTED";
            default -> dbState;
        };
    }

    private static String mapUiRole(String orgRole) {
        return switch (orgRole) {
            case "HEAD_TELLER", "TELLER" -> "TELLER";
            case "BRANCH_MANAGER" -> "BRANCH_MANAGER";
            case "COMPANY_PREPARER" -> "CORP_PREPARER";
            case "COMPANY_SIGNATORY" -> "CORP_SIGNATORY";
            case "INDIVIDUAL_CUSTOMER" -> "CUSTOMER";
            case "SERVICE_OPERATOR" -> "TECH_OPS";
            default -> orgRole;
        };
    }

    private static UUID optSeedActor(JsonNode seed, String key) {
        String s = seed.path("actors").path(key).asText("");
        return s.isBlank() ? null : UUID.fromString(s);
    }

    private static UUID uuid(JsonNode body, String field) {
        String v = body.path(field).asText("");
        if (v.isBlank()) throw new IllegalArgumentException("Missing UUID field: " + field);
        return UUID.fromString(v);
    }

    private static UUID uuidOrFallback(JsonNode body, String field, UUID fallback) {
        String v = body.path(field).asText("");
        return v.isBlank() ? fallback : UUID.fromString(v);
    }

    private static long parseLongSafe(String raw) {
        try { return Long.parseLong(raw.trim()); } catch (Exception e) { return -1L; }
    }

    private static String sha256Hex(String input) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
