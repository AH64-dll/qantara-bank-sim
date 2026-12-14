package bank.payments.cases;

import bank.access.AccessDecision;
import bank.access.AccessDenialCode;
import bank.access.AccessDeniedException;
import bank.access.AccessRequest;
import bank.access.AccessService;
import bank.access.GrantBudget;
import bank.access.ScopedPrincipal;
import bank.accounting.AccountingException;
import bank.accounting.Book;
import bank.accounting.JournalKind;
import bank.accounting.LedgerService;
import bank.accounting.LineDetailRef;
import bank.accounting.PeriodRecord;
import bank.accounting.PeriodService;
import bank.accounting.PostingLine;
import bank.accounting.PostingRequest;
import bank.accounting.PostingResult;
import bank.accounting.Side;
import bank.payments.cases.ComplaintModels.CaseEventView;
import bank.payments.cases.ComplaintModels.ComplaintDecision;
import bank.payments.cases.ComplaintModels.ComplaintDetail;
import bank.payments.cases.ComplaintModels.ComplaintView;
import bank.payments.rails.RailsErrorCode;
import bank.payments.rails.RailsException;
import bank.payments.rails.RailsModels.RailsContext;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * SV01 Disputes and complaints service implementing EG10 (CBE May 2024 dispute rules reference,
 * simulated ORG-1 parameters), EG07 privacy/case scoping, EG09 restricted AML isolation,
 * EG01 bilingual EN/AR notices with simulation banner, shared net-captured/settled refund caps
 * across CD01/PY02/SV01, and F3 daily-cap reservation.
 */
public final class ComplaintService {

    public static final String PURPOSE_CUSTOMER_DISPUTE = "CUSTOMER_DISPUTE";
    public static final String ACTION_OPEN_COMPLAINT = "OPEN_COMPLAINT";
    public static final String ACTION_VIEW_CASE = "VIEW_CASE";
    public static final String ACTION_RESPOND_COMPLAINT = "RESPOND_COMPLAINT";
    public static final String ACTION_OBJECT_COMPLAINT = "OBJECT_COMPLAINT";
    public static final String ACTION_SECOND_REVIEW = "SECOND_REVIEW_COMPLAINT";
    public static final String ACTION_ESCALATE_COMPLAINT = "ESCALATE_COMPLAINT";
    public static final String ACTION_APPROVE_DISPUTE_REFUND = "APPROVE_DISPUTE_REFUND";

    // ORG-1 simulated EG10 working-day deadlines (Egyptian banking calendar).
    public static final int ACK_WORKING_DAYS = 2;
    public static final int INITIAL_RESPONSE_WORKING_DAYS = 15;
    public static final int EXTERNAL_PARTY_EXTRA_WORKING_DAYS = 15;
    public static final int OBJECTION_WORKING_DAYS = 15;

    private static final ZoneId CAIRO_ZONE = ZoneId.of("Africa/Cairo");

    private final AccessService accessService;

    public ComplaintService(AccessService accessService) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
    }

    /**
     * Submits a customer complaint or payment dispute, issuing a deterministic unique reference
     * within the 2-working-day EG10 acknowledgment window and computing the 15-working-day
     * response deadline on the Egyptian banking calendar.
     * Replaying a delayed submission with the same clientComplaintId returns the single reference.
     */
    public ComplaintView submitComplaint(
            Connection conn,
            RailsContext ctx,
            String clientComplaintId,
            UUID customerPersonId,
            UUID customerCompanyId,
            UUID accountId,
            UUID originalInstructionId,
            Long disputedAmountPiastres,
            UUID caseOwnerActorId,
            String summaryDigest) throws SQLException {
        if (clientComplaintId == null || clientComplaintId.isBlank() || caseOwnerActorId == null) {
            throw new RailsException(RailsErrorCode.INVALID_INPUT, ctx.correlationId(), "clientComplaintId",
                    "clientComplaintId and caseOwnerActorId are required");
        }
        if ((customerPersonId == null) == (customerCompanyId == null)) {
            throw new RailsException(RailsErrorCode.INVALID_INPUT, ctx.correlationId(), "customer",
                    "Exactly one of customerPersonId or customerCompanyId must be provided");
        }
        if (disputedAmountPiastres != null && disputedAmountPiastres <= 0) {
            throw new RailsException(RailsErrorCode.INVALID_INPUT, ctx.correlationId(), "disputedAmount",
                    "disputedAmount must be positive when provided");
        }

        ScopedPrincipal opener = requireHumanActor(conn, ctx, ACTION_OPEN_COMPLAINT, PURPOSE_CUSTOMER_DISPUTE, "COMPLAINT", ctx.runId());
        AccountRow accountScope = accountId == null ? null : requireAccount(conn, ctx.runId(), accountId, ctx.correlationId());
        accessService.requireCommandAuthority(conn, AccessRequest.of(
                ctx.runId(), ctx.actorId(), ACTION_OPEN_COMPLAINT, PURPOSE_CUSTOMER_DISPUTE,
                ctx.policy(),
                accountScope != null ? "ACCOUNT" : "RUN",
                accountScope != null ? accountScope.id() : ctx.runId(),
                accountScope != null ? accountScope.branchId() : null,
                accountScope != null ? bank.access.Book.valueOf(accountScope.book().name()) : null,
                disputedAmountPiastres,
                ctx.asOf(), ctx.correlationId(), false));

        Optional<ComplaintView> existing = findByClientComplaintId(conn, ctx.runId(), clientComplaintId);
        if (existing.isPresent()) {
            ComplaintView c = existing.get();
            if (Objects.equals(c.customerPersonId(), customerPersonId)
                    && Objects.equals(c.customerCompanyId(), customerCompanyId)
                    && Objects.equals(c.accountId(), accountId)
                    && Objects.equals(c.originalInstructionId(), originalInstructionId)
                    && Objects.equals(c.disputedAmountPiastres(), disputedAmountPiastres)) {
                return withReplay(c, true);
            }
            throw new RailsException(RailsErrorCode.CONFLICT, ctx.correlationId(), "clientComplaintId",
                    "Complaint ID already registered with different details");
        }

        if (originalInstructionId != null) {
            if (accountId == null) {
                throw new RailsException(RailsErrorCode.INVALID_INPUT, ctx.correlationId(), "accountId",
                        "accountId is required when disputing an original payment instruction");
            }
            InstructionEligibility elig = inspectOriginalInstruction(conn, ctx.runId(), originalInstructionId, accountId, ctx.correlationId());
            if (disputedAmountPiastres != null && disputedAmountPiastres > elig.eligiblePrincipalPiastres()) {
                throw new RailsException(RailsErrorCode.INVALID_INPUT, ctx.correlationId(), "disputedAmount",
                        "Disputed amount cannot exceed settled/captured payment amount " + elig.eligiblePrincipalPiastres());
            }
        }

        LocalDate receivedDate = ctx.asOf().atZone(CAIRO_ZONE).toLocalDate();
        LocalDate ackDueDate = EgyptianCalendar.addWorkingDays(conn, ctx.runId(), receivedDate, ACK_WORKING_DAYS);
        LocalDate responseDueDate = EgyptianCalendar.addWorkingDays(conn, ctx.runId(), receivedDate, INITIAL_RESPONSE_WORKING_DAYS);

        UUID complaintId = UUID.nameUUIDFromBytes(("complaint:" + ctx.runId() + ":" + clientComplaintId).getBytes(StandardCharsets.UTF_8));
        UUID caseId = UUID.nameUUIDFromBytes(("complaint-case:" + ctx.runId() + ":" + clientComplaintId).getBytes(StandardCharsets.UTF_8));
        String shortHex = sha256Hex(ctx.runId() + ":" + clientComplaintId).substring(0, 12).toUpperCase(Locale.ROOT);
        String caseRef = "SIM-CMP-" + shortHex;

        String noticeEn = "SIMULATION ONLY · ORG-1 · Complaint " + caseRef
                + " acknowledged on " + receivedDate + " (ack SLA " + ackDueDate
                + "; written response due " + responseDueDate + ").";
        String noticeAr = "محاكاة فقط · ORG-1 · تم استلام الشكوى برقم مرجعي " + caseRef
                + " بتاريخ " + receivedDate + " (موعد الإشعار " + ackDueDate
                + "؛ موعد الرد الكتابي " + responseDueDate + ").";

        Instant responseDueInstant = responseDueDate.atTime(17, 0).atZone(CAIRO_ZONE).toInstant();
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO controls.case_record
                    (run, id, category, subject_ref, owner, purpose, status, opened, due, correlation)
                VALUES (?, ?, 'CUSTOMER_COMPLAINT', ?, ?, ?, 'OPEN', ?, ?, ?)
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, caseId);
            ps.setObject(3, originalInstructionId != null ? originalInstructionId : (accountId != null ? accountId : complaintId));
            ps.setObject(4, caseOwnerActorId);
            ps.setString(5, PURPOSE_CUSTOMER_DISPUTE);
            ps.setTimestamp(6, Timestamp.from(ctx.asOf()));
            ps.setTimestamp(7, Timestamp.from(responseDueInstant));
            ps.setObject(8, ctx.correlationId());
            ps.executeUpdate();
        }

        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO controls.complaint (
                    run, id, case_id, case_ref, client_complaint_id,
                    customer_person, customer_company, account, original_instruction, disputed_amount,
                    received_date, ack_due_date, acknowledged_at, response_due_date,
                    opener_person, notice_en, notice_ar, stage, actor, correlation
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'ACKNOWLEDGED', ?, ?)
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, complaintId);
            ps.setObject(3, caseId);
            ps.setString(4, caseRef);
            ps.setString(5, clientComplaintId);
            ps.setObject(6, customerPersonId);
            ps.setObject(7, customerCompanyId);
            ps.setObject(8, accountId);
            ps.setObject(9, originalInstructionId);
            ps.setObject(10, disputedAmountPiastres);
            ps.setDate(11, Date.valueOf(receivedDate));
            ps.setDate(12, Date.valueOf(ackDueDate));
            ps.setTimestamp(13, Timestamp.from(ctx.asOf()));
            ps.setDate(14, Date.valueOf(responseDueDate));
            ps.setObject(15, opener.personId());
            ps.setString(16, noticeEn);
            ps.setString(17, noticeAr);
            ps.setObject(18, ctx.actorId());
            ps.setObject(19, ctx.correlationId());
            ps.executeUpdate();
        }

        String evDigest = (summaryDigest != null && summaryDigest.matches("^[a-f0-9]{64}$"))
                ? summaryDigest
                : sha256Hex("complaint-ack|" + caseRef + "|" + receivedDate + "|" + responseDueDate);
        appendCaseEvent(conn, ctx, caseId, "COMPLAINT_ACKNOWLEDGED", evDigest, responseDueInstant);
        return requireComplaint(conn, ctx.runId(), complaintId, ctx.correlationId());
    }

    /**
     * Records external-party involvement and issues a bilingual timing notice extending the response deadline.
     */
    public ComplaintView recordExternalPartyTimingNotice(
            Connection conn,
            RailsContext ctx,
            UUID complaintId,
            String externalPartyRef) throws SQLException {
        if (externalPartyRef == null || externalPartyRef.isBlank()) {
            throw new RailsException(RailsErrorCode.INVALID_INPUT, ctx.correlationId(), "externalPartyRef",
                    "externalPartyRef is required");
        }
        ComplaintView comp = lockComplaint(conn, ctx.runId(), complaintId, ctx.correlationId());
        requireCaseAuthorized(conn, ctx, comp.caseId(), ACTION_RESPOND_COMPLAINT, PURPOSE_CUSTOMER_DISPUTE);

        if (comp.externalPartyInvolved() && comp.timingNoticeSentAt() != null) {
            return comp;
        }
        if (!"ACKNOWLEDGED".equals(comp.stage())) {
            throw new RailsException(RailsErrorCode.INVALID_STATE, ctx.correlationId(), "stage",
                    "External-party timing notice applies only before initial response");
        }

        LocalDate extendedDue = EgyptianCalendar.addWorkingDays(
                conn, ctx.runId(), comp.responseDueDate(), EXTERNAL_PARTY_EXTRA_WORKING_DAYS);
        Instant extendedDueInstant = extendedDue.atTime(17, 0).atZone(CAIRO_ZONE).toInstant();
        String noticeEn = "SIMULATION ONLY · ORG-1 · Complaint " + comp.caseRef()
                + " requires external party verification (" + externalPartyRef
                + "); revised written response due " + extendedDue + ".";
        String noticeAr = "محاكاة فقط · ORG-1 · تتطلب الشكوى " + comp.caseRef()
                + " التحقق من طرف خارجي (" + externalPartyRef
                + ")؛ الموعد المحدّث للرد الكتابي " + extendedDue + ".";

        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE controls.complaint
                SET external_party_involved = true,
                    timing_notice_sent_at = ?,
                    response_due_date = ?,
                    notice_en = ?,
                    notice_ar = ?,
                    stage = 'EXTERNAL_PENDING',
                    version = version + 1,
                    updated_at = now(),
                    actor = ?,
                    correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setTimestamp(1, Timestamp.from(ctx.asOf()));
            ps.setDate(2, Date.valueOf(extendedDue));
            ps.setString(3, noticeEn);
            ps.setString(4, noticeAr);
            ps.setObject(5, ctx.actorId());
            ps.setObject(6, ctx.correlationId());
            ps.setObject(7, ctx.runId());
            ps.setObject(8, complaintId);
            ps.executeUpdate();
        }
        updateCaseStatusAndDue(conn, ctx.runId(), comp.caseId(), "UNDER_REVIEW", extendedDueInstant);
        appendCaseEvent(conn, ctx, comp.caseId(), "EXTERNAL_PARTY_TIMING_NOTICE",
                sha256Hex("ext-notice|" + comp.caseRef() + "|" + externalPartyRef + "|" + extendedDue),
                extendedDueInstant);
        return requireComplaint(conn, ctx.runId(), complaintId, ctx.correlationId());
    }

    /**
     * Records the initial written response and starts the 15-working-day customer objection window.
     */
    public ComplaintView recordInitialResponse(
            Connection conn,
            RailsContext ctx,
            UUID complaintId,
            ComplaintDecision decision,
            String responseDigest) throws SQLException {
        Objects.requireNonNull(decision, "decision");
        ComplaintView comp = lockComplaint(conn, ctx.runId(), complaintId, ctx.correlationId());
        ScopedPrincipal responder = requireHumanActor(conn, ctx, ACTION_RESPOND_COMPLAINT, PURPOSE_CUSTOMER_DISPUTE, "CASE", comp.caseId());
        requireCaseAuthorized(conn, ctx, comp.caseId(), ACTION_RESPOND_COMPLAINT, PURPOSE_CUSTOMER_DISPUTE);

        if ("RESPONDED".equals(comp.stage()) && comp.initialDecision() == decision) {
            return comp;
        }
        if (!"ACKNOWLEDGED".equals(comp.stage()) && !"EXTERNAL_PENDING".equals(comp.stage())) {
            throw new RailsException(RailsErrorCode.INVALID_STATE, ctx.correlationId(), "stage",
                    "Initial response cannot be recorded in stage " + comp.stage());
        }

        LocalDate responseDate = ctx.asOf().atZone(CAIRO_ZONE).toLocalDate();
        LocalDate objectionDue = EgyptianCalendar.addWorkingDays(conn, ctx.runId(), responseDate, OBJECTION_WORKING_DAYS);
        Instant objectionDueInstant = objectionDue.atTime(17, 0).atZone(CAIRO_ZONE).toInstant();
        String noticeEn = "SIMULATION ONLY · ORG-1 · Written response for " + comp.caseRef()
                + ": " + decision.name() + ". Customer may object until " + objectionDue + ".";
        String noticeAr = "محاكاة فقط · ORG-1 · الرد الكتابي للشكوى " + comp.caseRef()
                + ": " + arabicDecisionLabel(decision) + ". يحق للعميل الاعتراض حتى " + objectionDue + ".";

        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE controls.complaint
                SET initial_responded_at = ?,
                    initial_responder = ?,
                    initial_decision = ?,
                    objection_due_date = ?,
                    notice_en = ?,
                    notice_ar = ?,
                    stage = 'RESPONDED',
                    version = version + 1,
                    updated_at = now(),
                    actor = ?,
                    correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setTimestamp(1, Timestamp.from(ctx.asOf()));
            ps.setObject(2, responder.personId());
            ps.setString(3, decision.name());
            ps.setDate(4, Date.valueOf(objectionDue));
            ps.setString(5, noticeEn);
            ps.setString(6, noticeAr);
            ps.setObject(7, ctx.actorId());
            ps.setObject(8, ctx.correlationId());
            ps.setObject(9, ctx.runId());
            ps.setObject(10, complaintId);
            ps.executeUpdate();
        }
        updateCaseStatusAndDue(conn, ctx.runId(), comp.caseId(), "UNDER_REVIEW", objectionDueInstant);
        String evDigest = (responseDigest != null && responseDigest.matches("^[a-f0-9]{64}$"))
                ? responseDigest
                : sha256Hex("initial-resp|" + comp.caseRef() + "|" + decision + "|" + responseDate);
        appendCaseEvent(conn, ctx, comp.caseId(), "INITIAL_RESPONSE_" + decision.name(), evDigest, objectionDueInstant);
        return requireComplaint(conn, ctx.runId(), complaintId, ctx.correlationId());
    }

    /**
     * Records a customer objection within the 15-working-day window after initial response.
     */
    public ComplaintView submitObjection(
            Connection conn,
            RailsContext ctx,
            UUID complaintId,
            String objectionDigest) throws SQLException {
        ComplaintView comp = lockComplaint(conn, ctx.runId(), complaintId, ctx.correlationId());
        requireCaseAuthorized(conn, ctx, comp.caseId(), ACTION_OBJECT_COMPLAINT, PURPOSE_CUSTOMER_DISPUTE);

        if ("OBJECTED".equals(comp.stage())) {
            return comp;
        }
        if (!"RESPONDED".equals(comp.stage())) {
            throw new RailsException(RailsErrorCode.INVALID_STATE, ctx.correlationId(), "stage",
                    "Objection requires RESPONDED stage");
        }
        LocalDate objectionDate = ctx.asOf().atZone(CAIRO_ZONE).toLocalDate();
        if (comp.objectionDueDate() != null && objectionDate.isAfter(comp.objectionDueDate())) {
            throw new RailsException(RailsErrorCode.INVALID_STATE, ctx.correlationId(), "objectionDueDate",
                    "Objection window expired on " + comp.objectionDueDate());
        }

        LocalDate secondReviewDue = EgyptianCalendar.addWorkingDays(conn, ctx.runId(), objectionDate, INITIAL_RESPONSE_WORKING_DAYS);
        Instant secondDueInstant = secondReviewDue.atTime(17, 0).atZone(CAIRO_ZONE).toInstant();
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE controls.complaint
                SET objection_filed_at = ?,
                    second_review_due_date = ?,
                    stage = 'OBJECTED',
                    version = version + 1,
                    updated_at = now(),
                    actor = ?,
                    correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setTimestamp(1, Timestamp.from(ctx.asOf()));
            ps.setDate(2, Date.valueOf(secondReviewDue));
            ps.setObject(3, ctx.actorId());
            ps.setObject(4, ctx.correlationId());
            ps.setObject(5, ctx.runId());
            ps.setObject(6, complaintId);
            ps.executeUpdate();
        }
        updateCaseStatusAndDue(conn, ctx.runId(), comp.caseId(), "UNDER_REVIEW", secondDueInstant);
        String evDigest = (objectionDigest != null && objectionDigest.matches("^[a-f0-9]{64}$"))
                ? objectionDigest
                : sha256Hex("objection|" + comp.caseRef() + "|" + objectionDate);
        appendCaseEvent(conn, ctx, comp.caseId(), "CUSTOMER_OBJECTION_FILED", evDigest, secondDueInstant);
        return requireComplaint(conn, ctx.runId(), complaintId, ctx.correlationId());
    }

    /**
     * Conducts independent second review after customer objection.
     * Reviewer person MUST be distinct from initial_responder (EG10 independence).
     */
    public ComplaintView recordSecondReview(
            Connection conn,
            RailsContext ctx,
            UUID complaintId,
            ComplaintDecision decision,
            String reviewDigest) throws SQLException {
        Objects.requireNonNull(decision, "decision");
        ComplaintView comp = lockComplaint(conn, ctx.runId(), complaintId, ctx.correlationId());
        ScopedPrincipal reviewer = requireHumanActor(conn, ctx, ACTION_SECOND_REVIEW, PURPOSE_CUSTOMER_DISPUTE, "CASE", comp.caseId());
        requireCaseAuthorized(conn, ctx, comp.caseId(), ACTION_SECOND_REVIEW, PURPOSE_CUSTOMER_DISPUTE);

        if ("SECOND_REVIEWED".equals(comp.stage()) && comp.secondDecision() == decision) {
            return comp;
        }
        if (!"OBJECTED".equals(comp.stage())) {
            throw new RailsException(RailsErrorCode.INVALID_STATE, ctx.correlationId(), "stage",
                    "Second review requires OBJECTED stage");
        }
        if (comp.initialResponderPersonId() != null && comp.initialResponderPersonId().equals(reviewer.personId())) {
            accessService.audit().recordDenial(conn, ctx.runId(), reviewer.actorId(), reviewer.personId(), null,
                    ACTION_SECOND_REVIEW, "CASE", comp.caseId(), PURPOSE_CUSTOMER_DISPUTE, ctx.policy(),
                    AccessDenialCode.SELF_APPROVAL, ctx.asOf(), ctx.correlationId(),
                    Map.of("reason", "same_person_second_review"));
            throw new RailsException(RailsErrorCode.SELF_APPROVAL, ctx.correlationId(), "reviewer",
                    "Second review must be conducted by a reviewer distinct from the initial responder (EG10)");
        }

        String noticeEn = "SIMULATION ONLY · ORG-1 · Second review for " + comp.caseRef() + ": " + decision.name() + ".";
        String noticeAr = "محاكاة فقط · ORG-1 · نتيجة المراجعة الثانية للشكوى " + comp.caseRef()
                + ": " + arabicDecisionLabel(decision) + ".";
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE controls.complaint
                SET second_reviewer = ?,
                    second_reviewed_at = ?,
                    second_decision = ?,
                    notice_en = ?,
                    notice_ar = ?,
                    stage = 'SECOND_REVIEWED',
                    version = version + 1,
                    updated_at = now(),
                    actor = ?,
                    correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setObject(1, reviewer.personId());
            ps.setTimestamp(2, Timestamp.from(ctx.asOf()));
            ps.setString(3, decision.name());
            ps.setString(4, noticeEn);
            ps.setString(5, noticeAr);
            ps.setObject(6, ctx.actorId());
            ps.setObject(7, ctx.correlationId());
            ps.setObject(8, ctx.runId());
            ps.setObject(9, complaintId);
            ps.executeUpdate();
        }
        String evDigest = (reviewDigest != null && reviewDigest.matches("^[a-f0-9]{64}$"))
                ? reviewDigest
                : sha256Hex("second-review|" + comp.caseRef() + "|" + decision);
        appendCaseEvent(conn, ctx, comp.caseId(), "SECOND_REVIEW_" + decision.name(), evDigest, null);
        return requireComplaint(conn, ctx.runId(), complaintId, ctx.correlationId());
    }

    /**
     * Escalates a complaint when:
     * (1) No initial response was issued by response_due_date, OR
     * (2) No second review was issued by second_review_due_date after objection, OR
     * (3) The second review rejected the customer's objection.
     */
    public ComplaintView escalate(
            Connection conn,
            RailsContext ctx,
            UUID complaintId,
            String reason) throws SQLException {
        if (reason == null || reason.isBlank()) {
            throw new RailsException(RailsErrorCode.INVALID_INPUT, ctx.correlationId(), "reason", "Escalation reason is required");
        }
        ComplaintView comp = lockComplaint(conn, ctx.runId(), complaintId, ctx.correlationId());
        requireCaseAuthorized(conn, ctx, comp.caseId(), ACTION_ESCALATE_COMPLAINT, PURPOSE_CUSTOMER_DISPUTE);

        if ("ESCALATED".equals(comp.stage())) {
            return comp;
        }
        LocalDate today = ctx.asOf().atZone(CAIRO_ZONE).toLocalDate();
        boolean nonresponseInitial = ("ACKNOWLEDGED".equals(comp.stage()) || "EXTERNAL_PENDING".equals(comp.stage()))
                && today.isAfter(comp.responseDueDate());
        boolean nonresponseSecond = "OBJECTED".equals(comp.stage())
                && comp.secondReviewDueDate() != null
                && today.isAfter(comp.secondReviewDueDate());
        boolean rejectedSecondReply = "SECOND_REVIEWED".equals(comp.stage())
                && comp.secondDecision() == ComplaintDecision.REJECTED;

        if (!nonresponseInitial && !nonresponseSecond && !rejectedSecondReply) {
            throw new RailsException(RailsErrorCode.INVALID_STATE, ctx.correlationId(), "stage",
                    "Escalation requires nonresponse past deadline or a REJECTED second review (EG10)");
        }

        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE controls.complaint
                SET escalated_at = ?,
                    escalation_reason = ?,
                    stage = 'ESCALATED',
                    version = version + 1,
                    updated_at = now(),
                    actor = ?,
                    correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setTimestamp(1, Timestamp.from(ctx.asOf()));
            ps.setString(2, reason);
            ps.setObject(3, ctx.actorId());
            ps.setObject(4, ctx.correlationId());
            ps.setObject(5, ctx.runId());
            ps.setObject(6, complaintId);
            ps.executeUpdate();
        }
        updateCaseStatusAndDue(conn, ctx.runId(), comp.caseId(), "ESCALATED", null);
        String eventAction = rejectedSecondReply ? "ESCALATED_REJECTED_SECOND_REVIEW" : "ESCALATED_NONRESPONSE";
        appendCaseEvent(conn, ctx, comp.caseId(), eventAction,
                sha256Hex("escalate|" + comp.caseRef() + "|" + reason), null);
        return requireComplaint(conn, ctx.runId(), complaintId, ctx.correlationId());
    }

    /**
     * Approves and posts a dispute refund linked to original_instruction through LedgerService.
     * - Requires separate approver distinct from both opener and initial responder (no self-approval).
     * - Enforces F3 daily cap via controls.limit_bucket FOR UPDATE.
     * - Verifies original_instruction ownership against comp.accountId() and POSTED/SETTLED state.
     * - For J05 (card): locks payments.card_authorization FOR UPDATE, enforces settled net-captured cap
     *   shared with CardService.refund, updates card_authorization.refunded_amount and records card_operation.
     * - For J04 (external peer transfer): locks payments.settlement_attempt FOR UPDATE, verifies SETTLED OUTGOING,
     *   enforces cumulative RETURN cap, and executes a proper J04 opposite RETURN payment flow
     *   (1110 -> 2130, 1100 -> 1110, 2130 -> 2010) linked via parent instruction.
     */
    public ComplaintView approveLinkedRefund(
            Connection conn,
            RailsContext ctx,
            UUID complaintId,
            long refundPiastres,
            String postingRule,
            String settlementDigest) throws SQLException {
        if (refundPiastres <= 0 || (!"J04".equals(postingRule) && !"J05".equals(postingRule))) {
            throw new RailsException(RailsErrorCode.INVALID_INPUT, ctx.correlationId(), "refund",
                    "Positive refundPiastres and postingRule J04 or J05 are required");
        }
        ComplaintView comp = lockComplaint(conn, ctx.runId(), complaintId, ctx.correlationId());
        ScopedPrincipal approver = requireHumanActor(conn, ctx, ACTION_APPROVE_DISPUTE_REFUND, PURPOSE_CUSTOMER_DISPUTE, "CASE", comp.caseId());
        requireCaseAuthorized(conn, ctx, comp.caseId(), ACTION_APPROVE_DISPUTE_REFUND, PURPOSE_CUSTOMER_DISPUTE);

        if (comp.originalInstructionId() == null || comp.accountId() == null) {
            throw new RailsException(RailsErrorCode.INVALID_STATE, ctx.correlationId(), "originalInstructionId",
                    "Dispute refund requires original payment instruction and customer account linkage (SV01)");
        }
        if (comp.refundJournalId() != null) {
            if (Long.valueOf(refundPiastres).equals(comp.refundAmountPiastres())) {
                return withReplay(comp, true);
            }
            throw new RailsException(RailsErrorCode.CONFLICT, ctx.correlationId(), "refundAmount",
                    "Dispute refund already posted with a different amount");
        }
        if ("CLOSED".equals(comp.stage())) {
            throw new RailsException(RailsErrorCode.INVALID_STATE, ctx.correlationId(), "stage",
                    "Closed complaint cannot originate a new refund");
        }
        if (approver.personId().equals(comp.openerPersonId())
                || (comp.initialResponderPersonId() != null && approver.personId().equals(comp.initialResponderPersonId()))) {
            accessService.audit().recordDenial(conn, ctx.runId(), approver.actorId(), approver.personId(), null,
                    ACTION_APPROVE_DISPUTE_REFUND, "CASE", comp.caseId(), PURPOSE_CUSTOMER_DISPUTE, ctx.policy(),
                    AccessDenialCode.SELF_APPROVAL, ctx.asOf(), ctx.correlationId(),
                    Map.of("reason", "dispute_refund_requires_separate_approver"));
            throw new RailsException(RailsErrorCode.SELF_APPROVAL, ctx.correlationId(), "approver",
                    "Dispute refund requires independent approver distinct from opener and initial responder");
        }
        if (comp.disputedAmountPiastres() != null && refundPiastres > comp.disputedAmountPiastres()) {
            throw new RailsException(RailsErrorCode.REFUND_EXCEEDS_CAPTURED, ctx.correlationId(), "refundAmount",
                    "Dispute refund " + refundPiastres + " exceeds disputed amount " + comp.disputedAmountPiastres());
        }

        AccountRow acct = requireActiveAccount(conn, ctx.runId(), comp.accountId(), ctx.correlationId());
        AccessDecision paymentDecision = accessService.requireCommandAuthority(conn, AccessRequest.of(
                ctx.runId(), ctx.actorId(), ACTION_APPROVE_DISPUTE_REFUND, "PAYMENT_OPERATIONS",
                ctx.policy(), "ACCOUNT", acct.id(), acct.branchId(),
                bank.access.Book.valueOf(acct.book().name()), refundPiastres,
                ctx.asOf(), ctx.correlationId(), false));
        reserveDailyCapIfPresent(conn, ctx, paymentDecision, ACTION_APPROVE_DISPUTE_REFUND, "PAYMENT_OPERATIONS", refundPiastres);

        PeriodRecord period = PeriodService.getOpenPeriod(conn, ctx.runId())
                .orElseThrow(() -> new RailsException(RailsErrorCode.PERIOD_NOT_OPEN, ctx.correlationId(),
                        "period", "No OPEN ledger period"));

        String evDigest = (settlementDigest != null && settlementDigest.matches("^[a-f0-9]{64}$"))
                ? settlementDigest
                : sha256Hex("sv01-refund|" + comp.caseRef() + "|" + comp.originalInstructionId() + "|" + refundPiastres);
        UUID evidenceId = LedgerService.createEvidence(conn, ctx.runId(), "DISPUTE_REFUND_SETTLEMENT",
                comp.caseRef(), 1, evDigest, "SV01_DISPUTE_RESOLUTION", ctx.actorId(), ctx.correlationId());

        UUID refundJournalId;
        if ("J05".equals(postingRule)) {
            refundJournalId = executeCardDisputeRefund(conn, ctx, comp, acct, period, refundPiastres, evidenceId, evDigest);
        } else {
            refundJournalId = executePeerJ04ReturnRefund(conn, ctx, comp, acct, period, refundPiastres, evidenceId, evDigest);
        }

        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE controls.complaint
                SET refund_amount = ?,
                    refund_approver = ?,
                    refund_journal = ?,
                    stage = 'CLOSED',
                    version = version + 1,
                    updated_at = now(),
                    actor = ?,
                    correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setLong(1, refundPiastres);
            ps.setObject(2, approver.personId());
            ps.setObject(3, refundJournalId);
            ps.setObject(4, ctx.actorId());
            ps.setObject(5, ctx.correlationId());
            ps.setObject(6, ctx.runId());
            ps.setObject(7, complaintId);
            ps.executeUpdate();
        }
        updateCaseStatusAndDue(conn, ctx.runId(), comp.caseId(), "CLOSED", null);
        appendCaseEvent(conn, ctx, comp.caseId(), "DISPUTE_REFUND_POSTED", evDigest, null);
        return requireComplaint(conn, ctx.runId(), complaintId, ctx.correlationId());
    }

    private UUID executeCardDisputeRefund(
            Connection conn,
            RailsContext ctx,
            ComplaintView comp,
            AccountRow acct,
            PeriodRecord period,
            long refundPiastres,
            UUID evidenceId,
            String evDigest) throws SQLException {
        UUID authId;
        UUID authAccountId;
        String authCode;
        long settledAmount;
        long refundedAmount;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, account, auth_code, settled_amount, refunded_amount
                FROM payments.card_authorization
                WHERE run = ? AND instruction = ?
                FOR UPDATE
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, comp.originalInstructionId());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new RailsException(RailsErrorCode.INVALID_STATE, ctx.correlationId(), "originalInstructionId",
                            "J05 dispute refund requires a linked CD01 card authorization");
                }
                authId = rs.getObject("id", UUID.class);
                authAccountId = rs.getObject("account", UUID.class);
                authCode = rs.getString("auth_code");
                settledAmount = rs.getLong("settled_amount");
                refundedAmount = rs.getLong("refunded_amount");
            }
        }
        if (!acct.id().equals(authAccountId)) {
            throw new RailsException(RailsErrorCode.FORBIDDEN, ctx.correlationId(), "originalInstructionId",
                    "Card authorization does not belong to complaint account");
        }
        long remainingRefundable = settledAmount - refundedAmount;
        if (refundPiastres > remainingRefundable) {
            throw new RailsException(RailsErrorCode.REFUND_EXCEEDS_CAPTURED, ctx.correlationId(), "refundAmount",
                    "Dispute refund " + refundPiastres + " exceeds remaining settled card capture " + remainingRefundable);
        }

        PostingRequest req = new PostingRequest(
                ctx.runId(),
                "sv01:j05-refund:" + comp.caseRef(),
                JournalKind.ORDINARY,
                "J05",
                period.id(),
                null,
                null,
                period.businessDate(),
                ctx.asOf(),
                "SV01:J05_REFUND:" + comp.caseRef(),
                "EGP",
                ctx.actorId(),
                ctx.correlationId(),
                List.of(
                        PostingLine.forGl("1100", acct.book(), acct.branchId(), Side.D, refundPiastres,
                                LineDetailRef.evidence(evidenceId),
                                LineDetailRef.caseRef(comp.caseId()),
                                LineDetailRef.instruction(comp.originalInstructionId())),
                        PostingLine.forAccount("2010", acct.book(), acct.branchId(), acct.id(), Side.C, refundPiastres,
                                LineDetailRef.caseRef(comp.caseId()))
                ));
        PostingResult posted;
        try {
            posted = LedgerService.post(conn, req);
        } catch (AccountingException ex) {
            throw new RailsException(RailsErrorCode.INVALID_STATE, ctx.correlationId(), "accounting", ex.getMessage(), ex);
        }

        // Update payments.card_authorization and append payments.card_operation atomically so CD01 & SV01 share one cap.
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE payments.card_authorization
                SET refunded_amount = refunded_amount + ?, version = version + 1, updated_at = now(),
                    actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setLong(1, refundPiastres);
            ps.setObject(2, ctx.actorId());
            ps.setObject(3, ctx.correlationId());
            ps.setObject(4, ctx.runId());
            ps.setObject(5, authId);
            ps.executeUpdate();
        }
        String opRef = "SV01:" + comp.caseRef();
        UUID opId = UUID.nameUUIDFromBytes(("card-op:" + ctx.runId() + ":" + authId + ":REFUND:" + opRef)
                .getBytes(StandardCharsets.UTF_8));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO payments.card_operation
                    (run, id, authorization_id, kind, operation_ref, amount, journal, evidence, request_hash, actor, correlation)
                VALUES (?, ?, ?, 'REFUND', ?, ?, ?, ?, ?, ?, ?)
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, opId);
            ps.setObject(3, authId);
            ps.setString(4, opRef);
            ps.setLong(5, refundPiastres);
            ps.setObject(6, posted.journalId());
            ps.setObject(7, evidenceId);
            ps.setString(8, sha256Hex("sv01-card-refund|" + authCode + "|" + opRef + "|" + refundPiastres));
            ps.setObject(9, ctx.actorId());
            ps.setObject(10, ctx.correlationId());
            ps.executeUpdate();
        }
        return posted.journalId();
    }

    private UUID executePeerJ04ReturnRefund(
            Connection conn,
            RailsContext ctx,
            ComplaintView comp,
            AccountRow acct,
            PeriodRecord period,
            long refundPiastres,
            UUID evidenceId,
            String evDigest) throws SQLException {
        UUID origAccountId;
        String origDirection;
        String origState;
        String origRail;
        String origAdapter;
        String origPeerCode;
        long origAmount;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT account, direction, state, rail, adapter, peer_code, amount
                FROM payments.settlement_attempt
                WHERE run = ? AND instruction = ?
                FOR UPDATE
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, comp.originalInstructionId());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new RailsException(RailsErrorCode.INVALID_STATE, ctx.correlationId(), "originalInstructionId",
                            "J04 dispute refund requires a linked settled PY02 external payment");
                }
                origAccountId = rs.getObject("account", UUID.class);
                origDirection = rs.getString("direction");
                origState = rs.getString("state");
                origRail = rs.getString("rail");
                origAdapter = rs.getString("adapter");
                origPeerCode = rs.getString("peer_code");
                origAmount = rs.getLong("amount");
            }
        }
        if (!acct.id().equals(origAccountId)) {
            throw new RailsException(RailsErrorCode.FORBIDDEN, ctx.correlationId(), "originalInstructionId",
                    "External payment does not belong to complaint account");
        }
        if (!"SETTLED".equals(origState) || !"OUTGOING".equals(origDirection)) {
            throw new RailsException(RailsErrorCode.INVALID_STATE, ctx.correlationId(), "originalInstructionId",
                    "J04 customer dispute refund requires a SETTLED OUTGOING external payment");
        }

        long priorReturned;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COALESCE(SUM(r.total), 0)
                FROM payments.instruction i
                JOIN payments.instruction_revision r
                  ON r.run = i.run AND r.instruction = i.id AND r.revision = i.current_revision
                WHERE i.run = ? AND i.parent = ? AND i.kind = 'RETURN'
                  AND i.state NOT IN ('REJECTED', 'CANCELLED', 'FAILED')
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, comp.originalInstructionId());
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                priorReturned = rs.getLong(1);
            }
        }
        if (refundPiastres > origAmount - priorReturned) {
            throw new RailsException(RailsErrorCode.REFUND_EXCEEDS_CAPTURED, ctx.correlationId(), "refundAmount",
                    "Cumulative J04 returns exceed original settled amount " + origAmount);
        }

        // Start a new opposite RETURN payment (CHART.md J04: 1110 -> 2130, 1100 -> 1110, 2130 -> 2010).
        String returnExtRef = "SV01-RET-" + comp.caseRef();
        UUID returnInstId = UUID.nameUUIDFromBytes(("sv01-ret-inst:" + ctx.runId() + ":" + comp.caseRef()).getBytes(StandardCharsets.UTF_8));
        UUID returnRevId = UUID.nameUUIDFromBytes(("sv01-ret-rev:" + ctx.runId() + ":" + comp.caseRef()).getBytes(StandardCharsets.UTF_8));
        String hash = sha256Hex("sv01-j04-ret|" + comp.caseRef() + "|" + comp.originalInstructionId() + "|" + refundPiastres);
        UUID ownerId = comp.customerCompanyId() != null ? comp.customerCompanyId() : comp.customerPersonId();
        String ownerKind = comp.customerCompanyId() != null ? "COMPANY" : "PERSON";

        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO payments.instruction (
                    run, id, kind, initiating_party, initiating_party_kind,
                    client_instruction_id, creation_hash, maker, state,
                    current_revision, parent, actor, correlation
                ) VALUES (?, ?, 'RETURN', ?, ?, ?, ?, ?, 'APPROVED', 1, ?, ?, ?)
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, returnInstId);
            ps.setObject(3, ownerId);
            ps.setString(4, ownerKind);
            ps.setString(5, returnExtRef);
            ps.setString(6, hash);
            ps.setObject(7, ctx.actorId());
            ps.setObject(8, comp.originalInstructionId());
            ps.setObject(9, ctx.actorId());
            ps.setObject(10, ctx.correlationId());
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO payments.instruction_revision (
                    run, id, instruction, revision, target, branch, total, currency,
                    digest, policy, reason, submitted_at, actor, correlation
                ) VALUES (?, ?, ?, 1, ?, ?, ?, 'EGP', ?, ?, ?, ?, ?, ?)
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, returnRevId);
            ps.setObject(3, returnInstId);
            ps.setObject(4, acct.id());
            ps.setObject(5, acct.branchId());
            ps.setLong(6, refundPiastres);
            ps.setString(7, hash);
            ps.setString(8, ctx.policy());
            ps.setString(9, "SV01 J04 dispute return " + comp.caseRef());
            ps.setTimestamp(10, Timestamp.from(ctx.asOf()));
            ps.setObject(11, ctx.actorId());
            ps.setObject(12, ctx.correlationId());
            ps.executeUpdate();
        }
        insertTransition(conn, ctx, returnInstId, 1, null, "APPROVED", "SV01 return initiated");

        // Leg 1: Incoming return clearing (1110 -> 2130)
        PostingResult clearPosted = LedgerService.post(conn, new PostingRequest(
                ctx.runId(), "sv01:j04-clear:" + comp.caseRef(), JournalKind.ORDINARY, "J04",
                period.id(), returnRevId, null, period.businessDate(), ctx.asOf(),
                "SV01:J04_CLEAR:" + comp.caseRef(), "EGP", ctx.actorId(), ctx.correlationId(),
                List.of(
                        PostingLine.forGl("1110", acct.book(), acct.branchId(), Side.D, refundPiastres,
                                LineDetailRef.instruction(returnInstId)),
                        PostingLine.forGl("2130", acct.book(), acct.branchId(), Side.C, refundPiastres,
                                LineDetailRef.instruction(returnInstId))
                )));
        // Leg 2: Final settlement receipt (1100 -> 1110)
        PostingResult receiptPosted = LedgerService.post(conn, new PostingRequest(
                ctx.runId(), "sv01:j04-receipt:" + comp.caseRef(), JournalKind.ORDINARY, "J04",
                period.id(), null, null, period.businessDate(), ctx.asOf(),
                "SV01:J04_RECEIPT:" + comp.caseRef(), "EGP", ctx.actorId(), ctx.correlationId(),
                List.of(
                        PostingLine.forGl("1100", acct.book(), acct.branchId(), Side.D, refundPiastres,
                                LineDetailRef.evidence(evidenceId), LineDetailRef.caseRef(comp.caseId())),
                        PostingLine.forGl("1110", acct.book(), acct.branchId(), Side.C, refundPiastres,
                                LineDetailRef.instruction(returnInstId))
                )));
        // Leg 3: Release to customer deposit (2130 -> 2010)
        PostingResult releasePosted = LedgerService.post(conn, new PostingRequest(
                ctx.runId(), "sv01:j04-release:" + comp.caseRef(), JournalKind.ORDINARY, "J04",
                period.id(), null, null, period.businessDate(), ctx.asOf(),
                "SV01:J04_RELEASE:" + comp.caseRef(), "EGP", ctx.actorId(), ctx.correlationId(),
                List.of(
                        PostingLine.forGl("2130", acct.book(), acct.branchId(), Side.D, refundPiastres,
                                LineDetailRef.instruction(returnInstId), LineDetailRef.caseRef(comp.caseId())),
                        PostingLine.forAccount("2010", acct.book(), acct.branchId(), acct.id(), Side.C, refundPiastres,
                                LineDetailRef.caseRef(comp.caseId()))
                )));

        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE payments.instruction
                SET state = 'RECONCILIATION_PENDING', posted_journal = ?, version = version + 1, updated_at = now()
                WHERE run = ? AND id = ?
                """)) {
            ps.setObject(1, clearPosted.journalId());
            ps.setObject(2, ctx.runId());
            ps.setObject(3, returnInstId);
            ps.executeUpdate();
        }
        insertTransition(conn, ctx, returnInstId, 2, "APPROVED", "RECONCILIATION_PENDING", "SV01 J04 return clearing");
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE payments.instruction
                SET state = 'SETTLED', version = version + 1, updated_at = now()
                WHERE run = ? AND id = ?
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, returnInstId);
            ps.executeUpdate();
        }
        insertTransition(conn, ctx, returnInstId, 3, "RECONCILIATION_PENDING", "SETTLED", "SV01 J04 return settled");

        UUID returnAttemptId = UUID.nameUUIDFromBytes(("sv01-ret-att:" + ctx.runId() + ":" + comp.caseRef()).getBytes(StandardCharsets.UTF_8));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO payments.settlement_attempt (
                    run, id, instruction, rail, direction, book, branch, account, amount, currency,
                    adapter, peer_code, external_ref, state, value_date, settlement_date, peer_ref,
                    confirmed, clearing_journal, settlement_journal, release_journal, actor, correlation
                ) VALUES (?, ?, ?, ?, 'INCOMING', ?, ?, ?, ?, 'EGP', ?, ?, ?, 'SETTLED', ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, returnAttemptId);
            ps.setObject(3, returnInstId);
            ps.setString(4, origRail);
            ps.setString(5, acct.book().name());
            ps.setObject(6, acct.branchId());
            ps.setObject(7, acct.id());
            ps.setLong(8, refundPiastres);
            ps.setString(9, origAdapter);
            ps.setString(10, origPeerCode);
            ps.setString(11, returnExtRef);
            ps.setDate(12, Date.valueOf(period.businessDate()));
            ps.setDate(13, Date.valueOf(period.businessDate()));
            ps.setString(14, "PEER-RET-" + comp.caseRef());
            ps.setTimestamp(15, Timestamp.from(ctx.asOf()));
            ps.setObject(16, clearPosted.journalId());
            ps.setObject(17, receiptPosted.journalId());
            ps.setObject(18, releasePosted.journalId());
            ps.setObject(19, ctx.actorId());
            ps.setObject(20, ctx.correlationId());
            ps.executeUpdate();
        }
        return releasePosted.journalId();
    }

    private void insertTransition(
            Connection conn, RailsContext ctx, UUID instId, int seq, String prev, String next, String reason)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO payments.transition
                    (run, id, instruction, seq, revision, previous, next, reason, at, actor, correlation)
                VALUES (?, ?, ?, ?, 1, ?, ?, ?, ?, ?, ?)
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, UUID.randomUUID());
            ps.setObject(3, instId);
            ps.setInt(4, seq);
            ps.setString(5, prev);
            ps.setString(6, next);
            ps.setString(7, reason);
            ps.setTimestamp(8, Timestamp.from(ctx.asOf()));
            ps.setObject(9, ctx.actorId());
            ps.setObject(10, ctx.correlationId());
            ps.executeUpdate();
        }
    }

    /**
     * Reads a complaint and its append-only case timeline strictly enforcing EG07/EG09 case scoping.
     */
    public ComplaintDetail readComplaintAuthorized(
            Connection conn, RailsContext ctx, UUID complaintId, String requestedPurpose) throws SQLException {
        ComplaintView comp = requireComplaint(conn, ctx.runId(), complaintId, ctx.correlationId());
        requireCaseAuthorized(conn, ctx, comp.caseId(), ACTION_VIEW_CASE, requestedPurpose);
        List<CaseEventView> events = loadCaseEvents(conn, ctx.runId(), comp.caseId());
        return new ComplaintDetail(comp, events);
    }

    /**
     * Reads any restricted controls.case_record timeline (e.g., AML or ATM discrepancy case)
     * strictly through AccessService.authorizeCaseAccess (EG07/EG09).
     */
    public List<CaseEventView> readCaseTimelineAuthorized(
            Connection conn, RailsContext ctx, UUID caseId, String requestedPurpose) throws SQLException {
        requireCaseAuthorized(conn, ctx, caseId, ACTION_VIEW_CASE, requestedPurpose);
        return loadCaseEvents(conn, ctx.runId(), caseId);
    }

    private void reserveDailyCapIfPresent(
            Connection conn, RailsContext ctx, AccessDecision decision, String action, String purpose, long amountPiastres)
            throws SQLException {
        if (amountPiastres <= 0 || decision == null || decision.grantId() == null || decision.personId() == null) {
            return;
        }
        Instant windowStart = ctx.asOf().atZone(CAIRO_ZONE).toLocalDate().atStartOfDay(CAIRO_ZONE).toInstant();
        String rule = "GRANT_DAILY_CAP:" + action;
        for (var budget : GrantBudget.limits(conn, ctx.runId(), decision.grantId(), decision.personId())) {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO controls.limit_bucket (run, id, scope, rule, window_start, cap, consumed)
                    VALUES (?, ?, ?, ?, ?, ?, 0)
                    ON CONFLICT (run, scope, rule, window_start) DO NOTHING
                    """)) {
                ps.setObject(1, ctx.runId());
                ps.setObject(2, UUID.randomUUID());
                ps.setString(3, budget.scope());
                ps.setString(4, rule);
                ps.setTimestamp(5, Timestamp.from(windowStart));
                ps.setLong(6, budget.cap());
                ps.executeUpdate();
            }
            UUID bucketId;
            long bucketCap;
            long consumed;
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT id, cap, consumed FROM controls.limit_bucket
                    WHERE run = ? AND scope = ? AND rule = ? AND window_start = ?
                    FOR UPDATE
                    """)) {
                ps.setObject(1, ctx.runId());
                ps.setString(2, budget.scope());
                ps.setString(3, rule);
                ps.setTimestamp(4, Timestamp.from(windowStart));
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    bucketId = rs.getObject("id", UUID.class);
                    bucketCap = rs.getLong("cap");
                    consumed = rs.getLong("consumed");
                }
            }
            long allowedCap = Math.min(bucketCap, budget.cap());
            if (amountPiastres > allowedCap - consumed) {
                accessService.audit().recordDenial(conn, ctx.runId(), decision.actorId(), decision.personId(), null,
                        action, "LIMIT_BUCKET", bucketId, purpose, ctx.policy(),
                        AccessDenialCode.DAILY_CAP_EXCEEDED, ctx.asOf(), ctx.correlationId(),
                        Map.of("rule", rule, "cap", allowedCap, "consumed", consumed));
                throw new AccessDeniedException(AccessDenialCode.DAILY_CAP_EXCEEDED, ctx.correlationId(),
                        "amount", "Daily aggregate cap exceeded for dispute refund");
            }
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE controls.limit_bucket
                    SET consumed = ?, cap = LEAST(cap, ?), version = version + 1, updated_at = now()
                    WHERE run = ? AND id = ?
                    """)) {
                ps.setLong(1, Math.addExact(consumed, amountPiastres));
                ps.setLong(2, budget.cap());
                ps.setObject(3, ctx.runId());
                ps.setObject(4, bucketId);
                ps.executeUpdate();
            }
        }
    }

    private record InstructionEligibility(long eligiblePrincipalPiastres) {}

    private InstructionEligibility inspectOriginalInstruction(
            Connection conn, UUID runId, UUID instructionId, UUID accountId, UUID correlationId) throws SQLException {
        String state;
        UUID source;
        UUID target;
        long total;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT i.state, r.source, r.target, r.total
                FROM payments.instruction i
                JOIN payments.instruction_revision r
                  ON r.run = i.run AND r.instruction = i.id AND r.revision = i.current_revision
                WHERE i.run = ? AND i.id = ?
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, instructionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new RailsException(RailsErrorCode.NOT_FOUND, correlationId, "originalInstructionId",
                            "Original payment instruction not found");
                }
                state = rs.getString("state");
                source = rs.getObject("source", UUID.class);
                target = rs.getObject("target", UUID.class);
                total = rs.getLong("total");
            }
        }
        if (!"POSTED".equals(state) && !"SETTLED".equals(state)) {
            throw new RailsException(RailsErrorCode.INVALID_STATE, correlationId, "originalInstructionId",
                    "Original payment instruction must be POSTED or SETTLED (state=" + state + ")");
        }
        if (!accountId.equals(source) && !accountId.equals(target)) {
            throw new RailsException(RailsErrorCode.FORBIDDEN, correlationId, "originalInstructionId",
                    "Original payment instruction does not belong to complaint account");
        }
        // If linked to a card authorization, cap disputed eligibility to captured/settled net amount (not full auth hold).
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT captured_amount, reversed_amount FROM payments.card_authorization
                WHERE run = ? AND instruction = ?
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, instructionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    long netCaptured = rs.getLong("captured_amount") - rs.getLong("reversed_amount");
                    return new InstructionEligibility(netCaptured);
                }
            }
        }
        return new InstructionEligibility(total);
    }

    private static String arabicDecisionLabel(ComplaintDecision decision) {
        return switch (decision) {
            case UPHELD -> "مقبولة";
            case REJECTED -> "مرفوضة";
            case PARTIAL -> "مقبولة جزئياً";
        };
    }

    private void requireCaseAuthorized(
            Connection conn, RailsContext ctx, UUID caseId, String action, String purpose) throws SQLException {
        AccessDecision dec = accessService.authorizeCaseAccess(
                conn, ctx.runId(), ctx.actorId(), caseId, action, purpose,
                ctx.policy(), ctx.asOf(), ctx.correlationId());
        if (!dec.allowed()) {
            throw new AccessDeniedException(
                    dec.denialCode() != null ? dec.denialCode() : AccessDenialCode.CASE_ACCESS_DENIED,
                    ctx.correlationId(),
                    "caseId",
                    dec.detail());
        }
    }

    private ScopedPrincipal requireHumanActor(
            Connection conn, RailsContext ctx, String action, String purpose, String resourceType, UUID resourceId)
            throws SQLException {
        Optional<ScopedPrincipal> opt = accessService.organization().resolveActorById(conn, ctx.runId(), ctx.actorId(), null);
        if (opt.isEmpty() || !opt.get().isActive() || opt.get().personId() == null) {
            AccessDenialCode code = opt.isEmpty() ? AccessDenialCode.ACTOR_NOT_FOUND : AccessDenialCode.ACTOR_INACTIVE;
            accessService.audit().recordDenial(conn, ctx.runId(),
                    opt.map(ScopedPrincipal::actorId).orElse(null),
                    opt.map(ScopedPrincipal::personId).orElse(null),
                    opt.isEmpty() ? ctx.actorId().toString() : null,
                    action, resourceType, resourceId, purpose, ctx.policy(), code, ctx.asOf(), ctx.correlationId(),
                    Map.of("reason", "human_actor_required"));
            throw new AccessDeniedException(code, ctx.correlationId(), "actor", "Active human actor required");
        }
        return opt.get();
    }

    private void appendCaseEvent(
            Connection conn, RailsContext ctx, UUID caseId, String action, String evidenceDigest, Instant due)
            throws SQLException {
        int nextSeq;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COALESCE(MAX(seq), 0) + 1 FROM controls.case_event WHERE run = ? AND case_id = ?
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, caseId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                nextSeq = rs.getInt(1);
            }
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO controls.case_event (run, id, case_id, seq, action, evidence_digest, due, actor, correlation)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, UUID.randomUUID());
            ps.setObject(3, caseId);
            ps.setInt(4, nextSeq);
            ps.setString(5, action);
            ps.setString(6, evidenceDigest);
            ps.setTimestamp(7, due == null ? null : Timestamp.from(due));
            ps.setObject(8, ctx.actorId());
            ps.setObject(9, ctx.correlationId());
            ps.executeUpdate();
        }
    }

    private void updateCaseStatusAndDue(Connection conn, UUID runId, UUID caseId, String status, Instant due)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE controls.case_record
                SET status = ?, due = COALESCE(?, due), version = version + 1, updated_at = now()
                WHERE run = ? AND id = ?
                """)) {
            ps.setString(1, status);
            ps.setTimestamp(2, due == null ? null : Timestamp.from(due));
            ps.setObject(3, runId);
            ps.setObject(4, caseId);
            ps.executeUpdate();
        }
    }

    private List<CaseEventView> loadCaseEvents(Connection conn, UUID runId, UUID caseId) throws SQLException {
        List<CaseEventView> events = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, case_id, seq, action, evidence_digest, due, created_at, actor
                FROM controls.case_event
                WHERE run = ? AND case_id = ?
                ORDER BY seq ASC
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, caseId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Timestamp due = rs.getTimestamp("due");
                    events.add(new CaseEventView(
                            rs.getObject("id", UUID.class),
                            rs.getObject("case_id", UUID.class),
                            rs.getInt("seq"),
                            rs.getString("action"),
                            rs.getString("evidence_digest"),
                            due == null ? null : due.toInstant(),
                            rs.getTimestamp("created_at").toInstant(),
                            rs.getObject("actor", UUID.class)));
                }
            }
        }
        return List.copyOf(events);
    }

    private record AccountRow(UUID id, UUID branchId, Book book, String status, LocalDate closed) {}

    private AccountRow requireAccount(Connection conn, UUID runId, UUID accountId, UUID correlationId)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, branch, book, status, closed FROM accounts.account WHERE run = ? AND id = ?
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, accountId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new RailsException(RailsErrorCode.NOT_FOUND, correlationId, "accountId", "Account not found");
                }
                Date closed = rs.getDate("closed");
                return new AccountRow(
                        rs.getObject("id", UUID.class),
                        rs.getObject("branch", UUID.class),
                        Book.valueOf(rs.getString("book")),
                        rs.getString("status"),
                        closed == null ? null : closed.toLocalDate());
            }
        }
    }

    private AccountRow requireActiveAccount(Connection conn, UUID runId, UUID accountId, UUID correlationId)
            throws SQLException {
        AccountRow row = requireAccount(conn, runId, accountId, correlationId);
        if (!"ACTIVE".equals(row.status()) || row.closed() != null) {
            throw new RailsException(RailsErrorCode.ACCOUNT_INACTIVE, correlationId, "accountId", "Account not active");
        }
        return row;
    }

    private Optional<ComplaintView> findByClientComplaintId(Connection conn, UUID runId, String clientComplaintId)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SELECT_COMPLAINT + " WHERE run = ? AND client_complaint_id = ?")) {
            ps.setObject(1, runId);
            ps.setString(2, clientComplaintId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapComplaint(rs, false)) : Optional.empty();
            }
        }
    }

    private ComplaintView requireComplaint(Connection conn, UUID runId, UUID id, UUID correlationId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SELECT_COMPLAINT + " WHERE run = ? AND id = ?")) {
            ps.setObject(1, runId);
            ps.setObject(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new RailsException(RailsErrorCode.NOT_FOUND, correlationId, "complaintId", "Complaint not found");
                }
                return mapComplaint(rs, false);
            }
        }
    }

    private ComplaintView lockComplaint(Connection conn, UUID runId, UUID id, UUID correlationId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SELECT_COMPLAINT + " WHERE run = ? AND id = ? FOR UPDATE")) {
            ps.setObject(1, runId);
            ps.setObject(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new RailsException(RailsErrorCode.NOT_FOUND, correlationId, "complaintId", "Complaint not found");
                }
                return mapComplaint(rs, false);
            }
        }
    }

    private static final String SELECT_COMPLAINT = """
            SELECT id, run, case_id, case_ref, client_complaint_id,
                   customer_person, customer_company, account, original_instruction, disputed_amount,
                   received_date, ack_due_date, acknowledged_at, external_party_involved, timing_notice_sent_at,
                   response_due_date, initial_responded_at, initial_responder, initial_decision,
                   objection_due_date, objection_filed_at, second_review_due_date,
                   second_reviewer, second_reviewed_at, second_decision,
                   escalated_at, escalation_reason, opener_person, refund_amount, refund_approver, refund_journal,
                   notice_en, notice_ar, stage, version
            FROM controls.complaint
            """;

    private static ComplaintView mapComplaint(ResultSet rs, boolean replay) throws SQLException {
        long disputed = rs.getLong("disputed_amount");
        Long disputedObj = rs.wasNull() ? null : disputed;
        long refund = rs.getLong("refund_amount");
        Long refundObj = rs.wasNull() ? null : refund;
        Timestamp timing = rs.getTimestamp("timing_notice_sent_at");
        Timestamp initResp = rs.getTimestamp("initial_responded_at");
        Date objDue = rs.getDate("objection_due_date");
        Timestamp objFiled = rs.getTimestamp("objection_filed_at");
        Date secDue = rs.getDate("second_review_due_date");
        Timestamp secRev = rs.getTimestamp("second_reviewed_at");
        Timestamp escAt = rs.getTimestamp("escalated_at");
        String initDec = rs.getString("initial_decision");
        String secDec = rs.getString("second_decision");
        return new ComplaintView(
                rs.getObject("id", UUID.class),
                rs.getObject("run", UUID.class),
                rs.getObject("case_id", UUID.class),
                rs.getString("case_ref"),
                rs.getString("client_complaint_id"),
                rs.getObject("customer_person", UUID.class),
                rs.getObject("customer_company", UUID.class),
                rs.getObject("account", UUID.class),
                rs.getObject("original_instruction", UUID.class),
                disputedObj,
                rs.getDate("received_date").toLocalDate(),
                rs.getDate("ack_due_date").toLocalDate(),
                rs.getTimestamp("acknowledged_at").toInstant(),
                rs.getBoolean("external_party_involved"),
                timing == null ? null : timing.toInstant(),
                rs.getDate("response_due_date").toLocalDate(),
                initResp == null ? null : initResp.toInstant(),
                rs.getObject("initial_responder", UUID.class),
                initDec == null ? null : ComplaintDecision.valueOf(initDec),
                objDue == null ? null : objDue.toLocalDate(),
                objFiled == null ? null : objFiled.toInstant(),
                secDue == null ? null : secDue.toLocalDate(),
                rs.getObject("second_reviewer", UUID.class),
                secRev == null ? null : secRev.toInstant(),
                secDec == null ? null : ComplaintDecision.valueOf(secDec),
                escAt == null ? null : escAt.toInstant(),
                rs.getString("escalation_reason"),
                rs.getObject("opener_person", UUID.class),
                refundObj,
                rs.getObject("refund_approver", UUID.class),
                rs.getObject("refund_journal", UUID.class),
                rs.getString("notice_en"),
                rs.getString("notice_ar"),
                rs.getString("stage"),
                rs.getLong("version"),
                replay);
    }

    private static ComplaintView withReplay(ComplaintView c, boolean replay) {
        return new ComplaintView(
                c.id(), c.runId(), c.caseId(), c.caseRef(), c.clientComplaintId(),
                c.customerPersonId(), c.customerCompanyId(), c.accountId(), c.originalInstructionId(),
                c.disputedAmountPiastres(), c.receivedDate(), c.ackDueDate(), c.acknowledgedAt(),
                c.externalPartyInvolved(), c.timingNoticeSentAt(), c.responseDueDate(),
                c.initialRespondedAt(), c.initialResponderPersonId(), c.initialDecision(),
                c.objectionDueDate(), c.objectionFiledAt(), c.secondReviewDueDate(),
                c.secondReviewerPersonId(), c.secondReviewedAt(), c.secondDecision(),
                c.escalatedAt(), c.escalationReason(), c.openerPersonId(), c.refundAmountPiastres(),
                c.refundApproverPersonId(), c.refundJournalId(), c.noticeEn(), c.noticeAr(),
                c.stage(), c.version(), replay);
    }

    private static String sha256Hex(String input) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
