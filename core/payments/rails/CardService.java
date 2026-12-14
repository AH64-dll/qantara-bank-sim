package bank.payments.rails;

import bank.access.AccessService;
import bank.accounting.AccountingException;
import bank.accounting.Book;
import bank.accounting.HoldRecord;
import bank.accounting.HoldService;
import bank.accounting.JournalKind;
import bank.accounting.LedgerService;
import bank.accounting.LineDetailRef;
import bank.accounting.PeriodRecord;
import bank.accounting.PeriodService;
import bank.accounting.PostingLine;
import bank.accounting.PostingRequest;
import bank.accounting.PostingResult;
import bank.accounting.Side;
import bank.payments.rails.RailsAuthorization.AccountInfo;
import bank.payments.rails.RailsAuthorization.OwnerInfo;
import bank.payments.rails.RailsModels.CardAuthorizationView;
import bank.payments.rails.RailsModels.CardInstrument;
import bank.payments.rails.RailsModels.CardKind;
import bank.payments.rails.RailsModels.CardOperationResult;
import bank.payments.rails.RailsModels.CardStatus;
import bank.payments.rails.RailsModels.RailsContext;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * CD01 Virtual and physical debit card service (Book B: CONV & ISL, posting rule J05).
 * Enforces non-routable synthetic tokens (EG01), freeze-without-cancelling-prior-obligations,
 * hold expiry, duplicate capture/refund idempotency, and net-captured refund caps.
 */
public final class CardService {

    private static final String TOKEN_PATTERN = "^SIM-CARD-[A-Z0-9-]{8,48}$";
    private final RailsAuthorization auth;

    public CardService(AccessService accessService) {
        this.auth = new RailsAuthorization(Objects.requireNonNull(accessService, "accessService"));
    }

    public CardInstrument issueCard(
            Connection conn,
            RailsContext ctx,
            UUID accountId,
            CardKind kind,
            String syntheticToken,
            LocalDate expiry,
            long spendLimitPiastres) throws SQLException {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(expiry, "expiry");
        if (syntheticToken == null || !syntheticToken.matches(TOKEN_PATTERN)) {
            throw new RailsException(RailsErrorCode.INVALID_TOKEN, ctx.correlationId(), "syntheticToken",
                    "Card token must be non-routable synthetic format SIM-CARD-* (EG01)");
        }
        if (spendLimitPiastres < 0) {
            throw new RailsException(RailsErrorCode.INVALID_INPUT, ctx.correlationId(), "spendLimit",
                    "Card spend limit must be nonnegative");
        }
        AccountInfo acct = auth.requireActiveAccount(conn, ctx.runId(), accountId, ctx.correlationId(), "accountId");
        auth.requireGrant(conn, ctx, RailsAuthorization.ACTION_ISSUE_CARD, RailsAuthorization.PURPOSE_CARD_OPS,
                "ACCOUNT", acct.id(), acct.branchId(), acct.book(), spendLimitPiastres);

        Optional<CardInstrument> existing = findInstrumentByToken(conn, ctx.runId(), syntheticToken);
        if (existing.isPresent()) {
            CardInstrument c = existing.get();
            if (c.accountId().equals(accountId) && c.kind() == kind && c.expiry().equals(expiry)
                    && c.spendLimitPiastres() == spendLimitPiastres) {
                return c;
            }
            throw new RailsException(RailsErrorCode.CONFLICT, ctx.correlationId(), "syntheticToken",
                    "Synthetic card token already issued with different attributes");
        }

        UUID cardId = UUID.nameUUIDFromBytes(("card:" + ctx.runId() + ":" + syntheticToken).getBytes(StandardCharsets.UTF_8));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO payments.instrument
                    (run, id, synthetic_token, account, book, kind, status, expiry, spend_limit, actor, correlation)
                VALUES (?, ?, ?, ?, ?, ?, 'ISSUED', ?, ?, ?, ?)
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, cardId);
            ps.setString(3, syntheticToken);
            ps.setObject(4, acct.id());
            ps.setString(5, acct.book().name());
            ps.setString(6, kind.name());
            ps.setDate(7, Date.valueOf(expiry));
            ps.setLong(8, spendLimitPiastres);
            ps.setObject(9, ctx.actorId());
            ps.setObject(10, ctx.correlationId());
            ps.executeUpdate();
        }
        return requireInstrument(conn, ctx.runId(), cardId, ctx.correlationId());
    }

    public CardInstrument activateCard(Connection conn, RailsContext ctx, UUID cardId) throws SQLException {
        return transitionCardStatus(conn, ctx, cardId, CardStatus.ACTIVE);
    }

    public CardInstrument freezeCard(Connection conn, RailsContext ctx, UUID cardId) throws SQLException {
        return transitionCardStatus(conn, ctx, cardId, CardStatus.FROZEN);
    }

    public CardInstrument expireCard(Connection conn, RailsContext ctx, UUID cardId) throws SQLException {
        return transitionCardStatus(conn, ctx, cardId, CardStatus.EXPIRED);
    }

    private CardInstrument transitionCardStatus(
            Connection conn, RailsContext ctx, UUID cardId, CardStatus target) throws SQLException {
        CardInstrument card = lockInstrument(conn, ctx.runId(), cardId, ctx.correlationId());
        AccountInfo acct = auth.requireAccountById(conn, ctx.runId(), card.accountId(), ctx.correlationId(), "accountId");
        auth.requireGrant(conn, ctx, RailsAuthorization.ACTION_MANAGE_CARD, RailsAuthorization.PURPOSE_CARD_OPS,
                "ACCOUNT", acct.id(), acct.branchId(), acct.book(), null);

        if (card.status() == target) {
            return card;
        }
        if (card.status() == CardStatus.EXPIRED || card.status() == CardStatus.CLOSED) {
            throw new RailsException(RailsErrorCode.INVALID_STATE, ctx.correlationId(), "status",
                    "Terminal card status cannot transition");
        }
        if (target == CardStatus.ACTIVE && card.status() != CardStatus.ISSUED && card.status() != CardStatus.FROZEN) {
            throw new RailsException(RailsErrorCode.INVALID_STATE, ctx.correlationId(), "status",
                    "Card cannot be activated from state " + card.status());
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE payments.instrument
                SET status = ?, version = version + 1, updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setString(1, target.name());
            ps.setObject(2, ctx.actorId());
            ps.setObject(3, ctx.correlationId());
            ps.setObject(4, ctx.runId());
            ps.setObject(5, cardId);
            ps.executeUpdate();
        }
        return requireInstrument(conn, ctx.runId(), cardId, ctx.correlationId());
    }

    /**
     * Authorizes debit card spending by placing an outgoing hold on the linked account.
     * Blocked when card is FROZEN, ISSUED, EXPIRED, CLOSED, past expiry date, or over spend limit.
     * Idempotent on (run, authCode).
     */
    public CardAuthorizationView authorize(
            Connection conn,
            RailsContext ctx,
            UUID cardId,
            String authCode,
            String merchantRef,
            long amountPiastres,
            Instant expiresAt) throws SQLException {
        if (authCode == null || authCode.isBlank() || merchantRef == null || merchantRef.isBlank()) {
            throw new RailsException(RailsErrorCode.INVALID_INPUT, ctx.correlationId(), "authCode",
                    "authCode and merchantRef are required");
        }
        if (amountPiastres <= 0 || expiresAt == null || !expiresAt.isAfter(ctx.asOf())) {
            throw new RailsException(RailsErrorCode.INVALID_INPUT, ctx.correlationId(), "amount",
                    "Positive amount and future expiresAt are required");
        }

        CardInstrument card = lockInstrument(conn, ctx.runId(), cardId, ctx.correlationId());
        AccountInfo acct = auth.requireActiveAccount(conn, ctx.runId(), card.accountId(), ctx.correlationId(), "accountId");
        var grantDecision = auth.requireGrant(conn, ctx, RailsAuthorization.ACTION_AUTHORIZE_CARD, RailsAuthorization.PURPOSE_CARD_OPS,
                "ACCOUNT", acct.id(), acct.branchId(), acct.book(), amountPiastres);

        Optional<CardAuthorizationView> existing = findAuthorizationByCode(conn, ctx.runId(), authCode);
        if (existing.isPresent()) {
            CardAuthorizationView a = existing.get();
            if (a.instrumentId().equals(cardId) && a.merchantRef().equals(merchantRef)
                    && a.authorizedPiastres() == amountPiastres && a.expiresAt().equals(expiresAt)) {
                return a;
            }
            throw new RailsException(RailsErrorCode.CONFLICT, ctx.correlationId(), "authCode",
                    "Card authCode already used with different economic terms");
        }
        auth.reserveDailyCapIfPresent(conn, ctx, grantDecision,
                RailsAuthorization.ACTION_AUTHORIZE_CARD, RailsAuthorization.PURPOSE_CARD_OPS, amountPiastres);

        if (card.status() != CardStatus.ACTIVE) {
            throw new RailsException(RailsErrorCode.CARD_NOT_ACTIVE, ctx.correlationId(), "cardId",
                    "Card is " + card.status() + " and cannot authorize new spending");
        }
        LocalDate businessDate = PeriodService.getOpenPeriod(conn, ctx.runId())
                .map(PeriodRecord::businessDate)
                .orElse(ctx.asOf().atZone(RailsAuthorization.CAIRO_ZONE).toLocalDate());
        if (businessDate.isAfter(card.expiry())) {
            throw new RailsException(RailsErrorCode.CARD_EXPIRED, ctx.correlationId(), "cardId",
                    "Card expired on " + card.expiry());
        }
        if (amountPiastres > card.spendLimitPiastres()) {
            throw new RailsException(RailsErrorCode.CARD_LIMIT_EXCEEDED, ctx.correlationId(), "amount",
                    "Authorization exceeds card spend limit");
        }

        OwnerInfo owner = auth.requireActiveOwner(conn, ctx.runId(), acct.id(), ctx.asOf(), ctx.correlationId());
        UUID instructionId = UUID.nameUUIDFromBytes(("card-inst:" + ctx.runId() + ":" + authCode).getBytes(StandardCharsets.UTF_8));
        UUID revisionId = UUID.nameUUIDFromBytes(("card-rev:" + ctx.runId() + ":" + authCode).getBytes(StandardCharsets.UTF_8));
        String hash = RailsAuthorization.sha256Hex("card-auth|" + cardId + "|" + authCode + "|" + merchantRef + "|" + amountPiastres);

        RailsAuthorization.insertInstructionAndRevision(
                conn, ctx.runId(), instructionId, revisionId, "HOLD", owner,
                "CD01:" + authCode, hash, "APPROVED", null,
                acct.id(), null, null, acct.branchId(), amountPiastres,
                ctx.policy(), "CD01 card authorization " + merchantRef,
                ctx.asOf(), ctx.actorId(), ctx.correlationId());

        HoldRecord hold;
        try {
            hold = HoldService.placeHold(
                    conn, ctx.runId(), acct.id(), instructionId, amountPiastres, expiresAt,
                    ctx.actorId(), ctx.correlationId());
        } catch (AccountingException ex) {
            throw mapAccountingException(ex, ctx.correlationId());
        }

        UUID authId = UUID.nameUUIDFromBytes(("card-auth:" + ctx.runId() + ":" + authCode).getBytes(StandardCharsets.UTF_8));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO payments.card_authorization (
                    run, id, instrument, account, book, instruction, hold, merchant_ref, auth_code,
                    authorized_amount, state, expires_at, actor, correlation
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'AUTHORIZED', ?, ?, ?)
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, authId);
            ps.setObject(3, cardId);
            ps.setObject(4, acct.id());
            ps.setString(5, acct.book().name());
            ps.setObject(6, instructionId);
            ps.setObject(7, hold.id());
            ps.setString(8, merchantRef);
            ps.setString(9, authCode);
            ps.setLong(10, amountPiastres);
            ps.setTimestamp(11, Timestamp.from(expiresAt));
            ps.setObject(12, ctx.actorId());
            ps.setObject(13, ctx.correlationId());
            ps.executeUpdate();
        }
        return requireAuthorization(conn, ctx.runId(), authId, ctx.correlationId());
    }

    /**
     * Captures part or all of a prior card authorization using J05 (2010 -> 2110).
     * Permitted even if the card was subsequently FROZEN or EXPIRED (preserves valid prior obligations).
     * Rejects expired holds and duplicate/conflicting captures. Idempotent on (authorizationId, captureRef).
     */
    public CardOperationResult capture(
            Connection conn,
            RailsContext ctx,
            UUID authorizationId,
            String captureRef,
            long capturePiastres,
            boolean releaseRemainder) throws SQLException {
        if (captureRef == null || captureRef.isBlank() || capturePiastres <= 0) {
            throw new RailsException(RailsErrorCode.INVALID_INPUT, ctx.correlationId(), "captureRef",
                    "captureRef and positive capturePiastres are required");
        }

        CardAuthorizationView authRow = lockAuthorization(conn, ctx.runId(), authorizationId, ctx.correlationId());
        AccountInfo acct = auth.requireActiveAccount(conn, ctx.runId(), authRow.accountId(), ctx.correlationId(), "accountId");
        var grantDecision = auth.requireGrant(conn, ctx, RailsAuthorization.ACTION_CAPTURE_CARD, RailsAuthorization.PURPOSE_CARD_OPS,
                "ACCOUNT", acct.id(), acct.branchId(), acct.book(), capturePiastres);

        String reqHash = RailsAuthorization.sha256Hex("card-cap|" + authorizationId + "|" + captureRef + "|" + capturePiastres + "|" + releaseRemainder);
        Optional<CardOperationResult> replay = findCardOperationReplay(conn, ctx.runId(), authorizationId, "CAPTURE", captureRef, reqHash, ctx.correlationId());
        if (replay.isPresent()) {
            return replay.get();
        }
        auth.reserveDailyCapIfPresent(conn, ctx, grantDecision,
                RailsAuthorization.ACTION_CAPTURE_CARD, RailsAuthorization.PURPOSE_CARD_OPS, capturePiastres);

        if (capturePiastres > authRow.remainingHoldPiastres()) {
            throw new RailsException(RailsErrorCode.HOLD_EXCEEDED, ctx.correlationId(), "amount",
                    "Capture amount " + capturePiastres + " exceeds remaining hold " + authRow.remainingHoldPiastres());
        }

        PeriodRecord period = requireOpenPeriod(conn, ctx);
        String effect = "cd01:capture:" + authRow.authCode() + ":" + captureRef;
        PostingRequest postingRequest = new PostingRequest(
                ctx.runId(),
                effect,
                JournalKind.ORDINARY,
                "J05",
                period.id(),
                null,
                null,
                period.businessDate(),
                ctx.asOf(),
                "CD01:CAPTURE:" + authRow.authCode() + ":" + captureRef,
                "EGP",
                ctx.actorId(),
                ctx.correlationId(),
                List.of(
                        PostingLine.forAccount("2010", acct.book(), acct.branchId(), acct.id(), Side.D, capturePiastres),
                        PostingLine.forGl("2110", acct.book(), acct.branchId(), Side.C, capturePiastres,
                                LineDetailRef.instruction(authRow.instructionId()))
                ));

        HoldRecord.CaptureResult captureResult;
        try {
            captureResult = HoldService.captureHold(conn, ctx.runId(), authRow.holdId(), capturePiastres, releaseRemainder, postingRequest);
        } catch (AccountingException ex) {
            throw mapAccountingException(ex, ctx.correlationId());
        }

        long releaseDelta = releaseRemainder ? (authRow.remainingHoldPiastres() - capturePiastres) : 0L;
        long newCaptured = authRow.capturedPiastres() + capturePiastres;
        long newReleased = authRow.releasedPiastres() + releaseDelta;
        String newState = (newCaptured + newReleased == authRow.authorizedPiastres()) ? "CAPTURED" : "PARTIALLY_CAPTURED";

        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE payments.card_authorization
                SET captured_amount = ?, released_amount = ?, state = ?,
                    version = version + 1, updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setLong(1, newCaptured);
            ps.setLong(2, newReleased);
            ps.setString(3, newState);
            ps.setObject(4, ctx.actorId());
            ps.setObject(5, ctx.correlationId());
            ps.setObject(6, ctx.runId());
            ps.setObject(7, authorizationId);
            ps.executeUpdate();
        }

        String curInstState = RailsAuthorization.loadInstructionState(conn, ctx.runId(), authRow.instructionId());
        if (!RailsAuthorization.isTerminalInstructionState(curInstState)) {
            String nextInstState = "CAPTURED".equals(newState) ? "POSTED" : "APPROVED";
            RailsAuthorization.transitionInstructionState(conn, ctx.runId(), authRow.instructionId(),
                    curInstState, nextInstState, captureResult.posting().journalId(),
                    "CD01 capture " + captureRef, ctx.asOf(), ctx.actorId(), ctx.correlationId());
        }

        UUID opId = insertCardOperation(conn, ctx, authorizationId, "CAPTURE", captureRef,
                capturePiastres, captureResult.posting().journalId(), null, reqHash);
        CardAuthorizationView updated = requireAuthorization(conn, ctx.runId(), authorizationId, ctx.correlationId());
        return new CardOperationResult(opId, updated, captureResult.posting().journalId(), null, false);
    }

    /**
     * Releases unused hold remainder on a card authorization. Idempotent on (authorizationId, releaseRef).
     */
    public CardOperationResult releaseUnused(
            Connection conn,
            RailsContext ctx,
            UUID authorizationId,
            String releaseRef,
            long releasePiastres) throws SQLException {
        if (releaseRef == null || releaseRef.isBlank() || releasePiastres <= 0) {
            throw new RailsException(RailsErrorCode.INVALID_INPUT, ctx.correlationId(), "releaseRef",
                    "releaseRef and positive releasePiastres are required");
        }
        CardAuthorizationView authRow = lockAuthorization(conn, ctx.runId(), authorizationId, ctx.correlationId());
        AccountInfo acct = auth.requireAccountById(conn, ctx.runId(), authRow.accountId(), ctx.correlationId(), "accountId");
        auth.requireGrant(conn, ctx, RailsAuthorization.ACTION_RELEASE_CARD, RailsAuthorization.PURPOSE_CARD_OPS,
                "ACCOUNT", acct.id(), acct.branchId(), acct.book(), releasePiastres);

        String reqHash = RailsAuthorization.sha256Hex("card-rel|" + authorizationId + "|" + releaseRef + "|" + releasePiastres);
        Optional<CardOperationResult> replay = findCardOperationReplay(conn, ctx.runId(), authorizationId, "RELEASE", releaseRef, reqHash, ctx.correlationId());
        if (replay.isPresent()) {
            return replay.get();
        }

        try {
            HoldService.releaseHold(conn, ctx.runId(), authRow.holdId(), releasePiastres, ctx.actorId(), ctx.correlationId());
        } catch (AccountingException ex) {
            throw mapAccountingException(ex, ctx.correlationId());
        }

        long newReleased = authRow.releasedPiastres() + releasePiastres;
        String newState;
        if (authRow.capturedPiastres() + newReleased == authRow.authorizedPiastres()) {
            newState = authRow.capturedPiastres() > 0 ? "CAPTURED" : "RELEASED";
        } else {
            newState = authRow.state();
        }

        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE payments.card_authorization
                SET released_amount = ?, state = ?, version = version + 1, updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setLong(1, newReleased);
            ps.setString(2, newState);
            ps.setObject(3, ctx.actorId());
            ps.setObject(4, ctx.correlationId());
            ps.setObject(5, ctx.runId());
            ps.setObject(6, authorizationId);
            ps.executeUpdate();
        }

        String curInstState = RailsAuthorization.loadInstructionState(conn, ctx.runId(), authRow.instructionId());
        if (!RailsAuthorization.isTerminalInstructionState(curInstState) && ("RELEASED".equals(newState) || "CAPTURED".equals(newState))) {
            String nextInstState = "RELEASED".equals(newState) ? "CANCELLED" : "POSTED";
            RailsAuthorization.transitionInstructionState(conn, ctx.runId(), authRow.instructionId(),
                    curInstState, nextInstState, null,
                    "CD01 release " + releaseRef, ctx.asOf(), ctx.actorId(), ctx.correlationId());
        }

        UUID opId = insertCardOperation(conn, ctx, authorizationId, "RELEASE", releaseRef, releasePiastres, null, null, reqHash);
        return new CardOperationResult(opId, requireAuthorization(conn, ctx.runId(), authorizationId, ctx.correlationId()),
                null, null, false);
    }

    /**
     * Expires an authorization hold once ctx.asOf() >= hold.expires, freeing only its unused remainder.
     */
    public CardOperationResult expireAuthorizationHold(
            Connection conn,
            RailsContext ctx,
            UUID authorizationId,
            String expireRef) throws SQLException {
        if (expireRef == null || expireRef.isBlank()) {
            throw new RailsException(RailsErrorCode.INVALID_INPUT, ctx.correlationId(), "expireRef", "expireRef is required");
        }
        CardAuthorizationView authRow = lockAuthorization(conn, ctx.runId(), authorizationId, ctx.correlationId());
        AccountInfo acct = auth.requireAccountById(conn, ctx.runId(), authRow.accountId(), ctx.correlationId(), "accountId");
        auth.requireGrant(conn, ctx, RailsAuthorization.ACTION_RELEASE_CARD, RailsAuthorization.PURPOSE_CARD_OPS,
                "ACCOUNT", acct.id(), acct.branchId(), acct.book(), null);

        String reqHash = RailsAuthorization.sha256Hex("card-exp|" + authorizationId + "|" + expireRef);
        Optional<CardOperationResult> replay = findCardOperationReplay(conn, ctx.runId(), authorizationId, "EXPIRE", expireRef, reqHash, ctx.correlationId());
        if (replay.isPresent()) {
            return replay.get();
        }

        long unused = authRow.remainingHoldPiastres();
        if (unused <= 0) {
            throw new RailsException(RailsErrorCode.INVALID_STATE, ctx.correlationId(), "authorizationId",
                    "Authorization has no unused hold remainder to expire");
        }
        try {
            HoldService.expireHold(conn, ctx.runId(), authRow.holdId(), ctx.asOf(), ctx.actorId(), ctx.correlationId());
        } catch (AccountingException ex) {
            throw mapAccountingException(ex, ctx.correlationId());
        }

        long newReleased = authRow.releasedPiastres() + unused;
        String newState = authRow.capturedPiastres() > 0 ? "CAPTURED" : "EXPIRED";
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE payments.card_authorization
                SET released_amount = ?, state = ?, version = version + 1, updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setLong(1, newReleased);
            ps.setString(2, newState);
            ps.setObject(3, ctx.actorId());
            ps.setObject(4, ctx.correlationId());
            ps.setObject(5, ctx.runId());
            ps.setObject(6, authorizationId);
            ps.executeUpdate();
        }

        String curInstState = RailsAuthorization.loadInstructionState(conn, ctx.runId(), authRow.instructionId());
        if (!RailsAuthorization.isTerminalInstructionState(curInstState)) {
            String nextInstState = authRow.capturedPiastres() > 0 ? "POSTED" : "CANCELLED";
            RailsAuthorization.transitionInstructionState(conn, ctx.runId(), authRow.instructionId(),
                    curInstState, nextInstState, null,
                    "CD01 hold expired " + expireRef, ctx.asOf(), ctx.actorId(), ctx.correlationId());
        }

        UUID opId = insertCardOperation(conn, ctx, authorizationId, "EXPIRE", expireRef, unused, null, null, reqHash);
        return new CardOperationResult(opId, requireAuthorization(conn, ctx.runId(), authorizationId, ctx.correlationId()),
                null, null, false);
    }

    /**
     * Settles card clearing payable via J05 (2110 -> 1100). Idempotent on (authorizationId, settlementRef).
     */
    public CardOperationResult settleCapture(
            Connection conn,
            RailsContext ctx,
            UUID authorizationId,
            String settlementRef,
            long settlePiastres,
            String statementDigest) throws SQLException {
        if (settlementRef == null || settlementRef.isBlank() || settlePiastres <= 0) {
            throw new RailsException(RailsErrorCode.INVALID_INPUT, ctx.correlationId(), "settlementRef",
                    "settlementRef and positive settlePiastres are required");
        }
        CardAuthorizationView authRow = lockAuthorization(conn, ctx.runId(), authorizationId, ctx.correlationId());
        AccountInfo acct = auth.requireAccountById(conn, ctx.runId(), authRow.accountId(), ctx.correlationId(), "accountId");
        var grantDecision = auth.requireGrant(conn, ctx, RailsAuthorization.ACTION_SETTLE_CARD, RailsAuthorization.PURPOSE_CARD_OPS,
                "ACCOUNT", acct.id(), acct.branchId(), acct.book(), settlePiastres);

        String reqHash = RailsAuthorization.sha256Hex("card-settle|" + authorizationId + "|" + settlementRef + "|" + settlePiastres);
        Optional<CardOperationResult> replay = findCardOperationReplay(conn, ctx.runId(), authorizationId, "SETTLE", settlementRef, reqHash, ctx.correlationId());
        if (replay.isPresent()) {
            return replay.get();
        }
        auth.reserveDailyCapIfPresent(conn, ctx, grantDecision,
                RailsAuthorization.ACTION_SETTLE_CARD, RailsAuthorization.PURPOSE_CARD_OPS, settlePiastres);

        long unsettled = authRow.netCapturedPiastres() - authRow.settledPiastres();
        if (settlePiastres > unsettled) {
            throw new RailsException(RailsErrorCode.INVALID_STATE, ctx.correlationId(), "amount",
                    "Settlement amount " + settlePiastres + " exceeds unsettled captured amount " + unsettled);
        }

        PeriodRecord period = requireOpenPeriod(conn, ctx);
        String evDigest = (statementDigest != null && statementDigest.matches("^[a-f0-9]{64}$"))
                ? statementDigest
                : RailsAuthorization.sha256Hex("card-settlement-stmt|" + ctx.runId() + "|" + settlementRef + "|" + settlePiastres);
        UUID evidenceId = LedgerService.createEvidence(conn, ctx.runId(), "SETTLEMENT_STATEMENT",
                "CD01:" + settlementRef, 1, evDigest, "SIM_CARD_SCHEME", ctx.actorId(), ctx.correlationId());

        PostingRequest req = new PostingRequest(
                ctx.runId(),
                "cd01:settle:" + authRow.authCode() + ":" + settlementRef,
                JournalKind.ORDINARY,
                "J05",
                period.id(),
                null,
                null,
                period.businessDate(),
                ctx.asOf(),
                "CD01:SETTLE:" + authRow.authCode() + ":" + settlementRef,
                "EGP",
                ctx.actorId(),
                ctx.correlationId(),
                List.of(
                        PostingLine.forGl("2110", acct.book(), acct.branchId(), Side.D, settlePiastres,
                                LineDetailRef.instruction(authRow.instructionId())),
                        PostingLine.forGl("1100", acct.book(), acct.branchId(), Side.C, settlePiastres,
                                LineDetailRef.evidence(evidenceId))
                ));
        PostingResult posted;
        try {
            posted = LedgerService.post(conn, req);
        } catch (AccountingException ex) {
            throw mapAccountingException(ex, ctx.correlationId());
        }

        long newSettled = authRow.settledPiastres() + settlePiastres;
        String newState = (newSettled == authRow.netCapturedPiastres() && authRow.remainingHoldPiastres() == 0)
                ? "SETTLED" : authRow.state();
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE payments.card_authorization
                SET settled_amount = ?, state = ?, version = version + 1, updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setLong(1, newSettled);
            ps.setString(2, newState);
            ps.setObject(3, ctx.actorId());
            ps.setObject(4, ctx.correlationId());
            ps.setObject(5, ctx.runId());
            ps.setObject(6, authorizationId);
            ps.executeUpdate();
        }

        UUID opId = insertCardOperation(conn, ctx, authorizationId, "SETTLE", settlementRef,
                settlePiastres, posted.journalId(), evidenceId, reqHash);
        return new CardOperationResult(opId, requireAuthorization(conn, ctx.runId(), authorizationId, ctx.correlationId()),
                posted.journalId(), evidenceId, false);
    }

    /**
     * Reverses an unsettled card capture (2110 -> 2010) referencing the original capture journal.
     */
    public CardOperationResult reverseCapture(
            Connection conn,
            RailsContext ctx,
            UUID authorizationId,
            String captureRef,
            String reversalRef,
            long reversePiastres) throws SQLException {
        if (captureRef == null || captureRef.isBlank() || reversalRef == null || reversalRef.isBlank() || reversePiastres <= 0) {
            throw new RailsException(RailsErrorCode.INVALID_INPUT, ctx.correlationId(), "reversalRef",
                    "captureRef, reversalRef and positive reversePiastres are required");
        }
        CardAuthorizationView authRow = lockAuthorization(conn, ctx.runId(), authorizationId, ctx.correlationId());
        AccountInfo acct = auth.requireActiveAccount(conn, ctx.runId(), authRow.accountId(), ctx.correlationId(), "accountId");
        var grantDecision = auth.requireGrant(conn, ctx, RailsAuthorization.ACTION_REVERSE_CARD, RailsAuthorization.PURPOSE_CARD_OPS,
                "ACCOUNT", acct.id(), acct.branchId(), acct.book(), reversePiastres);

        String reqHash = RailsAuthorization.sha256Hex("card-rev|" + authorizationId + "|" + captureRef + "|" + reversalRef + "|" + reversePiastres);
        Optional<CardOperationResult> replay = findCardOperationReplay(conn, ctx.runId(), authorizationId, "REVERSAL", reversalRef, reqHash, ctx.correlationId());
        if (replay.isPresent()) {
            return replay.get();
        }
        auth.reserveDailyCapIfPresent(conn, ctx, grantDecision,
                RailsAuthorization.ACTION_REVERSE_CARD, RailsAuthorization.PURPOSE_CARD_OPS, reversePiastres);

        long reversible = authRow.netCapturedPiastres() - authRow.settledPiastres() - authRow.refundedPiastres();
        if (reversePiastres > reversible) {
            throw new RailsException(RailsErrorCode.INVALID_STATE, ctx.correlationId(), "amount",
                    "Reversal amount exceeds unsettled unrefunded capture amount");
        }
        UUID captureJournalId = findOperationJournal(conn, ctx.runId(), authorizationId, "CAPTURE", captureRef)
                .orElseThrow(() -> new RailsException(RailsErrorCode.NOT_FOUND, ctx.correlationId(), "captureRef",
                        "Original capture operation not found"));

        PeriodRecord period = requireOpenPeriod(conn, ctx);
        PostingRequest req = new PostingRequest(
                ctx.runId(),
                "cd01:reverse:" + authRow.authCode() + ":" + reversalRef,
                JournalKind.REVERSAL,
                "J05",
                period.id(),
                null,
                captureJournalId,
                period.businessDate(),
                ctx.asOf(),
                "CD01:REVERSAL:" + authRow.authCode() + ":" + reversalRef,
                "EGP",
                ctx.actorId(),
                ctx.correlationId(),
                List.of(
                        PostingLine.forGl("2110", acct.book(), acct.branchId(), Side.D, reversePiastres,
                                LineDetailRef.instruction(authRow.instructionId())),
                        PostingLine.forAccount("2010", acct.book(), acct.branchId(), acct.id(), Side.C, reversePiastres)
                ));
        PostingResult posted;
        try {
            posted = LedgerService.post(conn, req);
        } catch (AccountingException ex) {
            throw mapAccountingException(ex, ctx.correlationId());
        }

        long newReversed = authRow.reversedPiastres() + reversePiastres;
        String newState = (newReversed == authRow.capturedPiastres() && authRow.remainingHoldPiastres() == 0)
                ? "REVERSED" : authRow.state();
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE payments.card_authorization
                SET reversed_amount = ?, state = ?, version = version + 1, updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setLong(1, newReversed);
            ps.setString(2, newState);
            ps.setObject(3, ctx.actorId());
            ps.setObject(4, ctx.correlationId());
            ps.setObject(5, ctx.runId());
            ps.setObject(6, authorizationId);
            ps.executeUpdate();
        }

        UUID opId = insertCardOperation(conn, ctx, authorizationId, "REVERSAL", reversalRef,
                reversePiastres, posted.journalId(), null, reqHash);
        return new CardOperationResult(opId, requireAuthorization(conn, ctx.runId(), authorizationId, ctx.correlationId()),
                posted.journalId(), null, false);
    }

    /**
     * Posts a settled merchant refund via J05 (1100 -> 2010), strictly capped by net captured amount.
     * Idempotent on (authorizationId, refundRef): duplicate refund ID leaves balance unchanged.
     */
    public CardOperationResult refund(
            Connection conn,
            RailsContext ctx,
            UUID authorizationId,
            String refundRef,
            long refundPiastres,
            String settlementDigest) throws SQLException {
        if (refundRef == null || refundRef.isBlank() || refundPiastres <= 0) {
            throw new RailsException(RailsErrorCode.INVALID_INPUT, ctx.correlationId(), "refundRef",
                    "refundRef and positive refundPiastres are required");
        }
        CardAuthorizationView authRow = lockAuthorization(conn, ctx.runId(), authorizationId, ctx.correlationId());
        AccountInfo acct = auth.requireActiveAccount(conn, ctx.runId(), authRow.accountId(), ctx.correlationId(), "accountId");
        var grantDecision = auth.requireGrant(conn, ctx, RailsAuthorization.ACTION_REFUND_CARD, RailsAuthorization.PURPOSE_CARD_OPS,
                "ACCOUNT", acct.id(), acct.branchId(), acct.book(), refundPiastres);

        String reqHash = RailsAuthorization.sha256Hex("card-refund|" + authorizationId + "|" + refundRef + "|" + refundPiastres);
        Optional<CardOperationResult> replay = findCardOperationReplay(conn, ctx.runId(), authorizationId, "REFUND", refundRef, reqHash, ctx.correlationId());
        if (replay.isPresent()) {
            return replay.get();
        }

        if (refundPiastres > authRow.refundablePiastres()) {
            throw new RailsException(RailsErrorCode.REFUND_EXCEEDS_CAPTURED, ctx.correlationId(), "amount",
                    "Refund " + refundPiastres + " exceeds remaining settled refundable capture " + authRow.refundablePiastres());
        }
        auth.reserveDailyCapIfPresent(conn, ctx, grantDecision,
                RailsAuthorization.ACTION_REFUND_CARD, RailsAuthorization.PURPOSE_CARD_OPS, refundPiastres);

        PeriodRecord period = requireOpenPeriod(conn, ctx);
        String evDigest = (settlementDigest != null && settlementDigest.matches("^[a-f0-9]{64}$"))
                ? settlementDigest
                : RailsAuthorization.sha256Hex("card-refund-stmt|" + ctx.runId() + "|" + refundRef + "|" + refundPiastres);
        UUID evidenceId = LedgerService.createEvidence(conn, ctx.runId(), "SETTLEMENT_STATEMENT",
                "CD01:REFUND:" + refundRef, 1, evDigest, "SIM_CARD_SCHEME", ctx.actorId(), ctx.correlationId());

        PostingRequest req = new PostingRequest(
                ctx.runId(),
                "cd01:refund:" + authRow.authCode() + ":" + refundRef,
                JournalKind.ORDINARY,
                "J05",
                period.id(),
                null,
                null,
                period.businessDate(),
                ctx.asOf(),
                "CD01:REFUND:" + authRow.authCode() + ":" + refundRef,
                "EGP",
                ctx.actorId(),
                ctx.correlationId(),
                List.of(
                        PostingLine.forGl("1100", acct.book(), acct.branchId(), Side.D, refundPiastres,
                                LineDetailRef.evidence(evidenceId)),
                        PostingLine.forAccount("2010", acct.book(), acct.branchId(), acct.id(), Side.C, refundPiastres)
                ));
        PostingResult posted;
        try {
            posted = LedgerService.post(conn, req);
        } catch (AccountingException ex) {
            throw mapAccountingException(ex, ctx.correlationId());
        }

        long newRefunded = authRow.refundedPiastres() + refundPiastres;
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE payments.card_authorization
                SET refunded_amount = ?, version = version + 1, updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setLong(1, newRefunded);
            ps.setObject(2, ctx.actorId());
            ps.setObject(3, ctx.correlationId());
            ps.setObject(4, ctx.runId());
            ps.setObject(5, authorizationId);
            ps.executeUpdate();
        }

        UUID opId = insertCardOperation(conn, ctx, authorizationId, "REFUND", refundRef,
                refundPiastres, posted.journalId(), evidenceId, reqHash);
        return new CardOperationResult(opId, requireAuthorization(conn, ctx.runId(), authorizationId, ctx.correlationId()),
                posted.journalId(), evidenceId, false);
    }

    public CardAuthorizationView getAuthorization(Connection conn, RailsContext ctx, UUID authorizationId)
            throws SQLException {
        CardAuthorizationView row = requireAuthorization(conn, ctx.runId(), authorizationId, ctx.correlationId());
        AccountInfo acct = auth.requireAccountById(conn, ctx.runId(), row.accountId(), ctx.correlationId(), "accountId");
        auth.authorizeAccountRead(conn, ctx, acct);
        return row;
    }

    private Optional<CardOperationResult> findCardOperationReplay(
            Connection conn,
            UUID runId,
            UUID authorizationId,
            String kind,
            String operationRef,
            String expectedHash,
            UUID correlationId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, journal, evidence, request_hash
                FROM payments.card_operation
                WHERE run = ? AND authorization_id = ? AND kind = ? AND operation_ref = ?
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, authorizationId);
            ps.setString(3, kind);
            ps.setString(4, operationRef);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                String storedHash = rs.getString("request_hash");
                if (!storedHash.equals(expectedHash)) {
                    throw new RailsException(RailsErrorCode.KEY_REUSED, correlationId, "operationRef",
                            kind + " reference already used with different economic terms");
                }
                return Optional.of(new CardOperationResult(
                        rs.getObject("id", UUID.class),
                        requireAuthorization(conn, runId, authorizationId, correlationId),
                        rs.getObject("journal", UUID.class),
                        rs.getObject("evidence", UUID.class),
                        true));
            }
        }
    }

    private Optional<UUID> findOperationJournal(
            Connection conn, UUID runId, UUID authorizationId, String kind, String operationRef) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT journal FROM payments.card_operation
                WHERE run = ? AND authorization_id = ? AND kind = ? AND operation_ref = ?
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, authorizationId);
            ps.setString(3, kind);
            ps.setString(4, operationRef);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.ofNullable(rs.getObject(1, UUID.class)) : Optional.empty();
            }
        }
    }

    private UUID insertCardOperation(
            Connection conn,
            RailsContext ctx,
            UUID authorizationId,
            String kind,
            String operationRef,
            long amount,
            UUID journalId,
            UUID evidenceId,
            String reqHash) throws SQLException {
        UUID opId = UUID.nameUUIDFromBytes(("card-op:" + ctx.runId() + ":" + authorizationId + ":" + kind + ":" + operationRef)
                .getBytes(StandardCharsets.UTF_8));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO payments.card_operation
                    (run, id, authorization_id, kind, operation_ref, amount, journal, evidence, request_hash, actor, correlation)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, opId);
            ps.setObject(3, authorizationId);
            ps.setString(4, kind);
            ps.setString(5, operationRef);
            ps.setLong(6, amount);
            ps.setObject(7, journalId);
            ps.setObject(8, evidenceId);
            ps.setString(9, reqHash);
            ps.setObject(10, ctx.actorId());
            ps.setObject(11, ctx.correlationId());
            ps.executeUpdate();
        }
        return opId;
    }

    private PeriodRecord requireOpenPeriod(Connection conn, RailsContext ctx) {
        return PeriodService.getOpenPeriod(conn, ctx.runId())
                .orElseThrow(() -> new RailsException(RailsErrorCode.PERIOD_NOT_OPEN, ctx.correlationId(),
                        "period", "No OPEN ledger period in run"));
    }

    private Optional<CardInstrument> findInstrumentByToken(Connection conn, UUID runId, String token) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, run, synthetic_token, account, book, kind, status, expiry, spend_limit, version
                FROM payments.instrument WHERE run = ? AND synthetic_token = ?
                """)) {
            ps.setObject(1, runId);
            ps.setString(2, token);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapInstrument(rs)) : Optional.empty();
            }
        }
    }

    private CardInstrument requireInstrument(Connection conn, UUID runId, UUID id, UUID correlationId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, run, synthetic_token, account, book, kind, status, expiry, spend_limit, version
                FROM payments.instrument WHERE run = ? AND id = ?
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new RailsException(RailsErrorCode.NOT_FOUND, correlationId, "cardId", "Card instrument not found");
                }
                return mapInstrument(rs);
            }
        }
    }

    private CardInstrument lockInstrument(Connection conn, UUID runId, UUID id, UUID correlationId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, run, synthetic_token, account, book, kind, status, expiry, spend_limit, version
                FROM payments.instrument WHERE run = ? AND id = ? FOR UPDATE
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new RailsException(RailsErrorCode.NOT_FOUND, correlationId, "cardId", "Card instrument not found");
                }
                return mapInstrument(rs);
            }
        }
    }

    private Optional<CardAuthorizationView> findAuthorizationByCode(Connection conn, UUID runId, String authCode)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, run, instrument, account, book, instruction, hold, merchant_ref, auth_code,
                       authorized_amount, captured_amount, released_amount, settled_amount,
                       reversed_amount, refunded_amount, state, expires_at, version
                FROM payments.card_authorization WHERE run = ? AND auth_code = ?
                """)) {
            ps.setObject(1, runId);
            ps.setString(2, authCode);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapAuthorization(rs)) : Optional.empty();
            }
        }
    }

    private CardAuthorizationView requireAuthorization(Connection conn, UUID runId, UUID id, UUID correlationId)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, run, instrument, account, book, instruction, hold, merchant_ref, auth_code,
                       authorized_amount, captured_amount, released_amount, settled_amount,
                       reversed_amount, refunded_amount, state, expires_at, version
                FROM payments.card_authorization WHERE run = ? AND id = ?
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new RailsException(RailsErrorCode.NOT_FOUND, correlationId, "authorizationId",
                            "Card authorization not found");
                }
                return mapAuthorization(rs);
            }
        }
    }

    private CardAuthorizationView lockAuthorization(Connection conn, UUID runId, UUID id, UUID correlationId)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, run, instrument, account, book, instruction, hold, merchant_ref, auth_code,
                       authorized_amount, captured_amount, released_amount, settled_amount,
                       reversed_amount, refunded_amount, state, expires_at, version
                FROM payments.card_authorization WHERE run = ? AND id = ? FOR UPDATE
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new RailsException(RailsErrorCode.NOT_FOUND, correlationId, "authorizationId",
                            "Card authorization not found");
                }
                return mapAuthorization(rs);
            }
        }
    }

    private static CardInstrument mapInstrument(ResultSet rs) throws SQLException {
        return new CardInstrument(
                rs.getObject("id", UUID.class),
                rs.getObject("run", UUID.class),
                rs.getString("synthetic_token"),
                rs.getObject("account", UUID.class),
                Book.valueOf(rs.getString("book")),
                CardKind.valueOf(rs.getString("kind")),
                CardStatus.valueOf(rs.getString("status")),
                rs.getDate("expiry").toLocalDate(),
                rs.getLong("spend_limit"),
                rs.getLong("version"));
    }

    private static CardAuthorizationView mapAuthorization(ResultSet rs) throws SQLException {
        return new CardAuthorizationView(
                rs.getObject("id", UUID.class),
                rs.getObject("run", UUID.class),
                rs.getObject("instrument", UUID.class),
                rs.getObject("account", UUID.class),
                Book.valueOf(rs.getString("book")),
                rs.getObject("instruction", UUID.class),
                rs.getObject("hold", UUID.class),
                rs.getString("merchant_ref"),
                rs.getString("auth_code"),
                rs.getLong("authorized_amount"),
                rs.getLong("captured_amount"),
                rs.getLong("released_amount"),
                rs.getLong("settled_amount"),
                rs.getLong("reversed_amount"),
                rs.getLong("refunded_amount"),
                rs.getString("state"),
                rs.getTimestamp("expires_at").toInstant(),
                rs.getLong("version"));
    }

    static RailsException mapAccountingException(AccountingException ex, UUID correlationId) {
        RailsErrorCode code = switch (ex.errorCode()) {
            case INSUFFICIENT_FUNDS, OVERDRAFT_EXCEEDED -> RailsErrorCode.INSUFFICIENT_FUNDS;
            case HOLD_EXPIRED -> RailsErrorCode.HOLD_EXPIRED;
            case HOLD_EXCEEDED, HOLD_NOT_ACTIVE -> RailsErrorCode.HOLD_EXCEEDED;
            case PERIOD_NOT_FOUND, PERIOD_CLOSED -> RailsErrorCode.PERIOD_NOT_OPEN;
            case EFFECT_CONFLICT -> RailsErrorCode.CONFLICT;
            default -> RailsErrorCode.INVALID_STATE;
        };
        return new RailsException(code, correlationId, "accounting", ex.getMessage(), ex);
    }
}
