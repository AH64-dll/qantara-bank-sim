package bank.payments.rails;

import bank.accounting.Book;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

/**
 * Immutable request/response models for P1 payment rails:
 * CD01 cards, CS02 ATM, PY02 peer clearing/settlement, and PY03 scheduled bills/payments.
 */
public final class RailsModels {

    private RailsModels() {}

    public record RailsContext(
            UUID runId,
            UUID actorId,
            UUID correlationId,
            String requestKey,
            String policy,
            Instant asOf) {
        public RailsContext {
            if (runId == null || actorId == null || correlationId == null || asOf == null) {
                throw new IllegalArgumentException("runId, actorId, correlationId and asOf are required");
            }
            if (policy == null || policy.isBlank()) {
                policy = "ORG-1";
            }
        }
    }

    // ---- CD01 Cards ----

    public enum CardKind { VIRTUAL_DEBIT, PHYSICAL_DEBIT }
    public enum CardStatus { ISSUED, ACTIVE, FROZEN, EXPIRED, CLOSED }

    public record CardInstrument(
            UUID id,
            UUID runId,
            String syntheticToken,
            UUID accountId,
            Book book,
            CardKind kind,
            CardStatus status,
            LocalDate expiry,
            long spendLimitPiastres,
            long version) {}

    public record CardAuthorizationView(
            UUID id,
            UUID runId,
            UUID instrumentId,
            UUID accountId,
            Book book,
            UUID instructionId,
            UUID holdId,
            String merchantRef,
            String authCode,
            long authorizedPiastres,
            long capturedPiastres,
            long releasedPiastres,
            long settledPiastres,
            long reversedPiastres,
            long refundedPiastres,
            String state,
            Instant expiresAt,
            long version) {
        public long remainingHoldPiastres() {
            return authorizedPiastres - capturedPiastres - releasedPiastres;
        }

        public long netCapturedPiastres() {
            return capturedPiastres - reversedPiastres;
        }

        public long refundablePiastres() {
            return settledPiastres - refundedPiastres;
        }
    }

    public record CardOperationResult(
            UUID operationId,
            CardAuthorizationView authorization,
            UUID journalId,
            UUID evidenceId,
            boolean idempotentReplay) {}

    // ---- CS02 ATM ----

    public record AtmSessionView(
            UUID id,
            UUID runId,
            UUID cashUnitId,
            UUID branchId,
            Book book,
            UUID accountId,
            UUID instructionId,
            UUID holdId,
            String terminalRef,
            long amountPiastres,
            String state,
            UUID dispenseJournalId,
            UUID discrepancyCaseId,
            UUID terminalEvidenceId,
            UUID resolverPersonId,
            long version) {}

    // ---- PY02 Peer Clearing & Settlement ----

    public enum PaymentRail { INSTANT, BATCH, GROSS }
    public enum RailDirection { OUTGOING, INCOMING }

    public record RailCutoff(
            UUID id,
            UUID runId,
            PaymentRail rail,
            LocalTime cutoffTimeCairo,
            boolean active) {}

    public record SettlementAttemptView(
            UUID id,
            UUID runId,
            UUID instructionId,
            String rail,
            RailDirection direction,
            Book book,
            UUID branchId,
            UUID accountId,
            long amountPiastres,
            String currency,
            String adapter,
            String peerCode,
            String externalRef,
            String state,
            LocalDate valueDate,
            LocalDate settlementDate,
            String peerRef,
            Instant confirmedAt,
            UUID clearingJournalId,
            UUID settlementJournalId,
            UUID releaseJournalId,
            UUID rejectionJournalId,
            long version) {}

    public record PeerStatementLineInput(
            int seq,
            String externalRef,
            String peerRef,
            Book book,
            String currency,
            long amountPiastres,
            RailDirection direction) {}

    public record PeerReconciliationReport(
            String adapter,
            String peerCode,
            String statementRef,
            LocalDate cutoffDate,
            String statementDigest,
            int totalLines,
            int matchedCount,
            int unmatchedCount,
            List<String> unmatchedExternalRefs,
            List<String> missingFromPeerStatementRefs,
            long bankSettledOutgoingPiastres,
            long bankSettledIncomingPiastres,
            long peerStatementOutgoingPiastres,
            long peerStatementIncomingPiastres,
            long peerOpenClearing1110Piastres,
            long peerOpenClearing2100Piastres,
            long peerOpenClearing2130Piastres,
            long bookGl1100BalancePiastres,
            long bookGl2110BalancePiastres) {}

    // ---- PY03 Scheduled Payments & Bills ----

    public enum ScheduleKind { INTERNAL_TRANSFER, EXTERNAL_BILL }
    public enum ScheduleCadence { ONCE, DAILY, WEEKLY, MONTHLY }

    public record ScheduleView(
            UUID id,
            UUID runId,
            String clientScheduleId,
            ScheduleKind kind,
            UUID sourceAccountId,
            Book sourceBook,
            UUID targetAccountId,
            String billerCode,
            String billerRef,
            String peerCode,
            PaymentRail rail,
            long amountPiastres,
            String currency,
            ScheduleCadence cadence,
            LocalDate startDate,
            LocalDate endDate,
            String status,
            Instant cancelledAt,
            long version) {}

    public record ScheduleOccurrenceView(
            UUID id,
            UUID runId,
            UUID scheduleId,
            LocalDate scheduledDate,
            String state,
            UUID instructionId,
            UUID journalId,
            Instant executedAt,
            boolean idempotentReplay) {}
}
