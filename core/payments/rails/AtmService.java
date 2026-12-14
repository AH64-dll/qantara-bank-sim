package bank.payments.rails;

import bank.access.AccessDenialCode;
import bank.access.AccessService;
import bank.access.ScopedPrincipal;
import bank.accounting.AccountPosition;
import bank.accounting.AccountingException;
import bank.accounting.Book;
import bank.accounting.HoldRecord;
import bank.accounting.HoldService;
import bank.accounting.JournalKind;
import bank.accounting.LedgerService;
import bank.accounting.LineDetailRef;
import bank.accounting.PeriodRecord;
import bank.accounting.PeriodService;
import bank.accounting.PositionService;
import bank.accounting.PostingLine;
import bank.accounting.PostingRequest;
import bank.accounting.PostingResult;
import bank.accounting.Side;
import bank.payments.rails.RailsAuthorization.AccountInfo;
import bank.payments.rails.RailsAuthorization.OwnerInfo;
import bank.payments.rails.RailsModels.AtmSessionView;
import bank.payments.rails.RailsModels.RailsContext;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * CS02 ATM service (Book B: CONV & ISL, posting rules J01 & J02).
 * Supports J01 custody loading (vault -> transit -> ATM), EG07 balance checks,
 * reserve/confirm dispense, and ambiguous dispense reconciliation via controls.case_record
 * and controls.case_event pending independent terminal evidence.
 */
public final class AtmService {

    public static final String PURPOSE_ATM_RECONCILIATION = "ATM_RECONCILIATION";

    private final RailsAuthorization auth;

    public AtmService(AccessService accessService) {
        this.auth = new RailsAuthorization(Objects.requireNonNull(accessService, "accessService"));
    }

    /**
     * Loads ATM cash via J01 custody transfer:
     * 1) Vault -> Transit (1040 D / 1010 C)
     * 2) Transit -> ATM (1030 D / 1040 C)
     * Updates vault and ATM cash_unit balances atomically.
     */
    public UUID loadAtmFromVault(
            Connection conn,
            RailsContext ctx,
            UUID vaultUnitId,
            UUID atmUnitId,
            String shipmentRef,
            long amountPiastres) throws SQLException {
        if (shipmentRef == null || shipmentRef.isBlank() || amountPiastres <= 0) {
            throw new RailsException(RailsErrorCode.INVALID_INPUT, ctx.correlationId(), "shipmentRef",
                    "shipmentRef and positive amount are required");
        }
        CashUnitRow vault = lockCashUnit(conn, ctx.runId(), vaultUnitId, ctx.correlationId());
        CashUnitRow atm = lockCashUnit(conn, ctx.runId(), atmUnitId, ctx.correlationId());
        if (!"VAULT".equals(vault.kind()) || !"ATM".equals(atm.kind())) {
            throw new RailsException(RailsErrorCode.INVALID_INPUT, ctx.correlationId(), "cashUnit",
                    "Vault-to-ATM load requires VAULT source and ATM target");
        }
        if (vault.book() != atm.book()) {
            throw new RailsException(RailsErrorCode.BOOK_MISMATCH, ctx.correlationId(), "book",
                    "Vault and ATM cash units must belong to the same book");
        }
        if (!"OPEN".equals(vault.state()) || !"OPEN".equals(atm.state())) {
            throw new RailsException(RailsErrorCode.INVALID_STATE, ctx.correlationId(), "cashUnit",
                    "Both vault and ATM cash units must be OPEN");
        }
        // Authorize BOTH source vault branch AND target ATM branch (prevents cross-branch vault bypass).
        var vaultGrant = auth.requireGrant(conn, ctx, RailsAuthorization.ACTION_LOAD_ATM, RailsAuthorization.PURPOSE_ATM_CASH,
                "BRANCH", vault.branchId(), vault.branchId(), vault.book(), amountPiastres);
        var atmGrant = vault.branchId().equals(atm.branchId())
                ? vaultGrant
                : auth.requireGrant(conn, ctx, RailsAuthorization.ACTION_LOAD_ATM, RailsAuthorization.PURPOSE_ATM_CASH,
                        "BRANCH", atm.branchId(), atm.branchId(), atm.book(), amountPiastres);

        if (vault.balance() < amountPiastres) {
            throw new RailsException(RailsErrorCode.INSUFFICIENT_ATM_CASH, ctx.correlationId(), "amount",
                    "Insufficient vault cash for ATM shipment");
        }

        PeriodRecord period = requireOpenPeriod(conn, ctx);
        String evDigest = RailsAuthorization.sha256Hex("j01:atm-load|" + ctx.runId() + "|" + shipmentRef + "|" + amountPiastres);
        UUID transitEv = LedgerService.createEvidence(conn, ctx.runId(), "CUSTODY_TRANSFER",
                "ATM:" + shipmentRef, 1, evDigest, "BRANCH_CUSTODY", ctx.actorId(), ctx.correlationId());

        PostingRequest shipReq = new PostingRequest(
                ctx.runId(),
                "j01:atm-ship:" + shipmentRef,
                JournalKind.ORDINARY,
                "J01",
                period.id(),
                null,
                null,
                period.businessDate(),
                ctx.asOf(),
                "J01:SHIP:" + shipmentRef,
                "EGP",
                ctx.actorId(),
                ctx.correlationId(),
                List.of(
                        PostingLine.forGl("1040", vault.book(), vault.branchId(), Side.D, amountPiastres,
                                LineDetailRef.evidence(transitEv)),
                        PostingLine.forCashUnit("1010", vault.book(), vault.branchId(), vault.id(), Side.C, amountPiastres)
                ));
        PostingResult shipPosted = LedgerService.post(conn, shipReq);

        PostingRequest recvReq = new PostingRequest(
                ctx.runId(),
                "j01:atm-receive:" + shipmentRef,
                JournalKind.ORDINARY,
                "J01",
                period.id(),
                null,
                null,
                period.businessDate(),
                ctx.asOf(),
                "J01:RECEIVE:" + shipmentRef,
                "EGP",
                ctx.actorId(),
                ctx.correlationId(),
                List.of(
                        PostingLine.forCashUnit("1030", atm.book(), atm.branchId(), atm.id(), Side.D, amountPiastres),
                        PostingLine.forGl("1040", atm.book(), atm.branchId(), Side.C, amountPiastres,
                                LineDetailRef.evidence(transitEv))
                ));
        PostingResult recvPosted = LedgerService.post(conn, recvReq);

        if (!shipPosted.idempotentReplay()) {
            auth.reserveDailyCapIfPresent(conn, ctx, vaultGrant,
                    RailsAuthorization.ACTION_LOAD_ATM, RailsAuthorization.PURPOSE_ATM_CASH, amountPiastres);
            updateCashUnitBalance(conn, ctx, vault.id(), vault.balance() - amountPiastres);
        }
        if (!recvPosted.idempotentReplay()) {
            if (!atmGrant.grantId().equals(vaultGrant.grantId())) {
                auth.reserveDailyCapIfPresent(conn, ctx, atmGrant,
                        RailsAuthorization.ACTION_LOAD_ATM, RailsAuthorization.PURPOSE_ATM_CASH, amountPiastres);
            }
            updateCashUnitBalance(conn, ctx, atm.id(), atm.balance() + amountPiastres);
        }
        return recvPosted.journalId();
    }

    /**
     * Checks customer balance through ATM subject to EG07 secrecy (closed accounts denied for ordinary access).
     */
    public AccountPosition checkBalance(Connection conn, RailsContext ctx, UUID accountId) throws SQLException {
        AccountInfo acct = auth.requireAccountById(conn, ctx.runId(), accountId, ctx.correlationId(), "accountId");
        auth.authorizeAccountRead(conn, ctx, acct);
        return PositionService.getPosition(conn, ctx.runId(), acct.id())
                .orElseThrow(() -> new RailsException(RailsErrorCode.NOT_FOUND, ctx.correlationId(),
                        "accountId", "Account position not found"));
    }

    /**
     * Reserves customer funds and verifies physical ATM cash availability prior to dispense.
     * Idempotent on (run, terminalRef).
     */
    public AtmSessionView reserveDispense(
            Connection conn,
            RailsContext ctx,
            UUID atmUnitId,
            UUID accountId,
            String terminalRef,
            long amountPiastres,
            Instant expiresAt) throws SQLException {
        if (terminalRef == null || terminalRef.isBlank() || amountPiastres <= 0 || expiresAt == null || !expiresAt.isAfter(ctx.asOf())) {
            throw new RailsException(RailsErrorCode.INVALID_INPUT, ctx.correlationId(), "terminalRef",
                    "terminalRef, positive amount and future expiresAt are required");
        }
        AccountInfo acct = auth.requireActiveAccount(conn, ctx.runId(), accountId, ctx.correlationId(), "accountId");
        CashUnitRow atm = lockCashUnit(conn, ctx.runId(), atmUnitId, ctx.correlationId());
        if (!"ATM".equals(atm.kind()) || !"OPEN".equals(atm.state())) {
            throw new RailsException(RailsErrorCode.INVALID_STATE, ctx.correlationId(), "atmUnitId",
                    "Cash unit must be an OPEN ATM");
        }
        if (atm.book() != acct.book()) {
            throw new RailsException(RailsErrorCode.BOOK_MISMATCH, ctx.correlationId(), "book",
                    "ATM cash unit book must match customer account book");
        }
        var grantDecision = auth.requireGrant(conn, ctx, RailsAuthorization.ACTION_RESERVE_ATM, RailsAuthorization.PURPOSE_ATM_CASH,
                "ACCOUNT", acct.id(), atm.branchId(), acct.book(), amountPiastres);

        Optional<AtmSessionView> existing = findSessionByTerminalRef(conn, ctx.runId(), terminalRef);
        if (existing.isPresent()) {
            AtmSessionView s = existing.get();
            if (s.cashUnitId().equals(atmUnitId) && s.accountId().equals(accountId) && s.amountPiastres() == amountPiastres) {
                return s;
            }
            throw new RailsException(RailsErrorCode.CONFLICT, ctx.correlationId(), "terminalRef",
                    "ATM terminalRef already exists with different terms");
        }
        auth.reserveDailyCapIfPresent(conn, ctx, grantDecision,
                RailsAuthorization.ACTION_RESERVE_ATM, RailsAuthorization.PURPOSE_ATM_CASH, amountPiastres);

        if (atm.balance() < amountPiastres) {
            throw new RailsException(RailsErrorCode.INSUFFICIENT_ATM_CASH, ctx.correlationId(), "amount",
                    "Insufficient physical ATM cassette cash");
        }

        OwnerInfo owner = auth.requireActiveOwner(conn, ctx.runId(), acct.id(), ctx.asOf(), ctx.correlationId());
        UUID instructionId = UUID.nameUUIDFromBytes(("atm-inst:" + ctx.runId() + ":" + terminalRef).getBytes(StandardCharsets.UTF_8));
        UUID revisionId = UUID.nameUUIDFromBytes(("atm-rev:" + ctx.runId() + ":" + terminalRef).getBytes(StandardCharsets.UTF_8));
        String hash = RailsAuthorization.sha256Hex("atm-reserve|" + atmUnitId + "|" + accountId + "|" + terminalRef + "|" + amountPiastres);

        RailsAuthorization.insertInstructionAndRevision(
                conn, ctx.runId(), instructionId, revisionId, "HOLD", owner,
                "CS02:" + terminalRef, hash, "APPROVED", null,
                acct.id(), null, atm.id(), atm.branchId(), amountPiastres,
                ctx.policy(), "CS02 ATM dispense reservation " + terminalRef,
                ctx.asOf(), ctx.actorId(), ctx.correlationId());

        HoldRecord hold;
        try {
            hold = HoldService.placeHold(conn, ctx.runId(), acct.id(), instructionId, amountPiastres, expiresAt,
                    ctx.actorId(), ctx.correlationId());
        } catch (AccountingException ex) {
            throw CardService.mapAccountingException(ex, ctx.correlationId());
        }

        UUID sessionId = UUID.nameUUIDFromBytes(("atm-session:" + ctx.runId() + ":" + terminalRef).getBytes(StandardCharsets.UTF_8));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO payments.atm_session (
                    run, id, cash_unit, branch, book, account, instruction, hold,
                    terminal_ref, amount, state, actor, correlation
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'RESERVED', ?, ?)
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, sessionId);
            ps.setObject(3, atm.id());
            ps.setObject(4, atm.branchId());
            ps.setString(5, atm.book().name());
            ps.setObject(6, acct.id());
            ps.setObject(7, instructionId);
            ps.setObject(8, hold.id());
            ps.setString(9, terminalRef);
            ps.setLong(10, amountPiastres);
            ps.setObject(11, ctx.actorId());
            ps.setObject(12, ctx.correlationId());
            ps.executeUpdate();
        }
        return requireSession(conn, ctx.runId(), sessionId, ctx.correlationId());
    }

    /**
     * Confirms ATM dispense via J02 (2010 -> 1030) and deducts ATM cassette cash atomically.
     * Idempotent when already DISPENSED.
     */
    public AtmSessionView confirmDispense(Connection conn, RailsContext ctx, UUID sessionId) throws SQLException {
        AtmSessionView session = lockSession(conn, ctx.runId(), sessionId, ctx.correlationId());
        var grantDecision = auth.requireGrant(conn, ctx, RailsAuthorization.ACTION_DISPENSE_ATM, RailsAuthorization.PURPOSE_ATM_CASH,
                "ACCOUNT", session.accountId(), session.branchId(), session.book(), session.amountPiastres());

        if ("DISPENSED".equals(session.state()) || "RESOLVED_DISPENSED".equals(session.state())) {
            return session;
        }
        if (!"RESERVED".equals(session.state())) {
            throw new RailsException(RailsErrorCode.INVALID_STATE, ctx.correlationId(), "sessionId",
                    "ATM session is in state " + session.state() + " and cannot confirm direct dispense");
        }
        auth.reserveDailyCapIfPresent(conn, ctx, grantDecision,
                RailsAuthorization.ACTION_DISPENSE_ATM, RailsAuthorization.PURPOSE_ATM_CASH, session.amountPiastres());

        CashUnitRow atm = lockCashUnit(conn, ctx.runId(), session.cashUnitId(), ctx.correlationId());
        if (atm.balance() < session.amountPiastres()) {
            throw new RailsException(RailsErrorCode.INSUFFICIENT_ATM_CASH, ctx.correlationId(), "amount",
                    "Insufficient physical ATM cassette cash at dispense confirmation");
        }

        PeriodRecord period = requireOpenPeriod(conn, ctx);
        PostingRequest req = new PostingRequest(
                ctx.runId(),
                "cs02:dispense:" + session.terminalRef(),
                JournalKind.ORDINARY,
                "J02",
                period.id(),
                null,
                null,
                period.businessDate(),
                ctx.asOf(),
                "CS02:DISPENSE:" + session.terminalRef(),
                "EGP",
                ctx.actorId(),
                ctx.correlationId(),
                List.of(
                        PostingLine.forAccount("2010", session.book(), session.branchId(), session.accountId(),
                                Side.D, session.amountPiastres()),
                        PostingLine.forCashUnit("1030", session.book(), session.branchId(), session.cashUnitId(),
                                Side.C, session.amountPiastres(), LineDetailRef.instruction(session.instructionId()))
                ));
        HoldRecord.CaptureResult cap;
        try {
            cap = HoldService.captureHold(conn, ctx.runId(), session.holdId(), session.amountPiastres(), true, req);
        } catch (AccountingException ex) {
            throw CardService.mapAccountingException(ex, ctx.correlationId());
        }

        if (!cap.posting().idempotentReplay()) {
            updateCashUnitBalance(conn, ctx, atm.id(), atm.balance() - session.amountPiastres());
        }

        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE payments.atm_session
                SET state = 'DISPENSED', dispense_journal = ?, version = version + 1,
                    updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setObject(1, cap.posting().journalId());
            ps.setObject(2, ctx.actorId());
            ps.setObject(3, ctx.correlationId());
            ps.setObject(4, ctx.runId());
            ps.setObject(5, sessionId);
            ps.executeUpdate();
        }
        String curInstState = RailsAuthorization.loadInstructionState(conn, ctx.runId(), session.instructionId());
        if (!RailsAuthorization.isTerminalInstructionState(curInstState)) {
            RailsAuthorization.transitionInstructionState(conn, ctx.runId(), session.instructionId(),
                    curInstState, "POSTED", cap.posting().journalId(),
                    "CS02 ATM dispense confirmed", ctx.asOf(), ctx.actorId(), ctx.correlationId());
        }
        return requireSession(conn, ctx.runId(), sessionId, ctx.correlationId());
    }

    /**
     * Marks a reserved ATM session as AMBIGUOUS_PENDING (e.g., terminal timeout before dispense confirmation),
     * keeping the hold active and creating a tracked controls.case_record + controls.case_event
     * pending independent terminal evidence.
     */
    public AtmSessionView markAmbiguousDispense(
            Connection conn,
            RailsContext ctx,
            UUID sessionId,
            UUID caseOwnerActorId,
            String reasonDigest) throws SQLException {
        Objects.requireNonNull(caseOwnerActorId, "caseOwnerActorId");
        AtmSessionView session = lockSession(conn, ctx.runId(), sessionId, ctx.correlationId());
        auth.requireGrant(conn, ctx, RailsAuthorization.ACTION_DISPENSE_ATM, RailsAuthorization.PURPOSE_ATM_CASH,
                "ACCOUNT", session.accountId(), session.branchId(), session.book(), session.amountPiastres());

        if ("AMBIGUOUS_PENDING".equals(session.state())) {
            return session;
        }
        if (!"RESERVED".equals(session.state())) {
            throw new RailsException(RailsErrorCode.INVALID_STATE, ctx.correlationId(), "sessionId",
                    "Only RESERVED ATM session can enter AMBIGUOUS_PENDING");
        }

        UUID caseId = UUID.nameUUIDFromBytes(("atm-case:" + ctx.runId() + ":" + session.terminalRef()).getBytes(StandardCharsets.UTF_8));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO controls.case_record
                    (run, id, category, subject_ref, owner, purpose, status, opened, due, correlation)
                VALUES (?, ?, 'ATM_AMBIGUOUS_DISPENSE', ?, ?, ?, 'OPEN', ?, ?, ?)
                ON CONFLICT (run, id) DO NOTHING
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, caseId);
            ps.setObject(3, session.instructionId());
            ps.setObject(4, caseOwnerActorId);
            ps.setString(5, PURPOSE_ATM_RECONCILIATION);
            ps.setTimestamp(6, Timestamp.from(ctx.asOf()));
            ps.setTimestamp(7, Timestamp.from(ctx.asOf().plusSeconds(86400)));
            ps.setObject(8, ctx.correlationId());
            ps.executeUpdate();
        }
        String evDigest = (reasonDigest != null && reasonDigest.matches("^[a-f0-9]{64}$"))
                ? reasonDigest
                : RailsAuthorization.sha256Hex("atm-ambiguous|" + session.terminalRef() + "|" + ctx.asOf());
        appendCaseEvent(conn, ctx, caseId, "AMBIGUOUS_DISPENSE_OPENED", evDigest, ctx.asOf().plusSeconds(86400));

        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE payments.atm_session
                SET state = 'AMBIGUOUS_PENDING', discrepancy_case = ?, version = version + 1,
                    updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setObject(1, caseId);
            ps.setObject(2, ctx.actorId());
            ps.setObject(3, ctx.correlationId());
            ps.setObject(4, ctx.runId());
            ps.setObject(5, sessionId);
            ps.executeUpdate();
        }
        String curInstState = RailsAuthorization.loadInstructionState(conn, ctx.runId(), session.instructionId());
        if ("APPROVED".equals(curInstState)) {
            RailsAuthorization.transitionInstructionState(conn, ctx.runId(), session.instructionId(),
                    curInstState, "RECONCILIATION_PENDING", null,
                    "CS02 ambiguous dispense pending independent terminal evidence",
                    ctx.asOf(), ctx.actorId(), ctx.correlationId());
        }
        return requireSession(conn, ctx.runId(), sessionId, ctx.correlationId());
    }

    /**
     * Resolves an AMBIGUOUS_PENDING ATM dispense using independent terminal evidence.
     * Requires a resolver person distinct from the original session initiator.
     */
    public AtmSessionView resolveAmbiguousDispense(
            Connection conn,
            RailsContext ctx,
            UUID sessionId,
            String terminalJournalRef,
            String terminalEvidenceDigest,
            boolean confirmedDispensed) throws SQLException {
        if (terminalJournalRef == null || terminalJournalRef.isBlank()
                || terminalEvidenceDigest == null || !terminalEvidenceDigest.matches("^[a-f0-9]{64}$")) {
            throw new RailsException(RailsErrorCode.INVALID_INPUT, ctx.correlationId(), "terminalEvidenceDigest",
                    "Independent terminalJournalRef and 64-hex SHA-256 terminalEvidenceDigest are required");
        }
        AtmSessionView session = lockSession(conn, ctx.runId(), sessionId, ctx.correlationId());
        var grantDecision = auth.requireGrant(conn, ctx, RailsAuthorization.ACTION_RESOLVE_ATM, RailsAuthorization.PURPOSE_ATM_CASH,
                "ACCOUNT", session.accountId(), session.branchId(), session.book(), session.amountPiastres());

        if ("RESOLVED_DISPENSED".equals(session.state()) || "RESOLVED_RELEASED".equals(session.state())) {
            boolean wasDispensed = "RESOLVED_DISPENSED".equals(session.state());
            if (wasDispensed == confirmedDispensed) {
                return session;
            }
            throw new RailsException(RailsErrorCode.CONFLICT, ctx.correlationId(), "sessionId",
                    "ATM session already resolved with opposite outcome");
        }
        if (!"AMBIGUOUS_PENDING".equals(session.state())) {
            throw new RailsException(RailsErrorCode.INVALID_STATE, ctx.correlationId(), "sessionId",
                    "ATM session is not in AMBIGUOUS_PENDING state");
        }

        ScopedPrincipal resolver = auth.requireActiveActor(conn, ctx, RailsAuthorization.ACTION_RESOLVE_ATM,
                RailsAuthorization.PURPOSE_ATM_CASH, "CASE", session.discrepancyCaseId());
        if (resolver.personId() == null) {
            throw new RailsException(RailsErrorCode.FORBIDDEN, ctx.correlationId(), "actor",
                    "Human resolver person required for independent ATM resolution");
        }
        // Verify resolver is distinct from the actor who opened/reserved the session, and audit denials.
        UUID sessionInitiatorPerson = findActorPerson(conn, ctx.runId(), loadSessionCreatorActor(conn, ctx.runId(), sessionId));
        if (sessionInitiatorPerson != null && sessionInitiatorPerson.equals(resolver.personId())) {
            auth.accessService().audit().recordDenial(conn, ctx.runId(), resolver.actorId(), resolver.personId(), null,
                    RailsAuthorization.ACTION_RESOLVE_ATM, "CASE", session.discrepancyCaseId(),
                    PURPOSE_ATM_RECONCILIATION, ctx.policy(), AccessDenialCode.SELF_APPROVAL,
                    ctx.asOf(), ctx.correlationId(), Map.of("reason", "atm_resolver_equals_initiator"));
            throw new RailsException(RailsErrorCode.SELF_APPROVAL, ctx.correlationId(), "resolver",
                    "ATM discrepancy resolver must be distinct from session initiator");
        }

        // Verify caller has authorized access to the discrepancy case (EG07).
        var caseDecision = auth.accessService().authorizeCaseAccess(conn, ctx.runId(), ctx.actorId(),
                session.discrepancyCaseId(), "RESOLVE_CASE", PURPOSE_ATM_RECONCILIATION,
                ctx.policy(), ctx.asOf(), ctx.correlationId());
        if (!caseDecision.allowed()) {
            throw new RailsException(RailsErrorCode.FORBIDDEN, ctx.correlationId(), "case",
                    "Not authorized to resolve ATM reconciliation case: " + caseDecision.denialCode());
        }

        UUID evidenceId = LedgerService.createEvidence(conn, ctx.runId(), "ATM_TERMINAL_JOURNAL",
                terminalJournalRef, 1, terminalEvidenceDigest, "ATM_INDEPENDENT_LOG",
                ctx.actorId(), ctx.correlationId());

        UUID dispenseJournalId = null;
        String nextSessionState;
        String nextInstState;
        if (confirmedDispensed) {
            auth.reserveDailyCapIfPresent(conn, ctx, grantDecision,
                    RailsAuthorization.ACTION_RESOLVE_ATM, RailsAuthorization.PURPOSE_ATM_CASH, session.amountPiastres());
            CashUnitRow atm = lockCashUnit(conn, ctx.runId(), session.cashUnitId(), ctx.correlationId());
            if (atm.balance() < session.amountPiastres()) {
                throw new RailsException(RailsErrorCode.INSUFFICIENT_ATM_CASH, ctx.correlationId(), "amount",
                        "Insufficient ATM cash balance");
            }
            PeriodRecord period = requireOpenPeriod(conn, ctx);
            PostingRequest req = new PostingRequest(
                    ctx.runId(),
                    "cs02:dispense:" + session.terminalRef(),
                    JournalKind.ORDINARY,
                    "J02",
                    period.id(),
                    null,
                    null,
                    period.businessDate(),
                    ctx.asOf(),
                    "CS02:RESOLVED_DISPENSE:" + session.terminalRef(),
                    "EGP",
                    ctx.actorId(),
                    ctx.correlationId(),
                    List.of(
                            PostingLine.forAccount("2010", session.book(), session.branchId(), session.accountId(),
                                    Side.D, session.amountPiastres()),
                            PostingLine.forCashUnit("1030", session.book(), session.branchId(), session.cashUnitId(),
                                    Side.C, session.amountPiastres(),
                                    LineDetailRef.instruction(session.instructionId()),
                                    LineDetailRef.evidence(evidenceId))
                    ));
            HoldRecord hold = HoldService.getHold(conn, ctx.runId(), session.holdId()).orElseThrow();
            PostingResult posted;
            try {
                if (hold.state() == bank.accounting.HoldState.ACTIVE && ctx.asOf().isBefore(hold.expires())) {
                    posted = HoldService.captureHold(conn, ctx.runId(), session.holdId(), session.amountPiastres(), true, req).posting();
                } else {
                    if (hold.state() == bank.accounting.HoldState.ACTIVE && !ctx.asOf().isBefore(hold.expires())) {
                        HoldService.expireHold(conn, ctx.runId(), session.holdId(), ctx.asOf(), ctx.actorId(), ctx.correlationId());
                    }
                    posted = LedgerService.post(conn, req);
                }
            } catch (AccountingException ex) {
                throw CardService.mapAccountingException(ex, ctx.correlationId());
            }
            if (!posted.idempotentReplay()) {
                updateCashUnitBalance(conn, ctx, atm.id(), atm.balance() - session.amountPiastres());
            }
            dispenseJournalId = posted.journalId();
            nextSessionState = "RESOLVED_DISPENSED";
            nextInstState = "SETTLED";
        } else {
            HoldRecord hold = HoldService.getHold(conn, ctx.runId(), session.holdId()).orElseThrow();
            try {
                if (hold.state() == bank.accounting.HoldState.ACTIVE) {
                    if (!ctx.asOf().isBefore(hold.expires())) {
                        HoldService.expireHold(conn, ctx.runId(), session.holdId(), ctx.asOf(), ctx.actorId(), ctx.correlationId());
                    } else {
                        HoldService.releaseHold(conn, ctx.runId(), session.holdId(), session.amountPiastres(),
                                ctx.actorId(), ctx.correlationId());
                    }
                }
            } catch (AccountingException ex) {
                throw CardService.mapAccountingException(ex, ctx.correlationId());
            }
            nextSessionState = "RESOLVED_RELEASED";
            nextInstState = "FAILED";
        }

        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE payments.atm_session
                SET state = ?, dispense_journal = ?, terminal_evidence = ?, resolver = ?,
                    version = version + 1, updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setString(1, nextSessionState);
            ps.setObject(2, dispenseJournalId);
            ps.setObject(3, evidenceId);
            ps.setObject(4, resolver.personId());
            ps.setObject(5, ctx.actorId());
            ps.setObject(6, ctx.correlationId());
            ps.setObject(7, ctx.runId());
            ps.setObject(8, sessionId);
            ps.executeUpdate();
        }

        String curInstState = RailsAuthorization.loadInstructionState(conn, ctx.runId(), session.instructionId());
        if (!RailsAuthorization.isTerminalInstructionState(curInstState)) {
            RailsAuthorization.transitionInstructionState(conn, ctx.runId(), session.instructionId(),
                    curInstState, nextInstState, dispenseJournalId,
                    "CS02 resolved via independent terminal evidence: " + nextSessionState,
                    ctx.asOf(), ctx.actorId(), ctx.correlationId());
        }

        appendCaseEvent(conn, ctx, session.discrepancyCaseId(),
                confirmedDispensed ? "TERMINAL_EVIDENCE_CONFIRMED_DISPENSED" : "TERMINAL_EVIDENCE_CONFIRMED_NOT_DISPENSED",
                terminalEvidenceDigest, null);
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE controls.case_record
                SET status = 'CLOSED', version = version + 1, updated_at = now()
                WHERE run = ? AND id = ?
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, session.discrepancyCaseId());
            ps.executeUpdate();
        }

        return requireSession(conn, ctx.runId(), sessionId, ctx.correlationId());
    }

    private void appendCaseEvent(
            Connection conn, RailsContext ctx, UUID caseId, String action, String digest, Instant due) throws SQLException {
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
            ps.setString(6, digest);
            ps.setTimestamp(7, due == null ? null : Timestamp.from(due));
            ps.setObject(8, ctx.actorId());
            ps.setObject(9, ctx.correlationId());
            ps.executeUpdate();
        }
    }

    private UUID loadSessionCreatorActor(Connection conn, UUID runId, UUID sessionId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT i.maker
                FROM payments.atm_session s
                JOIN payments.instruction i ON i.run = s.run AND i.id = s.instruction
                WHERE s.run = ? AND s.id = ?
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getObject(1, UUID.class) : null;
            }
        }
    }

    private UUID findActorPerson(Connection conn, UUID runId, UUID actorId) throws SQLException {
        if (actorId == null) {
            return null;
        }
        return auth.accessService().organization().resolveActorById(conn, runId, actorId, null)
                .map(ScopedPrincipal::personId).orElse(null);
    }

    private record CashUnitRow(UUID id, UUID branchId, String kind, Book book, String state, long balance) {}

    private CashUnitRow lockCashUnit(Connection conn, UUID runId, UUID unitId, UUID correlationId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, branch, kind, book, state, balance
                FROM payments.cash_unit
                WHERE run = ? AND id = ?
                FOR UPDATE
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, unitId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new RailsException(RailsErrorCode.NOT_FOUND, correlationId, "cashUnitId", "Cash unit not found");
                }
                return new CashUnitRow(
                        rs.getObject("id", UUID.class),
                        rs.getObject("branch", UUID.class),
                        rs.getString("kind"),
                        Book.valueOf(rs.getString("book")),
                        rs.getString("state"),
                        rs.getLong("balance"));
            }
        }
    }

    private void updateCashUnitBalance(Connection conn, RailsContext ctx, UUID unitId, long newBalance) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE payments.cash_unit
                SET balance = ?, version = version + 1, updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setLong(1, newBalance);
            ps.setObject(2, ctx.actorId());
            ps.setObject(3, ctx.correlationId());
            ps.setObject(4, ctx.runId());
            ps.setObject(5, unitId);
            ps.executeUpdate();
        }
    }

    private PeriodRecord requireOpenPeriod(Connection conn, RailsContext ctx) {
        return PeriodService.getOpenPeriod(conn, ctx.runId())
                .orElseThrow(() -> new RailsException(RailsErrorCode.PERIOD_NOT_OPEN, ctx.correlationId(),
                        "period", "No OPEN ledger period in run"));
    }

    private Optional<AtmSessionView> findSessionByTerminalRef(Connection conn, UUID runId, String terminalRef)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, run, cash_unit, branch, book, account, instruction, hold, terminal_ref,
                       amount, state, dispense_journal, discrepancy_case, terminal_evidence, resolver, version
                FROM payments.atm_session WHERE run = ? AND terminal_ref = ?
                """)) {
            ps.setObject(1, runId);
            ps.setString(2, terminalRef);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapSession(rs)) : Optional.empty();
            }
        }
    }

    private AtmSessionView requireSession(Connection conn, UUID runId, UUID id, UUID correlationId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, run, cash_unit, branch, book, account, instruction, hold, terminal_ref,
                       amount, state, dispense_journal, discrepancy_case, terminal_evidence, resolver, version
                FROM payments.atm_session WHERE run = ? AND id = ?
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new RailsException(RailsErrorCode.NOT_FOUND, correlationId, "sessionId", "ATM session not found");
                }
                return mapSession(rs);
            }
        }
    }

    private AtmSessionView lockSession(Connection conn, UUID runId, UUID id, UUID correlationId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, run, cash_unit, branch, book, account, instruction, hold, terminal_ref,
                       amount, state, dispense_journal, discrepancy_case, terminal_evidence, resolver, version
                FROM payments.atm_session WHERE run = ? AND id = ? FOR UPDATE
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new RailsException(RailsErrorCode.NOT_FOUND, correlationId, "sessionId", "ATM session not found");
                }
                return mapSession(rs);
            }
        }
    }

    private static AtmSessionView mapSession(ResultSet rs) throws SQLException {
        return new AtmSessionView(
                rs.getObject("id", UUID.class),
                rs.getObject("run", UUID.class),
                rs.getObject("cash_unit", UUID.class),
                rs.getObject("branch", UUID.class),
                Book.valueOf(rs.getString("book")),
                rs.getObject("account", UUID.class),
                rs.getObject("instruction", UUID.class),
                rs.getObject("hold", UUID.class),
                rs.getString("terminal_ref"),
                rs.getLong("amount"),
                rs.getString("state"),
                rs.getObject("dispense_journal", UUID.class),
                rs.getObject("discrepancy_case", UUID.class),
                rs.getObject("terminal_evidence", UUID.class),
                rs.getObject("resolver", UUID.class),
                rs.getLong("version"));
    }
}
