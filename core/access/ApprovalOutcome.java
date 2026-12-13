package bank.access;

import java.util.UUID;

/** Result of recording a signatory approval within a database transaction. */
public record ApprovalOutcome(
        UUID approvalId,
        UUID instructionId,
        UUID revisionId,
        int revisionNo,
        UUID approverPersonId,
        UUID mandateId,
        ApprovalDecision decision,
        int approvalsCount,
        int requiredQuorum,
        boolean quorumMet,
        boolean dailyCapConsumed,
        UUID auditEventId) {}
