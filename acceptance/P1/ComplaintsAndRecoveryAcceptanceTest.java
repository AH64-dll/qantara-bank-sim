package bank.payments.cases;

import static org.junit.jupiter.api.Assertions.*;

import bank.access.AccessDenialCode;
import bank.access.AccessDeniedException;
import bank.access.AccessService;
import bank.access.ScopeKind;
import bank.accounting.Book;
import bank.accounting.PeriodService;
import bank.accounting.PositionService;
import bank.payments.cases.ComplaintModels.ComplaintDecision;
import bank.payments.cases.ComplaintModels.ComplaintDetail;
import bank.payments.cases.ComplaintModels.ComplaintView;
import bank.payments.rails.CardService;
import bank.payments.rails.P1TestSupport;
import bank.payments.rails.P1TestSupport.P1Fixture;
import bank.payments.rails.PeerRailService;
import bank.payments.rails.RailsErrorCode;
import bank.payments.rails.RailsException;
import bank.payments.rails.RailsModels.CardAuthorizationView;
import bank.payments.rails.RailsModels.CardInstrument;
import bank.payments.rails.RailsModels.CardKind;
import bank.payments.rails.RailsModels.CardOperationResult;
import bank.payments.rails.RailsModels.PaymentRail;
import bank.payments.rails.RailsModels.RailsContext;
import bank.payments.rails.RailsModels.SettlementAttemptView;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Properties;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * P1 Acceptance Tests: SV01 Disputes & Complaints (EG10 Egyptian calendar deadlines,
 * external-party notice, independent second review, escalation, linked separate-approval refund),
 * EG07/EG09 unauthorized case disclosure denial & audit, and full PostgreSQL restart recovery.
 */
public final class ComplaintsAndRecoveryAcceptanceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void eg10ComplaintDeadlinesSecondReviewEscalationLinkedRefundAndSecrecy() throws Exception {
        AccessService access = P1TestSupport.newAccessService();
        CardService cards = new CardService(access);
        ComplaintService complaints = new ComplaintService(access);

        try (Connection conn = P1TestSupport.openConnection()) {
            P1Fixture fx = P1TestSupport.seedBaseRun(conn, access);
            // Configure holiday on Sunday 2026-05-10
            EgyptianCalendar.addHoliday(conn, fx.runId(), LocalDate.of(2026, 5, 10),
                    "Simulated Bank Holiday", "عطلة بنكية محاكاة", fx.systemActorId(), UUID.randomUUID());

            // Thursday 2026-05-07 receipt -> Fri 8 & Sat 9 weekend + Sun 10 holiday -> 2 working days = Tue 2026-05-12!
            Instant thuMorning = Instant.parse("2026-05-07T08:00:00Z");
            RailsContext opsCtx = new RailsContext(fx.runId(), fx.opsActorId(), UUID.randomUUID(),
                    "req-cmp-open", "ORG-1", thuMorning);

            // Create an original card payment (100 EGP auth, 70 EGP capture) to link dispute
            CardInstrument card = cards.issueCard(conn, opsCtx, fx.convAccountId(), CardKind.VIRTUAL_DEBIT,
                    "SIM-CARD-SV01-0001", LocalDate.of(2028, 12, 31), 50_000L);
            cards.activateCard(conn, opsCtx, card.id());
            CardAuthorizationView auth = cards.authorize(conn, opsCtx, card.id(), "AUTH-SV01", "SIM-MERCH-DISPUTE",
                    10_000L, thuMorning.plusSeconds(7200));
            cards.capture(conn, opsCtx, auth.id(), "CAP-SV01", 7_000L, true);
            cards.settleCapture(conn, opsCtx, auth.id(), "STL-SV01", 7_000L, null);

            // Submit complaint linked to original card instruction
            ComplaintView c1 = complaints.submitComplaint(conn, opsCtx, "CLIENT-CMP-001",
                    fx.customerPersonId(), null, fx.convAccountId(), auth.instructionId(),
                    2_000L, fx.opsActorId(), null);
            assertFalse(c1.idempotentReplay());
            assertEquals(LocalDate.of(2026, 5, 7), c1.receivedDate());
            assertEquals(LocalDate.of(2026, 5, 12), c1.ackDueDate(),
                    "2 working days from Thu May 7 skipping Fri 8, Sat 9, Holiday Sun 10 must be Tue May 12");
            assertEquals(EgyptianCalendar.addWorkingDays(conn, fx.runId(), LocalDate.of(2026, 5, 7), 15),
                    c1.responseDueDate());
            assertTrue(c1.noticeEn().contains("SIMULATION ONLY · ORG-1"));
            assertTrue(c1.noticeAr().contains("محاكاة فقط · ORG-1"));

            // Delayed replay returns the EXACT same single complaint reference
            ComplaintView c1Replay = complaints.submitComplaint(conn, opsCtx, "CLIENT-CMP-001",
                    fx.customerPersonId(), null, fx.convAccountId(), auth.instructionId(),
                    2_000L, fx.opsActorId(), null);
            assertTrue(c1Replay.idempotentReplay());
            assertEquals(c1.caseRef(), c1Replay.caseRef());
            assertEquals(c1.caseId(), c1Replay.caseId());

            // EG07 Adversarial: Unrelated staff denied case disclosure, recorded in controls.audit_event!
            UUID c1Id = c1.id();
            RailsContext unrelatedCtx = new RailsContext(fx.runId(), fx.unrelatedStaffActorId(), UUID.randomUUID(),
                    "req-unr-read", "ORG-1", thuMorning.plusSeconds(60));
            AccessDeniedException deniedUnrelated = assertThrows(AccessDeniedException.class,
                    () -> complaints.readComplaintAuthorized(conn, unrelatedCtx, c1Id, ComplaintService.PURPOSE_CUSTOMER_DISPUTE));
            assertEquals(AccessDenialCode.CASE_ACCESS_DENIED, deniedUnrelated.code());
            assertTrue(countDenialAudits(conn, fx.runId(), c1.caseId(), fx.unrelatedStaffActorId()) >= 1);

            // EG07 Adversarial: Wrong purpose denied even for case owner
            AccessDeniedException wrongPurpose = assertThrows(AccessDeniedException.class,
                    () -> complaints.readComplaintAuthorized(conn, opsCtx, c1Id, "ACCOUNT_READ"));
            assertEquals(AccessDenialCode.CASE_ACCESS_DENIED, wrongPurpose.code());

            // EG09 Adversarial: Restricted AML case denied to SUPPORT_OFFICER even with INSTITUTION grant!
            UUID amlCaseId = UUID.randomUUID();
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO controls.case_record
                        (run, id, category, subject_ref, owner, purpose, status, opened, correlation)
                    VALUES (?, ?, 'AML_STR', ?, ?, 'AML_INVESTIGATION', 'OPEN', ?, ?)
                    """)) {
                ps.setObject(1, fx.runId());
                ps.setObject(2, amlCaseId);
                ps.setObject(3, fx.convAccountId());
                ps.setObject(4, fx.opsActorId());
                ps.setTimestamp(5, Timestamp.from(thuMorning));
                ps.setObject(6, UUID.randomUUID());
                ps.executeUpdate();
            }
            RailsContext supportCtx = new RailsContext(fx.runId(), fx.supportOfficerActorId(), UUID.randomUUID(),
                    "req-sup-aml", "ORG-1", thuMorning.plusSeconds(120));
            AccessDeniedException amlDenied = assertThrows(AccessDeniedException.class,
                    () -> complaints.readCaseTimelineAuthorized(conn, supportCtx, amlCaseId, "AML_INVESTIGATION"));
            assertEquals(AccessDenialCode.CASE_ACCESS_DENIED, amlDenied.code());

            // External party timing notice extends response deadline by 15 working days
            LocalDate origRespDue = c1.responseDueDate();
            c1 = complaints.recordExternalPartyTimingNotice(conn, opsCtx, c1.id(), "SIM-SCHEME-CASE-7");
            assertTrue(c1.externalPartyInvolved());
            assertNotNull(c1.timingNoticeSentAt());
            assertEquals(EgyptianCalendar.addWorkingDays(conn, fx.runId(), origRespDue, 15), c1.responseDueDate());

            // Initial response (REJECTED) starts 15-working-day objection window; Arabic notice uses localized Arabic label
            c1 = complaints.recordInitialResponse(conn, opsCtx, c1.id(), ComplaintDecision.REJECTED, null);
            assertEquals("RESPONDED", c1.stage());
            assertTrue(c1.noticeAr().contains("مرفوضة"), "Arabic notice must translate decision enum");
            assertFalse(c1.noticeAr().contains("REJECTED"), "Arabic notice must not embed raw English enum");
            assertEquals(EgyptianCalendar.addWorkingDays(conn, fx.runId(), LocalDate.of(2026, 5, 7), 15),
                    c1.objectionDueDate());

            // Adversarial EG10: late objection past objectionDueDate is rejected!
            ComplaintView respondedRef = c1;
            Instant lateObjInstant = c1.objectionDueDate().plusDays(1).atTime(10, 0)
                    .atZone(java.time.ZoneId.of("Africa/Cairo")).toInstant();
            RailsContext lateObjCtx = new RailsContext(fx.runId(), fx.opsActorId(), UUID.randomUUID(),
                    "req-late-obj", "ORG-1", lateObjInstant);
            RailsException lateObjEx = assertThrows(RailsException.class,
                    () -> complaints.submitObjection(conn, lateObjCtx, respondedRef.id(), null));
            assertEquals(RailsErrorCode.INVALID_STATE, lateObjEx.code());

            // Customer objection filed within window
            c1 = complaints.submitObjection(conn, opsCtx, c1.id(), null);
            assertEquals("OBJECTED", c1.stage());

            // EG10 Adversarial: Same person (opsActor) CANNOT perform second review -> SELF_APPROVAL!
            ComplaintView objectedRef = c1;
            RailsException selfSecond = assertThrows(RailsException.class,
                    () -> complaints.recordSecondReview(conn, opsCtx, objectedRef.id(), ComplaintDecision.REJECTED, null));
            assertEquals(RailsErrorCode.SELF_APPROVAL, selfSecond.code());

            // Grant CASE-scoped access to resolverActor for second review & escalation
            P1TestSupport.issueGrant(conn, access, fx.runId(), fx.resolverPersonId(), "CUSTOMER_RIGHTS_OFFICER",
                    ComplaintService.ACTION_SECOND_REVIEW, ComplaintService.PURPOSE_CUSTOMER_DISPUTE,
                    ScopeKind.CASE, null, null, c1.caseId(), null, thuMorning.minusSeconds(60),
                    fx.issuerPersonId(), fx.reviewerPersonId(), UUID.randomUUID());
            P1TestSupport.issueGrant(conn, access, fx.runId(), fx.resolverPersonId(), "CUSTOMER_RIGHTS_OFFICER",
                    ComplaintService.ACTION_ESCALATE_COMPLAINT, ComplaintService.PURPOSE_CUSTOMER_DISPUTE,
                    ScopeKind.CASE, null, null, c1.caseId(), null, thuMorning.minusSeconds(60),
                    fx.issuerPersonId(), fx.reviewerPersonId(), UUID.randomUUID());
            P1TestSupport.issueGrant(conn, access, fx.runId(), fx.resolverPersonId(), "CUSTOMER_RIGHTS_OFFICER",
                    ComplaintService.ACTION_APPROVE_DISPUTE_REFUND, ComplaintService.PURPOSE_CUSTOMER_DISPUTE,
                    ScopeKind.CASE, null, null, c1.caseId(), 10_000L, thuMorning.minusSeconds(60),
                    fx.issuerPersonId(), fx.reviewerPersonId(), UUID.randomUUID());

            RailsContext resCtx = new RailsContext(fx.runId(), fx.resolverActorId(), UUID.randomUUID(),
                    "req-second-rev", "ORG-1", thuMorning.plusSeconds(300));
            c1 = complaints.recordSecondReview(conn, resCtx, c1.id(), ComplaintDecision.REJECTED, null);
            assertEquals("SECOND_REVIEWED", c1.stage());

            // Escalation after rejected second reply
            c1 = complaints.escalate(conn, resCtx, c1.id(), "Customer escalated rejected second review");
            assertEquals("ESCALATED", c1.stage());

            // Linked dispute refund: opener/initial responder (opsActor) denied SELF_APPROVAL!
            ComplaintView escalatedRef = c1;
            RailsException selfRefund = assertThrows(RailsException.class,
                    () -> complaints.approveLinkedRefund(conn, opsCtx, escalatedRef.id(), 2_000L, "J05", null));
            assertEquals(RailsErrorCode.SELF_APPROVAL, selfRefund.code());

            // Separate approver (resolverActor) posts refund of 20 EGP (2,000 piastres) linked to original instruction
            // Balance before refund: 100,000 - 7,000 = 93,000 -> after 2,000 refund = 95,000!
            c1 = complaints.approveLinkedRefund(conn, resCtx, c1.id(), 2_000L, "J05", null);
            assertEquals("CLOSED", c1.stage());
            assertNotNull(c1.refundJournalId());
            assertEquals(95_000L, PositionService.getPosition(conn, fx.runId(), fx.convAccountId()).orElseThrow().booked());

            // Shared cap verification (Blocking #1): card_authorization.refunded_amount MUST now be 2,000,
            // so CardService.refund for 5,001 (> remaining 5,000) MUST be rejected!
            RailsException sharedCapExceeded = assertThrows(RailsException.class,
                    () -> cards.refund(conn, opsCtx, auth.id(), "REF-AFTER-SV01", 5_001L, null));
            assertEquals(RailsErrorCode.REFUND_EXCEEDS_CAPTURED, sharedCapExceeded.code());

            // Replay refund is idempotent
            ComplaintView c1RefReplay = complaints.approveLinkedRefund(conn, resCtx, c1.id(), 2_000L, "J05", null);
            assertTrue(c1RefReplay.idempotentReplay());
            assertEquals(95_000L, PositionService.getPosition(conn, fx.runId(), fx.convAccountId()).orElseThrow().booked());

            // Verify J04 peer dispute refund follows proper J04 opposite RETURN flow (CHART.md J04)!
            PeerRailService rails = new PeerRailService(access);
            SettlementAttemptView outPeer = rails.submitOutgoing(conn, opsCtx, fx.convAccountId(),
                    PaymentRail.INSTANT, "SIM-IPN", "PEER-EG-01", "EXT-SV01-J04", 10_000L, null, null);
            rails.settleOutgoing(conn, opsCtx, outPeer.id(), "PR-SV01-J04", LocalDate.of(2026, 5, 7), null);
            ComplaintView cJ04 = complaints.submitComplaint(conn, opsCtx, "CLIENT-CMP-J04",
                    fx.customerPersonId(), null, fx.convAccountId(), outPeer.instructionId(),
                    10_000L, fx.opsActorId(), null);
            P1TestSupport.issueGrant(conn, access, fx.runId(), fx.resolverPersonId(), "CUSTOMER_RIGHTS_OFFICER",
                    ComplaintService.ACTION_APPROVE_DISPUTE_REFUND, ComplaintService.PURPOSE_CUSTOMER_DISPUTE,
                    ScopeKind.CASE, null, null, cJ04.caseId(), 10_000L, thuMorning.minusSeconds(60),
                    fx.issuerPersonId(), fx.reviewerPersonId(), UUID.randomUUID());
            cJ04 = complaints.approveLinkedRefund(conn, resCtx, cJ04.id(), 10_000L, "J04", null);
            assertEquals("CLOSED", cJ04.stage());
            assertEquals(95_000L, PositionService.getPosition(conn, fx.runId(), fx.convAccountId()).orElseThrow().booked());
            // Attempting an additional peer return after full J04 dispute return must be rejected!
            RailsException dupJ04Return = assertThrows(RailsException.class,
                    () -> rails.initiateSettledReturn(conn, opsCtx, outPeer.id(), "EXT-SV01-J04-DUP", 1_000L));
            assertEquals(RailsErrorCode.REFUND_EXCEEDS_CAPTURED, dupJ04Return.code());

            // Verify authorized owner read returns full append-only case_event timeline
            ComplaintDetail detail = complaints.readComplaintAuthorized(conn, opsCtx, c1.id(), ComplaintService.PURPOSE_CUSTOMER_DISPUTE);
            assertTrue(detail.timeline().size() >= 6);

            // Second complaint: test premature escalation rejected, then nonresponse escalation past 15-working-day deadline
            ComplaintView c2 = complaints.submitComplaint(conn, opsCtx, "CLIENT-CMP-NONRESP",
                    fx.customerPersonId(), null, fx.convAccountId(), null, null, fx.opsActorId(), null);
            ComplaintView c2Ref = c2;
            RailsException prematureEsc = assertThrows(RailsException.class,
                    () -> complaints.escalate(conn, opsCtx, c2Ref.id(), "Too early"));
            assertEquals(RailsErrorCode.INVALID_STATE, prematureEsc.code());
            Instant pastDeadline = c2.responseDueDate().plusDays(1).atTime(10, 0)
                    .atZone(java.time.ZoneId.of("Africa/Cairo")).toInstant();
            RailsContext lateOpsCtx = new RailsContext(fx.runId(), fx.opsActorId(), UUID.randomUUID(),
                    "req-nonresp-esc", "ORG-1", pastDeadline);
            c2 = complaints.escalate(conn, lateOpsCtx, c2.id(), "No written response issued within 15 working days");
            assertEquals("ESCALATED", c2.stage());

            assertTrue(PositionService.verifyPositions(conn, fx.runId()).isClean());
            conn.commit();
        }
    }

    @Test
    void delayedMessagesSurvivePostgresRestartWithSingleEffectAndSingleComplaintReference() throws Exception {
        String statePathStr = System.getenv("BANK_P1_STATE");
        if (statePathStr == null || statePathStr.isBlank()) {
            statePathStr = Files.createTempFile("p1-state-", ".properties").toString();
        }
        Path statePath = Path.of(statePathStr);
        boolean replayMode = "yes".equalsIgnoreCase(System.getenv("BANK_P1_REPLAY"));

        AccessService access = P1TestSupport.newAccessService();
        CardService cards = new CardService(access);
        PeerRailService rails = new PeerRailService(access);
        ComplaintService complaints = new ComplaintService(access);

        if (!replayMode) {
            try (Connection conn = P1TestSupport.openConnection()) {
                P1Fixture fx = P1TestSupport.seedBaseRun(conn, access);
                RailsContext ctx = new RailsContext(fx.runId(), fx.opsActorId(), UUID.randomUUID(),
                        "req-rec-1", "ORG-1", P1TestSupport.DAY_1_MORNING.plusSeconds(60));

                // 1. Card auth 100 -> capture 70 -> release 30 -> settle 70 -> refund 20 (net debit 50 = 5,000)
                CardInstrument card = cards.issueCard(conn, ctx, fx.convAccountId(), CardKind.VIRTUAL_DEBIT,
                        "SIM-CARD-REC-0001", LocalDate.of(2028, 12, 31), 50_000L);
                cards.activateCard(conn, ctx, card.id());
                CardAuthorizationView auth = cards.authorize(conn, ctx, card.id(), "AUTH-REC-1", "SIM-M-REC",
                        10_000L, P1TestSupport.DAY_1_MORNING.plusSeconds(7200));
                CardOperationResult cap = cards.capture(conn, ctx, auth.id(), "CAP-REC-70", 7_000L, false);
                cards.releaseUnused(conn, ctx, auth.id(), "REL-REC-30", 3_000L);
                cards.settleCapture(conn, ctx, auth.id(), "STL-REC-70", 7_000L, null);
                CardOperationResult ref = cards.refund(conn, ctx, auth.id(), "REF-REC-20", 2_000L, null);

                // 2. Peer incoming 300 pending -> confirmed (balance 100,000 - 5,000 + 30,000 = 125,000)
                SettlementAttemptView inAtt = rails.acceptIncoming(conn, ctx, fx.convAccountId(),
                        PaymentRail.INSTANT, "SIM-IPN", "PEER-EG-01", "EXT-REC-IN-300", 30_000L,
                        P1TestSupport.DAY_1, null, null);
                SettlementAttemptView inSettled = rails.confirmIncoming(conn, ctx, inAtt.id(),
                        "PEER-REC-CONF-300", P1TestSupport.DAY_1, null);

                // 3. Complaint submission
                ComplaintView cmp = complaints.submitComplaint(conn, ctx, "CLIENT-REC-CMP-1",
                        fx.customerPersonId(), null, fx.convAccountId(), auth.instructionId(),
                        2_000L, fx.opsActorId(), null);

                assertEquals(125_000L, PositionService.getPosition(conn, fx.runId(), fx.convAccountId()).orElseThrow().booked());
                conn.commit();

                Properties props = new Properties();
                props.setProperty("runId", fx.runId().toString());
                props.setProperty("opsActorId", fx.opsActorId().toString());
                props.setProperty("customerPersonId", fx.customerPersonId().toString());
                props.setProperty("convAccountId", fx.convAccountId().toString());
                props.setProperty("authId", auth.id().toString());
                props.setProperty("authInstructionId", auth.instructionId().toString());
                props.setProperty("captureJournalId", cap.journalId().toString());
                props.setProperty("refundJournalId", ref.journalId().toString());
                props.setProperty("peerAttemptId", inAtt.id().toString());
                props.setProperty("peerReleaseJournalId", inSettled.releaseJournalId().toString());
                props.setProperty("caseRef", cmp.caseRef());
                props.setProperty("caseId", cmp.caseId().toString());
                try (OutputStream out = Files.newOutputStream(statePath)) {
                    props.store(out, "P1 pre-restart recovery state");
                }
            }
        } else {
            Properties props = new Properties();
            try (InputStream in = Files.newInputStream(statePath)) {
                props.load(in);
            }
            UUID runId = UUID.fromString(props.getProperty("runId"));
            UUID opsActorId = UUID.fromString(props.getProperty("opsActorId"));
            UUID customerPersonId = UUID.fromString(props.getProperty("customerPersonId"));
            UUID convAccountId = UUID.fromString(props.getProperty("convAccountId"));
            UUID authId = UUID.fromString(props.getProperty("authId"));
            UUID authInstructionId = UUID.fromString(props.getProperty("authInstructionId"));
            UUID peerAttemptId = UUID.fromString(props.getProperty("peerAttemptId"));
            String expectedCaseRef = props.getProperty("caseRef");

            try (Connection conn = P1TestSupport.openConnection()) {
                RailsContext replayCtx = new RailsContext(runId, opsActorId, UUID.randomUUID(),
                        "req-rec-after-restart", "ORG-1", P1TestSupport.DAY_1_MORNING.plusSeconds(900));

                // Replay delayed capture, refund, peer confirmation, and complaint submission AFTER restart!
                CardOperationResult capReplay = cards.capture(conn, replayCtx, authId, "CAP-REC-70", 7_000L, false);
                assertTrue(capReplay.idempotentReplay());
                assertEquals(UUID.fromString(props.getProperty("captureJournalId")), capReplay.journalId());

                CardOperationResult refReplay = cards.refund(conn, replayCtx, authId, "REF-REC-20", 2_000L, null);
                assertTrue(refReplay.idempotentReplay());
                assertEquals(UUID.fromString(props.getProperty("refundJournalId")), refReplay.journalId());

                SettlementAttemptView peerReplay = rails.confirmIncoming(conn, replayCtx, peerAttemptId,
                        "PEER-REC-CONF-300", P1TestSupport.DAY_1, null);
                assertEquals(UUID.fromString(props.getProperty("peerReleaseJournalId")), peerReplay.releaseJournalId());

                ComplaintView cmpReplay = complaints.submitComplaint(conn, replayCtx, "CLIENT-REC-CMP-1",
                        customerPersonId, null, convAccountId, authInstructionId, 2_000L, opsActorId, null);
                assertTrue(cmpReplay.idempotentReplay());
                assertEquals(expectedCaseRef, cmpReplay.caseRef());
                assertEquals(UUID.fromString(props.getProperty("caseId")), cmpReplay.caseId());

                // Verify single economic effect & position rebuild after restart
                long finalBooked = PositionService.getPosition(conn, runId, convAccountId).orElseThrow().booked();
                assertEquals(125_000L, finalBooked, "Balance must reflect single card net debit 50 and single peer incoming 300");
                assertTrue(PositionService.verifyPositions(conn, runId).isClean());
                conn.commit();

                String evidenceDir = System.getenv("EVIDENCE");
                if (evidenceDir != null && !evidenceDir.isBlank()) {
                    ObjectNode report = MAPPER.createObjectNode();
                    report.put("ticket", "P1");
                    report.put("policy", "ORG-1");
                    report.put("controls", "EG07,EG09,EG10");
                    report.put("runId", runId.toString());
                    report.put("finalBookedPiastres", finalBooked);
                    report.put("cardNetDebitPiastres", 5000L);
                    report.put("peerIncomingConfirmedPiastres", 30000L);
                    report.put("complaintReference", cmpReplay.caseRef());
                    report.put("restartReplayIdempotent", true);
                    report.put("positionsRebuildMatched", true);
                    Files.writeString(Path.of(evidenceDir, "p1-report.json"),
                            MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(report));
                }
            }
        }
    }

    private static int countDenialAudits(Connection conn, UUID runId, UUID resourceId, UUID actorId) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COUNT(*) FROM controls.audit_event
                WHERE run = ? AND resource = ? AND actor = ? AND outcome = 'DENY'
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, resourceId);
            ps.setObject(3, actorId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }
}
