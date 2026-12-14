package bank.payments.rails;

import bank.access.AccessService;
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
import bank.payments.cases.EgyptianCalendar;
import bank.payments.rails.RailsAuthorization.AccountInfo;
import bank.payments.rails.RailsAuthorization.OwnerInfo;
import bank.payments.rails.RailsModels.PaymentRail;
import bank.payments.rails.RailsModels.PeerReconciliationReport;
import bank.payments.rails.RailsModels.PeerStatementLineInput;
import bank.payments.rails.RailsModels.RailCutoff;
import bank.payments.rails.RailsModels.RailDirection;
import bank.payments.rails.RailsModels.RailsContext;
import bank.payments.rails.RailsModels.SettlementAttemptView;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * PY02 Instant, batch and gross external transfers, rail cutoffs, J04 clearing/settlement,
 * provisional incoming funds blocking, late confirmation across period close, pre-final rejection,
 * settled returns, and peer statement reconciliation.
 */
public final class PeerRailService {

    private final RailsAuthorization auth;

    public PeerRailService(AccessService accessService) {
        this.auth = new RailsAuthorization(Objects.requireNonNull(accessService, "accessService"));
    }

    public RailCutoff configureCutoff(
            Connection conn, RailsContext ctx, PaymentRail rail, LocalTime cutoffTimeCairo) throws SQLException {
        Objects.requireNonNull(rail, "rail");
        Objects.requireNonNull(cutoffTimeCairo, "cutoffTimeCairo");
        auth.requireGrant(conn, ctx, RailsAuthorization.ACTION_CONFIGURE_RAIL, RailsAuthorization.PURPOSE_PAYMENT_OPS,
                "RUN", ctx.runId(), null, null, null);

        UUID id = UUID.nameUUIDFromBytes(("cutoff:" + ctx.runId() + ":" + rail.name()).getBytes(StandardCharsets.UTF_8));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO payments.rail_cutoff (run, id, rail, cutoff_time, active, actor, correlation)
                VALUES (?, ?, ?, ?, true, ?, ?)
                ON CONFLICT (run, rail) DO UPDATE
                SET cutoff_time = EXCLUDED.cutoff_time, active = true,
                    version = payments.rail_cutoff.version + 1, updated_at = now(),
                    actor = EXCLUDED.actor, correlation = EXCLUDED.correlation
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, id);
            ps.setString(3, rail.name());
            ps.setTime(4, Time.valueOf(cutoffTimeCairo));
            ps.setObject(5, ctx.actorId());
            ps.setObject(6, ctx.correlationId());
            ps.executeUpdate();
        }
        return new RailCutoff(id, ctx.runId(), rail, cutoffTimeCairo, true);
    }

    public LocalDate resolveValueDate(Connection conn, UUID runId, PaymentRail rail, LocalDate businessDate, LocalTime cairoTime)
            throws SQLException {
        LocalTime cutoff = findCutoffTime(conn, runId, rail).orElse(null);
        boolean afterCutoff = cutoff != null && cairoTime.isAfter(cutoff);
        var holidays = EgyptianCalendar.loadHolidays(conn, runId);
        if (afterCutoff) {
            return EgyptianCalendar.addWorkingDays(businessDate, 1, holidays);
        }
        return EgyptianCalendar.addWorkingDays(businessDate, 0, holidays);
    }

    /**
     * Submits an outgoing external transfer (J04 clearing: 2010 -> 2100).
     * Respects rail cutoffs for value_date. Idempotent on (adapter, externalRef).
     */
    public SettlementAttemptView submitOutgoing(
            Connection conn,
            RailsContext ctx,
            UUID sourceAccountId,
            PaymentRail rail,
            String adapter,
            String peerCode,
            String externalRef,
            long amountPiastres,
            UUID parentInstructionId,
            String instructionKindOverride) throws SQLException {
        Objects.requireNonNull(rail, "rail");
        RailsAuthorization.requireSimulatedAdapter(adapter, ctx.correlationId());
        if (peerCode == null || peerCode.isBlank() || externalRef == null || externalRef.isBlank() || amountPiastres <= 0) {
            throw new RailsException(RailsErrorCode.INVALID_INPUT, ctx.correlationId(), "externalRef",
                    "peerCode, externalRef and positive amount are required");
        }

        AccountInfo acct = auth.requireActiveAccount(conn, ctx.runId(), sourceAccountId, ctx.correlationId(), "sourceAccountId");
        String action = "RETURN".equals(instructionKindOverride)
                ? RailsAuthorization.ACTION_SUBMIT_RETURN
                : RailsAuthorization.ACTION_SUBMIT_EXTERNAL;
        var grantDecision = auth.requireGrant(conn, ctx, action, RailsAuthorization.PURPOSE_PAYMENT_OPS,
                "ACCOUNT", acct.id(), acct.branchId(), acct.book(), amountPiastres);

        Optional<SettlementAttemptView> existing = findByExternalRef(conn, ctx.runId(), adapter, externalRef);
        if (existing.isPresent()) {
            SettlementAttemptView e = existing.get();
            if (e.direction() == RailDirection.OUTGOING && e.accountId().equals(sourceAccountId)
                    && e.peerCode().equals(peerCode) && e.amountPiastres() == amountPiastres
                    && e.rail().equals(rail.name())) {
                return e;
            }
            throw new RailsException(RailsErrorCode.CONFLICT, ctx.correlationId(), "externalRef",
                    "External reference already exists with different economic terms");
        }
        auth.reserveDailyCapIfPresent(conn, ctx, grantDecision, action, RailsAuthorization.PURPOSE_PAYMENT_OPS, amountPiastres);

        PeriodRecord period = requireOpenPeriod(conn, ctx);
        LocalTime cairoTime = ctx.asOf().atZone(RailsAuthorization.CAIRO_ZONE).toLocalTime();
        LocalDate valueDate = resolveValueDate(conn, ctx.runId(), rail, period.businessDate(), cairoTime);

        String kind = instructionKindOverride != null ? instructionKindOverride : "EXTERNAL_PAYMENT";
        OwnerInfo owner = auth.requireActiveOwner(conn, ctx.runId(), acct.id(), ctx.asOf(), ctx.correlationId());
        UUID instructionId = UUID.nameUUIDFromBytes(("py02-out-inst:" + ctx.runId() + ":" + adapter + ":" + externalRef).getBytes(StandardCharsets.UTF_8));
        UUID revisionId = UUID.nameUUIDFromBytes(("py02-out-rev:" + ctx.runId() + ":" + adapter + ":" + externalRef).getBytes(StandardCharsets.UTF_8));
        String hash = RailsAuthorization.sha256Hex("py02-out|" + adapter + "|" + peerCode + "|" + externalRef + "|" + acct.id() + "|" + amountPiastres);

        RailsAuthorization.insertInstructionAndRevision(
                conn, ctx.runId(), instructionId, revisionId, kind, owner,
                "PY02:OUT:" + externalRef, hash, "APPROVED", parentInstructionId,
                acct.id(), null, null, acct.branchId(), amountPiastres,
                ctx.policy(), "PY02 outgoing clearing " + rail.name() + " to " + peerCode,
                ctx.asOf(), ctx.actorId(), ctx.correlationId());

        PostingRequest req = new PostingRequest(
                ctx.runId(),
                "j04:out-clear:" + adapter + ":" + externalRef,
                JournalKind.ORDINARY,
                "J04",
                period.id(),
                revisionId,
                null,
                valueDate,
                ctx.asOf(),
                "J04:OUT_CLEAR:" + peerCode + ":" + externalRef,
                "EGP",
                ctx.actorId(),
                ctx.correlationId(),
                List.of(
                        PostingLine.forAccount("2010", acct.book(), acct.branchId(), acct.id(), Side.D, amountPiastres),
                        PostingLine.forGl("2100", acct.book(), acct.branchId(), Side.C, amountPiastres,
                                LineDetailRef.instruction(instructionId))
                ));
        PostingResult cleared;
        try {
            cleared = LedgerService.post(conn, req);
        } catch (AccountingException ex) {
            throw CardService.mapAccountingException(ex, ctx.correlationId());
        }

        RailsAuthorization.transitionInstructionState(conn, ctx.runId(), instructionId,
                "APPROVED", "RECONCILIATION_PENDING", cleared.journalId(),
                "J04 outgoing clearing posted pending peer settlement", ctx.asOf(), ctx.actorId(), ctx.correlationId());

        UUID attemptId = UUID.nameUUIDFromBytes(("py02-att:" + ctx.runId() + ":" + adapter + ":" + externalRef).getBytes(StandardCharsets.UTF_8));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO payments.settlement_attempt (
                    run, id, instruction, rail, direction, book, branch, account, amount, currency,
                    adapter, peer_code, external_ref, state, value_date, clearing_journal, actor, correlation
                ) VALUES (?, ?, ?, ?, 'OUTGOING', ?, ?, ?, ?, 'EGP', ?, ?, ?, 'ACCEPTED', ?, ?, ?, ?)
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, attemptId);
            ps.setObject(3, instructionId);
            ps.setString(4, rail.name());
            ps.setString(5, acct.book().name());
            ps.setObject(6, acct.branchId());
            ps.setObject(7, acct.id());
            ps.setLong(8, amountPiastres);
            ps.setString(9, adapter);
            ps.setString(10, peerCode);
            ps.setString(11, externalRef);
            ps.setDate(12, Date.valueOf(valueDate));
            ps.setObject(13, cleared.journalId());
            ps.setObject(14, ctx.actorId());
            ps.setObject(15, ctx.correlationId());
            ps.executeUpdate();
        }
        return requireAttempt(conn, ctx.runId(), attemptId, ctx.correlationId());
    }

    /**
     * Settles an outgoing external transfer upon peer settlement confirmation (J04: 2100 -> 1100).
     * Idempotent on replay.
     */
    public SettlementAttemptView settleOutgoing(
            Connection conn,
            RailsContext ctx,
            UUID attemptId,
            String peerRef,
            LocalDate settlementDate,
            String statementDigest) throws SQLException {
        if (peerRef == null || peerRef.isBlank() || settlementDate == null) {
            throw new RailsException(RailsErrorCode.INVALID_INPUT, ctx.correlationId(), "peerRef",
                    "peerRef and settlementDate are required for final settlement");
        }
        SettlementAttemptView att = lockAttempt(conn, ctx.runId(), attemptId, ctx.correlationId());
        if (att.direction() != RailDirection.OUTGOING) {
            throw new RailsException(RailsErrorCode.INVALID_STATE, ctx.correlationId(), "attemptId",
                    "Attempt is not OUTGOING");
        }
        var grantDecision = auth.requireGrant(conn, ctx, RailsAuthorization.ACTION_SETTLE_PEER, RailsAuthorization.PURPOSE_PAYMENT_OPS,
                "ACCOUNT", att.accountId(), att.branchId(), att.book(), att.amountPiastres());

        if ("SETTLED".equals(att.state())) {
            if (peerRef.equals(att.peerRef()) && settlementDate.equals(att.settlementDate())) {
                return att;
            }
            throw new RailsException(RailsErrorCode.CONFLICT, ctx.correlationId(), "peerRef",
                    "Attempt already settled with different peerRef or settlementDate");
        }
        if ("REJECTED".equals(att.state())) {
            throw new RailsException(RailsErrorCode.INVALID_STATE, ctx.correlationId(), "attemptId",
                    "Rejected attempt cannot be settled");
        }
        auth.reserveDailyCapIfPresent(conn, ctx, grantDecision,
                RailsAuthorization.ACTION_SETTLE_PEER, RailsAuthorization.PURPOSE_PAYMENT_OPS, att.amountPiastres());

        PeriodRecord period = requireOpenPeriod(conn, ctx);
        String evDigest = (statementDigest != null && statementDigest.matches("^[a-f0-9]{64}$"))
                ? statementDigest
                : RailsAuthorization.sha256Hex("j04:out-settle|" + att.adapter() + "|" + att.externalRef() + "|" + peerRef);
        UUID evidenceId = LedgerService.createEvidence(conn, ctx.runId(), "SETTLEMENT_STATEMENT",
                att.adapter() + ":" + peerRef, 1, evDigest, att.peerCode(), ctx.actorId(), ctx.correlationId());

        PostingRequest req = new PostingRequest(
                ctx.runId(),
                "j04:out-settle:" + att.adapter() + ":" + att.externalRef(),
                JournalKind.ORDINARY,
                "J04",
                period.id(),
                null,
                null,
                att.valueDate(),
                ctx.asOf(),
                "J04:OUT_SETTLE:" + att.peerCode() + ":" + peerRef,
                "EGP",
                ctx.actorId(),
                ctx.correlationId(),
                List.of(
                        PostingLine.forGl("2100", att.book(), att.branchId(), Side.D, att.amountPiastres(),
                                LineDetailRef.instruction(att.instructionId())),
                        PostingLine.forGl("1100", att.book(), att.branchId(), Side.C, att.amountPiastres(),
                                LineDetailRef.evidence(evidenceId))
                ));
        PostingResult settled;
        try {
            settled = LedgerService.post(conn, req);
        } catch (AccountingException ex) {
            throw CardService.mapAccountingException(ex, ctx.correlationId());
        }

        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE payments.settlement_attempt
                SET state = 'SETTLED', settlement_date = ?, peer_ref = ?, confirmed = ?,
                    settlement_journal = ?, version = version + 1, updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setDate(1, Date.valueOf(settlementDate));
            ps.setString(2, peerRef);
            ps.setTimestamp(3, Timestamp.from(ctx.asOf()));
            ps.setObject(4, settled.journalId());
            ps.setObject(5, ctx.actorId());
            ps.setObject(6, ctx.correlationId());
            ps.setObject(7, ctx.runId());
            ps.setObject(8, attemptId);
            ps.executeUpdate();
        }
        String curInstState = RailsAuthorization.loadInstructionState(conn, ctx.runId(), att.instructionId());
        if (!RailsAuthorization.isTerminalInstructionState(curInstState)) {
            RailsAuthorization.transitionInstructionState(conn, ctx.runId(), att.instructionId(),
                    curInstState, "SETTLED", null,
                    "J04 outgoing final settlement " + peerRef, ctx.asOf(), ctx.actorId(), ctx.correlationId());
        }
        return requireAttempt(conn, ctx.runId(), attemptId, ctx.correlationId());
    }

    /**
     * Accepts an incoming external transfer provisionally (J04: 1110 -> 2130).
     * Customer availability (2010 / accounts.position) is strictly UNCHANGED until final confirmation.
     * Idempotent on (adapter, externalRef).
     */
    public SettlementAttemptView acceptIncoming(
            Connection conn,
            RailsContext ctx,
            UUID beneficiaryAccountId,
            PaymentRail rail,
            String adapter,
            String peerCode,
            String externalRef,
            long amountPiastres,
            LocalDate valueDateOverride,
            UUID parentInstructionId,
            String instructionKindOverride) throws SQLException {
        Objects.requireNonNull(rail, "rail");
        RailsAuthorization.requireSimulatedAdapter(adapter, ctx.correlationId());
        if (peerCode == null || peerCode.isBlank() || externalRef == null || externalRef.isBlank() || amountPiastres <= 0) {
            throw new RailsException(RailsErrorCode.INVALID_INPUT, ctx.correlationId(), "externalRef",
                    "peerCode, externalRef and positive amount are required");
        }

        AccountInfo acct = auth.requireActiveAccount(conn, ctx.runId(), beneficiaryAccountId, ctx.correlationId(), "beneficiaryAccountId");
        var grantDecision = auth.requireGrant(conn, ctx, RailsAuthorization.ACTION_ACCEPT_INCOMING, RailsAuthorization.PURPOSE_PAYMENT_OPS,
                "ACCOUNT", acct.id(), acct.branchId(), acct.book(), amountPiastres);

        Optional<SettlementAttemptView> existing = findByExternalRef(conn, ctx.runId(), adapter, externalRef);
        if (existing.isPresent()) {
            SettlementAttemptView e = existing.get();
            if (e.direction() == RailDirection.INCOMING && e.accountId().equals(beneficiaryAccountId)
                    && e.peerCode().equals(peerCode) && e.amountPiastres() == amountPiastres
                    && e.rail().equals(rail.name())) {
                return e;
            }
            throw new RailsException(RailsErrorCode.CONFLICT, ctx.correlationId(), "externalRef",
                    "External reference already exists with different economic terms");
        }
        auth.reserveDailyCapIfPresent(conn, ctx, grantDecision,
                RailsAuthorization.ACTION_ACCEPT_INCOMING, RailsAuthorization.PURPOSE_PAYMENT_OPS, amountPiastres);

        PeriodRecord period = requireOpenPeriod(conn, ctx);
        LocalDate valueDate = valueDateOverride != null ? valueDateOverride : period.businessDate();

        String kind = instructionKindOverride != null ? instructionKindOverride : "EXTERNAL_PAYMENT";
        OwnerInfo owner = auth.requireActiveOwner(conn, ctx.runId(), acct.id(), ctx.asOf(), ctx.correlationId());
        UUID instructionId = UUID.nameUUIDFromBytes(("py02-in-inst:" + ctx.runId() + ":" + adapter + ":" + externalRef).getBytes(StandardCharsets.UTF_8));
        UUID revisionId = UUID.nameUUIDFromBytes(("py02-in-rev:" + ctx.runId() + ":" + adapter + ":" + externalRef).getBytes(StandardCharsets.UTF_8));
        String hash = RailsAuthorization.sha256Hex("py02-in|" + adapter + "|" + peerCode + "|" + externalRef + "|" + acct.id() + "|" + amountPiastres);

        RailsAuthorization.insertInstructionAndRevision(
                conn, ctx.runId(), instructionId, revisionId, kind, owner,
                "PY02:IN:" + externalRef, hash, "APPROVED", parentInstructionId,
                null, acct.id(), null, acct.branchId(), amountPiastres,
                ctx.policy(), "PY02 incoming provisional clearing from " + peerCode,
                ctx.asOf(), ctx.actorId(), ctx.correlationId());

        PostingRequest req = new PostingRequest(
                ctx.runId(),
                "j04:in-accept:" + adapter + ":" + externalRef,
                JournalKind.ORDINARY,
                "J04",
                period.id(),
                revisionId,
                null,
                valueDate,
                ctx.asOf(),
                "J04:IN_ACCEPT:" + peerCode + ":" + externalRef,
                "EGP",
                ctx.actorId(),
                ctx.correlationId(),
                List.of(
                        PostingLine.forGl("1110", acct.book(), acct.branchId(), Side.D, amountPiastres,
                                LineDetailRef.instruction(instructionId)),
                        PostingLine.forGl("2130", acct.book(), acct.branchId(), Side.C, amountPiastres,
                                LineDetailRef.instruction(instructionId))
                ));
        PostingResult accepted;
        try {
            accepted = LedgerService.post(conn, req);
        } catch (AccountingException ex) {
            throw CardService.mapAccountingException(ex, ctx.correlationId());
        }

        RailsAuthorization.transitionInstructionState(conn, ctx.runId(), instructionId,
                "APPROVED", "RECONCILIATION_PENDING", accepted.journalId(),
                "J04 incoming accepted provisionally (1110 -> 2130); customer spend blocked until final",
                ctx.asOf(), ctx.actorId(), ctx.correlationId());

        UUID attemptId = UUID.nameUUIDFromBytes(("py02-att:" + ctx.runId() + ":" + adapter + ":" + externalRef).getBytes(StandardCharsets.UTF_8));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO payments.settlement_attempt (
                    run, id, instruction, rail, direction, book, branch, account, amount, currency,
                    adapter, peer_code, external_ref, state, value_date, clearing_journal, actor, correlation
                ) VALUES (?, ?, ?, ?, 'INCOMING', ?, ?, ?, ?, 'EGP', ?, ?, ?, 'PENDING', ?, ?, ?, ?)
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, attemptId);
            ps.setObject(3, instructionId);
            ps.setString(4, rail.name());
            ps.setString(5, acct.book().name());
            ps.setObject(6, acct.branchId());
            ps.setObject(7, acct.id());
            ps.setLong(8, amountPiastres);
            ps.setString(9, adapter);
            ps.setString(10, peerCode);
            ps.setString(11, externalRef);
            ps.setDate(12, Date.valueOf(valueDate));
            ps.setObject(13, accepted.journalId());
            ps.setObject(14, ctx.actorId());
            ps.setObject(15, ctx.correlationId());
            ps.executeUpdate();
        }
        return requireAttempt(conn, ctx.runId(), attemptId, ctx.correlationId());
    }

    /**
     * Confirms final receipt of an incoming transfer (even late across a period close).
     * Posts J04 receipt (1100 -> 1110) and, after beneficiary match, releases funds to customer (2130 -> 2010)
     * in the CURRENT open period while preserving original value_date, settlement_date and actual posted instant.
     * Repeated confirmation is idempotent and releases customer funds exactly once.
     */
    public SettlementAttemptView confirmIncoming(
            Connection conn,
            RailsContext ctx,
            UUID attemptId,
            String peerRef,
            LocalDate settlementDate,
            String statementDigest) throws SQLException {
        if (peerRef == null || peerRef.isBlank() || settlementDate == null) {
            throw new RailsException(RailsErrorCode.INVALID_INPUT, ctx.correlationId(), "peerRef",
                    "peerRef and settlementDate are required");
        }
        SettlementAttemptView att = lockAttempt(conn, ctx.runId(), attemptId, ctx.correlationId());
        if (att.direction() != RailDirection.INCOMING) {
            throw new RailsException(RailsErrorCode.INVALID_STATE, ctx.correlationId(), "attemptId",
                    "Attempt is not INCOMING");
        }
        var grantDecision = auth.requireGrant(conn, ctx, RailsAuthorization.ACTION_SETTLE_PEER, RailsAuthorization.PURPOSE_PAYMENT_OPS,
                "ACCOUNT", att.accountId(), att.branchId(), att.book(), att.amountPiastres());

        if ("SETTLED".equals(att.state())) {
            if (peerRef.equals(att.peerRef()) && settlementDate.equals(att.settlementDate())) {
                return att;
            }
            throw new RailsException(RailsErrorCode.CONFLICT, ctx.correlationId(), "peerRef",
                    "Incoming attempt already settled with different peerRef or settlementDate");
        }
        if ("REJECTED".equals(att.state())) {
            throw new RailsException(RailsErrorCode.INVALID_STATE, ctx.correlationId(), "attemptId",
                    "Rejected incoming attempt cannot be confirmed");
        }
        auth.reserveDailyCapIfPresent(conn, ctx, grantDecision,
                RailsAuthorization.ACTION_SETTLE_PEER, RailsAuthorization.PURPOSE_PAYMENT_OPS, att.amountPiastres());

        // Verify beneficiary account is still active and matches book before releasing 2130 -> 2010.
        AccountInfo beneficiary = auth.requireActiveAccount(conn, ctx.runId(), att.accountId(), ctx.correlationId(), "accountId");
        if (beneficiary.book() != att.book()) {
            throw new RailsException(RailsErrorCode.BOOK_MISMATCH, ctx.correlationId(), "book",
                    "Beneficiary book mismatch");
        }

        PeriodRecord period = requireOpenPeriod(conn, ctx);
        String evDigest = (statementDigest != null && statementDigest.matches("^[a-f0-9]{64}$"))
                ? statementDigest
                : RailsAuthorization.sha256Hex("j04:in-receipt|" + att.adapter() + "|" + att.externalRef() + "|" + peerRef);
        UUID evidenceId = LedgerService.createEvidence(conn, ctx.runId(), "SETTLEMENT_STATEMENT",
                att.adapter() + ":" + peerRef, 1, evDigest, att.peerCode(), ctx.actorId(), ctx.correlationId());

        // Step 1: Receipt of final central funds (1100 -> 1110), preserving original value_date.
        PostingRequest receiptReq = new PostingRequest(
                ctx.runId(),
                "j04:in-receipt:" + att.adapter() + ":" + att.externalRef(),
                JournalKind.ORDINARY,
                "J04",
                period.id(),
                null,
                null,
                att.valueDate(),
                ctx.asOf(),
                "J04:IN_RECEIPT:" + att.peerCode() + ":" + peerRef,
                "EGP",
                ctx.actorId(),
                ctx.correlationId(),
                List.of(
                        PostingLine.forGl("1100", att.book(), att.branchId(), Side.D, att.amountPiastres(),
                                LineDetailRef.evidence(evidenceId)),
                        PostingLine.forGl("1110", att.book(), att.branchId(), Side.C, att.amountPiastres(),
                                LineDetailRef.instruction(att.instructionId()))
                ));
        PostingResult receiptPosted;
        try {
            receiptPosted = LedgerService.post(conn, receiptReq);
        } catch (AccountingException ex) {
            throw CardService.mapAccountingException(ex, ctx.correlationId());
        }

        // Step 2: Release matched beneficiary funds (2130 -> 2010), preserving original value_date.
        PostingRequest releaseReq = new PostingRequest(
                ctx.runId(),
                "j04:in-release:" + att.adapter() + ":" + att.externalRef(),
                JournalKind.ORDINARY,
                "J04",
                period.id(),
                null,
                null,
                att.valueDate(),
                ctx.asOf(),
                "J04:IN_RELEASE:" + att.peerCode() + ":" + peerRef,
                "EGP",
                ctx.actorId(),
                ctx.correlationId(),
                List.of(
                        PostingLine.forGl("2130", att.book(), att.branchId(), Side.D, att.amountPiastres(),
                                LineDetailRef.instruction(att.instructionId())),
                        PostingLine.forAccount("2010", att.book(), att.branchId(), beneficiary.id(), Side.C, att.amountPiastres())
                ));
        PostingResult releasePosted;
        try {
            releasePosted = LedgerService.post(conn, releaseReq);
        } catch (AccountingException ex) {
            throw CardService.mapAccountingException(ex, ctx.correlationId());
        }

        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE payments.settlement_attempt
                SET state = 'SETTLED', settlement_date = ?, peer_ref = ?, confirmed = ?,
                    settlement_journal = ?, release_journal = ?, version = version + 1,
                    updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setDate(1, Date.valueOf(settlementDate));
            ps.setString(2, peerRef);
            ps.setTimestamp(3, Timestamp.from(ctx.asOf()));
            ps.setObject(4, receiptPosted.journalId());
            ps.setObject(5, releasePosted.journalId());
            ps.setObject(6, ctx.actorId());
            ps.setObject(7, ctx.correlationId());
            ps.setObject(8, ctx.runId());
            ps.setObject(9, attemptId);
            ps.executeUpdate();
        }
        String curInstState = RailsAuthorization.loadInstructionState(conn, ctx.runId(), att.instructionId());
        if (!RailsAuthorization.isTerminalInstructionState(curInstState)) {
            RailsAuthorization.transitionInstructionState(conn, ctx.runId(), att.instructionId(),
                    curInstState, "SETTLED", null,
                    "J04 incoming final confirmation and release " + peerRef,
                    ctx.asOf(), ctx.actorId(), ctx.correlationId());
        }
        return requireAttempt(conn, ctx.runId(), attemptId, ctx.correlationId());
    }

    /**
     * Definitive pre-final rejection of an incoming clearing item (J04: 2130 -> 1110).
     * Returns both 1110 and 2130 clearing balances to zero without touching customer 2010.
     */
    public SettlementAttemptView rejectIncomingPreFinal(
            Connection conn,
            RailsContext ctx,
            UUID attemptId,
            String rejectionReason) throws SQLException {
        if (rejectionReason == null || rejectionReason.isBlank()) {
            throw new RailsException(RailsErrorCode.INVALID_INPUT, ctx.correlationId(), "rejectionReason",
                    "rejectionReason is required");
        }
        SettlementAttemptView att = lockAttempt(conn, ctx.runId(), attemptId, ctx.correlationId());
        if (att.direction() != RailDirection.INCOMING) {
            throw new RailsException(RailsErrorCode.INVALID_STATE, ctx.correlationId(), "attemptId",
                    "Only INCOMING pending attempts can be rejected pre-finality");
        }
        auth.requireGrant(conn, ctx, RailsAuthorization.ACTION_REJECT_INCOMING, RailsAuthorization.PURPOSE_PAYMENT_OPS,
                "ACCOUNT", att.accountId(), att.branchId(), att.book(), att.amountPiastres());

        if ("REJECTED".equals(att.state())) {
            return att;
        }
        if ("SETTLED".equals(att.state())) {
            throw new RailsException(RailsErrorCode.INVALID_STATE, ctx.correlationId(), "attemptId",
                    "Settled incoming payment cannot be rejected pre-final; initiate a RETURN payment instead");
        }

        PeriodRecord period = requireOpenPeriod(conn, ctx);
        PostingRequest req = new PostingRequest(
                ctx.runId(),
                "j04:in-reject:" + att.adapter() + ":" + att.externalRef(),
                JournalKind.REVERSAL,
                "J04",
                period.id(),
                null,
                att.clearingJournalId(),
                att.valueDate(),
                ctx.asOf(),
                "J04:IN_REJECT:" + att.peerCode() + ":" + att.externalRef(),
                "EGP",
                ctx.actorId(),
                ctx.correlationId(),
                List.of(
                        PostingLine.forGl("2130", att.book(), att.branchId(), Side.D, att.amountPiastres(),
                                LineDetailRef.instruction(att.instructionId())),
                        PostingLine.forGl("1110", att.book(), att.branchId(), Side.C, att.amountPiastres(),
                                LineDetailRef.instruction(att.instructionId()))
                ));
        PostingResult rejPosted;
        try {
            rejPosted = LedgerService.post(conn, req);
        } catch (AccountingException ex) {
            throw CardService.mapAccountingException(ex, ctx.correlationId());
        }

        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE payments.settlement_attempt
                SET state = 'REJECTED', rejection_journal = ?, version = version + 1,
                    updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setObject(1, rejPosted.journalId());
            ps.setObject(2, ctx.actorId());
            ps.setObject(3, ctx.correlationId());
            ps.setObject(4, ctx.runId());
            ps.setObject(5, attemptId);
            ps.executeUpdate();
        }
        String curInstState = RailsAuthorization.loadInstructionState(conn, ctx.runId(), att.instructionId());
        if (!RailsAuthorization.isTerminalInstructionState(curInstState)) {
            RailsAuthorization.transitionInstructionState(conn, ctx.runId(), att.instructionId(),
                    curInstState, "FAILED", null,
                    "J04 pre-final incoming rejection: " + rejectionReason,
                    ctx.asOf(), ctx.actorId(), ctx.correlationId());
        }
        return requireAttempt(conn, ctx.runId(), attemptId, ctx.correlationId());
    }

    /**
     * Initiates a settled return as a NEW opposite payment linked to the original SETTLED parent instruction.
     * Per CHART.md J04: "A settled return starts a new opposite payment."
     */
    public SettlementAttemptView initiateSettledReturn(
            Connection conn,
            RailsContext ctx,
            UUID originalAttemptId,
            String returnExternalRef,
            long returnPiastres) throws SQLException {
        if (returnExternalRef == null || returnExternalRef.isBlank() || returnPiastres <= 0) {
            throw new RailsException(RailsErrorCode.INVALID_INPUT, ctx.correlationId(), "returnExternalRef",
                    "returnExternalRef and positive returnPiastres are required");
        }
        SettlementAttemptView orig = lockAttempt(conn, ctx.runId(), originalAttemptId, ctx.correlationId());
        if (!"SETTLED".equals(orig.state())) {
            throw new RailsException(RailsErrorCode.INVALID_STATE, ctx.correlationId(), "originalAttemptId",
                    "Only SETTLED external payments can originate a RETURN payment");
        }
        // Check idempotent replay before checking remaining cumulative return headroom.
        Optional<SettlementAttemptView> existingReturn = findByExternalRef(conn, ctx.runId(), orig.adapter(), returnExternalRef);
        if (existingReturn.isPresent()) {
            SettlementAttemptView er = existingReturn.get();
            if (er.amountPiastres() == returnPiastres && er.peerCode().equals(orig.peerCode())) {
                return er;
            }
            throw new RailsException(RailsErrorCode.CONFLICT, ctx.correlationId(), "returnExternalRef",
                    "Return external reference already exists with different terms");
        }
        long priorReturned = sumActiveReturnsForParent(conn, ctx.runId(), orig.instructionId());
        if (returnPiastres > orig.amountPiastres() - priorReturned) {
            throw new RailsException(RailsErrorCode.REFUND_EXCEEDS_CAPTURED, ctx.correlationId(), "amount",
                    "Cumulative returns (" + (priorReturned + returnPiastres) + ") exceed original settled amount " + orig.amountPiastres());
        }

        PaymentRail rail = PaymentRail.valueOf(orig.rail());
        if (orig.direction() == RailDirection.INCOMING) {
            // Returning an incoming settled payment starts a new OUTGOING RETURN payment.
            return submitOutgoing(conn, ctx, orig.accountId(), rail, orig.adapter(),
                    orig.peerCode(), returnExternalRef, returnPiastres, orig.instructionId(), "RETURN");
        } else {
            // Receiving a return for a settled outgoing payment starts a new INCOMING RETURN payment.
            return acceptIncoming(conn, ctx, orig.accountId(), rail, orig.adapter(),
                    orig.peerCode(), returnExternalRef, returnPiastres, null, orig.instructionId(), "RETURN");
        }
    }

    private long sumActiveReturnsForParent(Connection conn, UUID runId, UUID parentInstructionId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COALESCE(SUM(r.total), 0)
                FROM payments.instruction i
                JOIN payments.instruction_revision r
                  ON r.run = i.run AND r.instruction = i.id AND r.revision = i.current_revision
                WHERE i.run = ? AND i.parent = ? AND i.kind = 'RETURN'
                  AND i.state NOT IN ('REJECTED', 'CANCELLED', 'FAILED')
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, parentInstructionId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    /**
     * Ingests an external synthetic peer statement into payments.peer_item, strictly matches against
     * SETTLED payments.settlement_attempt (verifying peer_ref, cutoff_date, and 1-to-1 matching),
     * rejects tampered re-ingestion (KEY_REUSED), preserves unmatched peer lines, flags bank-side
     * settled items missing from the peer statement, and reconciles per-peer clearing balances.
     */
    public PeerReconciliationReport ingestPeerStatementAndReconcile(
            Connection conn,
            RailsContext ctx,
            String adapter,
            String peerCode,
            String statementRef,
            Book book,
            LocalDate cutoffDate,
            String statementDigest,
            List<PeerStatementLineInput> lines) throws SQLException {
        RailsAuthorization.requireSimulatedAdapter(adapter, ctx.correlationId());
        Objects.requireNonNull(book, "book");
        Objects.requireNonNull(cutoffDate, "cutoffDate");
        Objects.requireNonNull(lines, "lines");
        if (peerCode == null || peerCode.isBlank() || statementRef == null || statementRef.isBlank()
                || statementDigest == null || !statementDigest.matches("^[a-f0-9]{64}$")) {
            throw new RailsException(RailsErrorCode.INVALID_INPUT, ctx.correlationId(), "statementRef",
                    "peerCode, statementRef and 64-hex statementDigest are required");
        }
        auth.requireGrant(conn, ctx, RailsAuthorization.ACTION_RECONCILE_PEER, RailsAuthorization.PURPOSE_PAYMENT_OPS,
                "RUN", ctx.runId(), null, book, null);

        int matched = 0;
        long peerOutTotal = 0L;
        long peerInTotal = 0L;
        List<String> unmatchedRefs = new ArrayList<>();
        java.util.Set<UUID> matchedInThisRun = new java.util.HashSet<>();

        for (PeerStatementLineInput line : lines) {
            if (!"EGP".equals(line.currency())) {
                throw new RailsException(RailsErrorCode.INVALID_CURRENCY, ctx.correlationId(), "currency",
                        "Only EGP peer statement lines are supported");
            }
            if (line.book() != book) {
                throw new RailsException(RailsErrorCode.BOOK_MISMATCH, ctx.correlationId(), "book",
                        "Peer statement line book must match reconciliation book");
            }
            if (line.direction() == RailDirection.OUTGOING) {
                peerOutTotal += line.amountPiastres();
            } else {
                peerInTotal += line.amountPiastres();
            }

            // Check if (run, adapter, statementRef, seq) was already ingested; reject tampered re-ingestion!
            Optional<ExistingPeerItem> existingItem = findPeerItem(conn, ctx.runId(), adapter, statementRef, line.seq());
            if (existingItem.isPresent()) {
                ExistingPeerItem ex = existingItem.get();
                if (!ex.peerCode().equals(peerCode)
                        || !ex.cutoffDate().equals(cutoffDate)
                        || !ex.externalRef().equals(line.externalRef())
                        || !ex.peerRef().equals(line.peerRef())
                        || ex.book() != line.book()
                        || !ex.currency().equals(line.currency())
                        || ex.amountPiastres() != line.amountPiastres()
                        || ex.direction() != line.direction()
                        || !ex.statementDigest().equals(statementDigest)) {
                    throw new RailsException(RailsErrorCode.KEY_REUSED, ctx.correlationId(), "statementRef",
                            "Peer statement line (" + statementRef + ", seq=" + line.seq()
                                    + ") already ingested with different immutable fields");
                }
                UUID matchedId = ex.matchedAttemptId();
                if (matchedId == null) {
                    matchedId = findMatchableAttemptId(conn, ctx.runId(), adapter, peerCode, cutoffDate, line, matchedInThisRun);
                    if (matchedId != null) {
                        try (PreparedStatement ps = conn.prepareStatement("""
                                UPDATE payments.peer_item
                                SET matched = ?, version = version + 1, updated_at = now(), actor = ?, correlation = ?
                                WHERE run = ? AND id = ?
                                """)) {
                            ps.setObject(1, matchedId);
                            ps.setObject(2, ctx.actorId());
                            ps.setObject(3, ctx.correlationId());
                            ps.setObject(4, ctx.runId());
                            ps.setObject(5, ex.id());
                            ps.executeUpdate();
                        }
                    }
                }
                if (matchedId != null) {
                    matched++;
                    matchedInThisRun.add(matchedId);
                } else {
                    unmatchedRefs.add(line.externalRef());
                }
                continue;
            }

            UUID matchedAttemptId = findMatchableAttemptId(conn, ctx.runId(), adapter, peerCode, cutoffDate, line, matchedInThisRun);
            UUID itemId = UUID.nameUUIDFromBytes(("peer-item:" + ctx.runId() + ":" + adapter + ":" + statementRef + ":" + line.seq())
                    .getBytes(StandardCharsets.UTF_8));
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO payments.peer_item (
                        run, id, adapter, peer_code, statement_ref, cutoff_date, seq,
                        external_ref, peer_ref, book, currency, amount, direction,
                        matched, statement_digest, actor, correlation
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """)) {
                ps.setObject(1, ctx.runId());
                ps.setObject(2, itemId);
                ps.setString(3, adapter);
                ps.setString(4, peerCode);
                ps.setString(5, statementRef);
                ps.setDate(6, Date.valueOf(cutoffDate));
                ps.setInt(7, line.seq());
                ps.setString(8, line.externalRef());
                ps.setString(9, line.peerRef());
                ps.setString(10, line.book().name());
                ps.setString(11, line.currency());
                ps.setLong(12, line.amountPiastres());
                ps.setString(13, line.direction().name());
                ps.setObject(14, matchedAttemptId);
                ps.setString(15, statementDigest);
                ps.setObject(16, ctx.actorId());
                ps.setObject(17, ctx.correlationId());
                ps.executeUpdate();
            }

            if (matchedAttemptId != null) {
                matched++;
                matchedInThisRun.add(matchedAttemptId);
            } else {
                unmatchedRefs.add(line.externalRef());
            }
        }

        // Compute true per-peer settled totals & bank-side settled items missing from the peer statement up to cutoffDate.
        long bankSettledOut = 0L;
        long bankSettledIn = 0L;
        List<String> missingFromPeerRefs = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT sa.id, sa.external_ref, sa.direction, sa.amount,
                       EXISTS (
                           SELECT 1 FROM payments.peer_item pi
                           WHERE pi.run = sa.run AND pi.matched = sa.id
                       ) AS has_peer_match
                FROM payments.settlement_attempt sa
                WHERE sa.run = ? AND sa.adapter = ? AND sa.peer_code = ? AND sa.book = ?
                  AND sa.currency = 'EGP' AND sa.state = 'SETTLED' AND sa.settlement_date <= ?
                ORDER BY sa.external_ref ASC
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setString(2, adapter);
            ps.setString(3, peerCode);
            ps.setString(4, book.name());
            ps.setDate(5, Date.valueOf(cutoffDate));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long amt = rs.getLong("amount");
                    if ("OUTGOING".equals(rs.getString("direction"))) {
                        bankSettledOut += amt;
                    } else {
                        bankSettledIn += amt;
                    }
                    if (!rs.getBoolean("has_peer_match")) {
                        missingFromPeerRefs.add(rs.getString("external_ref"));
                    }
                }
            }
        }

        // Compute per-peer open clearing balances strictly scoped to this peer's settlement_attempt instructions.
        long peerGl1110 = peerScopedGlBalance(conn, ctx.runId(), adapter, peerCode, book, "1110", Side.D, cutoffDate);
        long peerGl2100 = peerScopedGlBalance(conn, ctx.runId(), adapter, peerCode, book, "2100", Side.C, cutoffDate);
        long peerGl2130 = peerScopedGlBalance(conn, ctx.runId(), adapter, peerCode, book, "2130", Side.C, cutoffDate);
        long bookGl1100 = glBalance(conn, ctx.runId(), book, "1100", Side.D, cutoffDate);
        long bookGl2110 = glBalance(conn, ctx.runId(), book, "2110", Side.C, cutoffDate);

        return new PeerReconciliationReport(
                adapter, peerCode, statementRef, cutoffDate, statementDigest,
                lines.size(), matched, unmatchedRefs.size(),
                List.copyOf(unmatchedRefs), List.copyOf(missingFromPeerRefs),
                bankSettledOut, bankSettledIn, peerOutTotal, peerInTotal,
                peerGl1110, peerGl2100, peerGl2130, bookGl1100, bookGl2110);
    }

    private UUID findMatchableAttemptId(
            Connection conn, UUID runId, String adapter, String peerCode, LocalDate cutoffDate,
            PeerStatementLineInput line, java.util.Set<UUID> alreadyMatchedInCall) throws SQLException {
        Optional<SettlementAttemptView> candidate = findByExternalRef(conn, runId, adapter, line.externalRef());
        if (candidate.isEmpty()) {
            return null;
        }
        SettlementAttemptView c = candidate.get();
        if (!"SETTLED".equals(c.state())
                || !c.peerCode().equals(peerCode)
                || c.peerRef() == null || !c.peerRef().equals(line.peerRef())
                || c.settlementDate() == null || c.settlementDate().isAfter(cutoffDate)
                || c.book() != line.book()
                || !c.currency().equals(line.currency())
                || c.amountPiastres() != line.amountPiastres()
                || c.direction() != line.direction()
                || alreadyMatchedInCall.contains(c.id())) {
            return null;
        }
        // Ensure 1-to-1 matching: reject if already matched by another peer_item row.
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT 1 FROM payments.peer_item WHERE run = ? AND matched = ? LIMIT 1
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, c.id());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return null;
                }
            }
        }
        return c.id();
    }

    private record ExistingPeerItem(
            UUID id, String peerCode, LocalDate cutoffDate, String externalRef, String peerRef,
            Book book, String currency, long amountPiastres, RailDirection direction,
            UUID matchedAttemptId, String statementDigest) {}

    private Optional<ExistingPeerItem> findPeerItem(
            Connection conn, UUID runId, String adapter, String statementRef, int seq) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, peer_code, cutoff_date, external_ref, peer_ref, book, currency,
                       amount, direction, matched, statement_digest
                FROM payments.peer_item
                WHERE run = ? AND adapter = ? AND statement_ref = ? AND seq = ?
                """)) {
            ps.setObject(1, runId);
            ps.setString(2, adapter);
            ps.setString(3, statementRef);
            ps.setInt(4, seq);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(new ExistingPeerItem(
                        rs.getObject("id", UUID.class),
                        rs.getString("peer_code"),
                        rs.getDate("cutoff_date").toLocalDate(),
                        rs.getString("external_ref"),
                        rs.getString("peer_ref"),
                        Book.valueOf(rs.getString("book")),
                        rs.getString("currency"),
                        rs.getLong("amount"),
                        RailDirection.valueOf(rs.getString("direction")),
                        rs.getObject("matched", UUID.class),
                        rs.getString("statement_digest")));
            }
        }
    }

    private static long peerScopedGlBalance(
            Connection conn, UUID runId, String adapter, String peerCode, Book book,
            String glCode, Side normalSide, LocalDate upToBusinessDate) throws SQLException {
        String sql = """
                SELECT COALESCE(SUM(CASE WHEN l.side = ? THEN l.amount ELSE -l.amount END), 0)
                FROM ledger.line l
                JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
                JOIN ledger.journal j ON j.run = l.run AND j.id = l.journal
                JOIN ledger.period p ON p.run = j.run AND p.id = j.period
                JOIN ledger.line_detail d ON d.run = l.run AND d.journal = l.journal AND d.seq = l.seq AND d.instruction IS NOT NULL
                JOIN payments.settlement_attempt sa ON sa.run = d.run AND sa.instruction = d.instruction
                WHERE l.run = ? AND l.book = ? AND g.code = ?
                  AND sa.adapter = ? AND sa.peer_code = ?
                  AND (?::date IS NULL OR p.business_date <= ?::date)
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, normalSide.name());
            ps.setObject(2, runId);
            ps.setString(3, book.name());
            ps.setString(4, glCode);
            ps.setString(5, adapter);
            ps.setString(6, peerCode);
            if (upToBusinessDate == null) {
                ps.setNull(7, java.sql.Types.DATE);
                ps.setNull(8, java.sql.Types.DATE);
            } else {
                Date d = Date.valueOf(upToBusinessDate);
                ps.setDate(7, d);
                ps.setDate(8, d);
            }
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    public static long glBalance(Connection conn, UUID runId, Book book, String glCode, Side normalSide, LocalDate upToBusinessDate)
            throws SQLException {
        String sql = """
                SELECT COALESCE(SUM(CASE WHEN l.side = ? THEN l.amount ELSE -l.amount END), 0)
                FROM ledger.line l
                JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
                JOIN ledger.journal j ON j.run = l.run AND j.id = l.journal
                JOIN ledger.period p ON p.run = j.run AND p.id = j.period
                WHERE l.run = ? AND l.book = ? AND g.code = ?
                  AND (?::date IS NULL OR p.business_date <= ?::date)
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, normalSide.name());
            ps.setObject(2, runId);
            ps.setString(3, book.name());
            ps.setString(4, glCode);
            if (upToBusinessDate == null) {
                ps.setNull(5, java.sql.Types.DATE);
                ps.setNull(6, java.sql.Types.DATE);
            } else {
                Date d = Date.valueOf(upToBusinessDate);
                ps.setDate(5, d);
                ps.setDate(6, d);
            }
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    public Optional<SettlementAttemptView> findByExternalRef(Connection conn, UUID runId, String adapter, String externalRef)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, run, instruction, rail, direction, book, branch, account, amount, currency,
                       adapter, peer_code, external_ref, state, value_date, settlement_date, peer_ref,
                       confirmed, clearing_journal, settlement_journal, release_journal, rejection_journal, version
                FROM payments.settlement_attempt
                WHERE run = ? AND adapter = ? AND external_ref = ?
                """)) {
            ps.setObject(1, runId);
            ps.setString(2, adapter);
            ps.setString(3, externalRef);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapAttempt(rs)) : Optional.empty();
            }
        }
    }

    private Optional<LocalTime> findCutoffTime(Connection conn, UUID runId, PaymentRail rail) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT cutoff_time FROM payments.rail_cutoff WHERE run = ? AND rail = ? AND active = true
                """)) {
            ps.setObject(1, runId);
            ps.setString(2, rail.name());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(rs.getTime(1).toLocalTime()) : Optional.empty();
            }
        }
    }

    private PeriodRecord requireOpenPeriod(Connection conn, RailsContext ctx) {
        return PeriodService.getOpenPeriod(conn, ctx.runId())
                .orElseThrow(() -> new RailsException(RailsErrorCode.PERIOD_NOT_OPEN, ctx.correlationId(),
                        "period", "No OPEN ledger period in run"));
    }

    private SettlementAttemptView requireAttempt(Connection conn, UUID runId, UUID id, UUID correlationId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, run, instruction, rail, direction, book, branch, account, amount, currency,
                       adapter, peer_code, external_ref, state, value_date, settlement_date, peer_ref,
                       confirmed, clearing_journal, settlement_journal, release_journal, rejection_journal, version
                FROM payments.settlement_attempt WHERE run = ? AND id = ?
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new RailsException(RailsErrorCode.NOT_FOUND, correlationId, "attemptId",
                            "Settlement attempt not found");
                }
                return mapAttempt(rs);
            }
        }
    }

    private SettlementAttemptView lockAttempt(Connection conn, UUID runId, UUID id, UUID correlationId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, run, instruction, rail, direction, book, branch, account, amount, currency,
                       adapter, peer_code, external_ref, state, value_date, settlement_date, peer_ref,
                       confirmed, clearing_journal, settlement_journal, release_journal, rejection_journal, version
                FROM payments.settlement_attempt WHERE run = ? AND id = ? FOR UPDATE
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new RailsException(RailsErrorCode.NOT_FOUND, correlationId, "attemptId",
                            "Settlement attempt not found");
                }
                return mapAttempt(rs);
            }
        }
    }

    private static SettlementAttemptView mapAttempt(ResultSet rs) throws SQLException {
        Date settlementDate = rs.getDate("settlement_date");
        Timestamp confirmed = rs.getTimestamp("confirmed");
        return new SettlementAttemptView(
                rs.getObject("id", UUID.class),
                rs.getObject("run", UUID.class),
                rs.getObject("instruction", UUID.class),
                rs.getString("rail"),
                RailDirection.valueOf(rs.getString("direction")),
                Book.valueOf(rs.getString("book")),
                rs.getObject("branch", UUID.class),
                rs.getObject("account", UUID.class),
                rs.getLong("amount"),
                rs.getString("currency"),
                rs.getString("adapter"),
                rs.getString("peer_code"),
                rs.getString("external_ref"),
                rs.getString("state"),
                rs.getDate("value_date").toLocalDate(),
                settlementDate == null ? null : settlementDate.toLocalDate(),
                rs.getString("peer_ref"),
                confirmed == null ? null : confirmed.toInstant(),
                rs.getObject("clearing_journal", UUID.class),
                rs.getObject("settlement_journal", UUID.class),
                rs.getObject("release_journal", UUID.class),
                rs.getObject("rejection_journal", UUID.class),
                rs.getLong("version"));
    }
}
