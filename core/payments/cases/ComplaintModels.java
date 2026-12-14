package bank.payments.cases;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Immutable models for SV01 disputes, complaints (EG10), and append-only case events (EG07/EG09).
 */
public final class ComplaintModels {

    private ComplaintModels() {}

    public enum ComplaintDecision { UPHELD, REJECTED, PARTIAL }

    public record CaseEventView(
            UUID id,
            UUID caseId,
            int seq,
            String action,
            String evidenceDigest,
            Instant due,
            Instant createdAt,
            UUID actorId) {}

    public record ComplaintView(
            UUID id,
            UUID runId,
            UUID caseId,
            String caseRef,
            String clientComplaintId,
            UUID customerPersonId,
            UUID customerCompanyId,
            UUID accountId,
            UUID originalInstructionId,
            Long disputedAmountPiastres,
            LocalDate receivedDate,
            LocalDate ackDueDate,
            Instant acknowledgedAt,
            boolean externalPartyInvolved,
            Instant timingNoticeSentAt,
            LocalDate responseDueDate,
            Instant initialRespondedAt,
            UUID initialResponderPersonId,
            ComplaintDecision initialDecision,
            LocalDate objectionDueDate,
            Instant objectionFiledAt,
            LocalDate secondReviewDueDate,
            UUID secondReviewerPersonId,
            Instant secondReviewedAt,
            ComplaintDecision secondDecision,
            Instant escalatedAt,
            String escalationReason,
            UUID openerPersonId,
            Long refundAmountPiastres,
            UUID refundApproverPersonId,
            UUID refundJournalId,
            String noticeEn,
            String noticeAr,
            String stage,
            long version,
            boolean idempotentReplay) {}

    public record ComplaintDetail(
            ComplaintView complaint,
            List<CaseEventView> timeline) {}
}
