package bank.accounting;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Transaction-participating account hold management.
 * Follows the documented lock order: period (SHARE) -> accounts.position (FOR UPDATE, account ASC) -> accounts.hold (FOR UPDATE).
 */
public final class HoldService {

    private HoldService() {}

    public static UUID deterministicHoldId(UUID run, UUID accountId, UUID instructionId) {
        String key = "hold:" + run + ":" + accountId + ":" + instructionId;
        return UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Places an outgoing hold reducing availability once. Idempotent on (run, accountId, instructionId)
     * when original amount and expiresAt match; conflicting parameters throw EFFECT_CONFLICT.
     */
    public static HoldRecord placeHold(
        Connection conn,
        UUID run,
        UUID accountId,
        UUID instructionId,
        long amount,
        Instant expiresAt,
        UUID actor,
        UUID correlation
    ) {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(accountId, "accountId");
        Objects.requireNonNull(instructionId, "instructionId");
        Objects.requireNonNull(expiresAt, "expiresAt");
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(correlation, "correlation");
        ChartCatalog.requireActiveTransaction(conn);
        MoneyMath.requirePositive(amount, "hold.amount");

        // Lock position first (stable lock order).
        Map<UUID, AccountPosition> locked = PositionService.lockPositionsInOrder(conn, run, List.of(accountId));
        AccountPosition pos = locked.get(accountId);
        if (pos == null) {
            throw new AccountingException(AccountingException.ErrorCode.POSITION_NOT_FOUND, "Unknown account position " + accountId);
        }

        Optional<HoldRecord> existing = findHoldByInstruction(conn, run, accountId, instructionId);
        if (existing.isPresent()) {
            HoldRecord h = existing.get();
            if (h.original() == amount && h.expires().equals(expiresAt)) {
                return h;
            }
            throw new AccountingException(
                AccountingException.ErrorCode.EFFECT_CONFLICT,
                "Hold already exists for (account, instruction) with different terms"
            );
        }

        if (pos.available() < amount) {
            throw new AccountingException(
                AccountingException.ErrorCode.INSUFFICIENT_FUNDS,
                "Insufficient available funds to place hold of " + amount + " (available=" + pos.available() + ")"
            );
        }

        UUID holdId = deterministicHoldId(run, accountId, instructionId);
        String insertHoldSql = """
            INSERT INTO accounts.hold
                (run, id, account, instruction, original, captured, released, expires, state, actor, correlation)
            VALUES (?, ?, ?, ?, ?, 0, 0, ?, 'ACTIVE', ?, ?)
            RETURNING id, run, account, instruction, original, captured, released, expires, state, version, updated_at
            """;
        HoldRecord hold;
        try (PreparedStatement ps = conn.prepareStatement(insertHoldSql)) {
            ps.setObject(1, run);
            ps.setObject(2, holdId);
            ps.setObject(3, accountId);
            ps.setObject(4, instructionId);
            ps.setLong(5, amount);
            ps.setTimestamp(6, Timestamp.from(expiresAt));
            ps.setObject(7, actor);
            ps.setObject(8, correlation);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                hold = mapHold(rs);
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "placeHold.insert");
        }

        long newReserved = MoneyMath.addExact(pos.reserved(), amount, "reserved");
        updatePositionReserved(conn, run, accountId, newReserved, actor, correlation);
        return hold;
    }

    /**
     * Captures part or all of an ACTIVE hold and posts the corresponding journal atomically in one transaction.
     * Idempotent on postingRequest.effect(): retries after commit replay without double-capturing.
     */
    public static HoldRecord.CaptureResult captureHold(
        Connection conn,
        UUID run,
        UUID holdId,
        long captureAmount,
        boolean releaseRemainder,
        PostingRequest postingRequest
    ) {
        return captureHoldInternal(conn, run, holdId, captureAmount, releaseRemainder, postingRequest, false, null);
    }

    /**
     * Captures part or all of an ACTIVE hold, atomically drawing any J07 overdraft shortfall (1220 -> 2010)
     * when the hold was backed by approved unused overdraft capacity.
     */
    public static HoldRecord.CaptureResult captureHoldWithOverdraft(
        Connection conn,
        UUID run,
        UUID holdId,
        long captureAmount,
        boolean releaseRemainder,
        PostingRequest basePostingRequest,
        UUID overdraftBranchId
    ) {
        Objects.requireNonNull(overdraftBranchId, "overdraftBranchId");
        return captureHoldInternal(conn, run, holdId, captureAmount, releaseRemainder, basePostingRequest, true, overdraftBranchId);
    }

    private static HoldRecord.CaptureResult captureHoldInternal(
        Connection conn,
        UUID run,
        UUID holdId,
        long captureAmount,
        boolean releaseRemainder,
        PostingRequest basePostingRequest,
        boolean autoOverdraftDraw,
        UUID overdraftBranchId
    ) {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(holdId, "holdId");
        Objects.requireNonNull(basePostingRequest, "basePostingRequest");
        ChartCatalog.requireActiveTransaction(conn);
        MoneyMath.requirePositive(captureAmount, "captureAmount");

        if (!run.equals(basePostingRequest.run()) || basePostingRequest.kind() != JournalKind.ORDINARY) {
            throw new AccountingException(AccountingException.ErrorCode.INVALID_REQUEST, "Capture scope mismatch");
        }
        String baseDigest = MoneyMath.sha256Hex("capture:v1|" + holdId + "|" + captureAmount + "|"
            + releaseRemainder + "|" + autoOverdraftDraw + "|" + overdraftBranchId + "|"
            + basePostingRequest.canonicalDigest());
        LedgerService.acquireEffectLock(conn, run, basePostingRequest.effect());
        Optional<PostingResult> replay = LedgerService.findExistingJournal(conn, run, basePostingRequest.effect(), baseDigest);
        if (replay.isPresent()) {
            HoldRecord currentHold = getHold(conn, run, holdId)
                .orElseThrow(() -> new AccountingException(AccountingException.ErrorCode.HOLD_NOT_FOUND, "Unknown hold " + holdId));
            return new HoldRecord.CaptureResult(currentHold, replay.get());
        }

        // Look up hold's account without locking hold yet, so we always lock period -> positions -> hold.
        UUID holdAccountId = findHoldAccountId(conn, run, holdId)
            .orElseThrow(() -> new AccountingException(AccountingException.ErrorCode.HOLD_NOT_FOUND, "Unknown hold " + holdId));

        PeriodService.lockPeriodShare(conn, run, basePostingRequest.periodId());
        Set<UUID> accountsToLock = LedgerService.collectAffectedAccounts(conn, basePostingRequest);
        accountsToLock.add(holdAccountId);
        Map<UUID, AccountPosition> lockedPositions = PositionService.lockPositionsInOrder(conn, run, accountsToLock);

        HoldRecord hold = lockHoldExclusive(conn, run, holdId);
        if (hold.state() != HoldState.ACTIVE) {
            throw new AccountingException(
                AccountingException.ErrorCode.HOLD_NOT_ACTIVE,
                "Hold " + holdId + " is in state " + hold.state() + " and cannot be captured"
            );
        }
        if (!basePostingRequest.postedAt().isBefore(hold.expires())) {
            throw new AccountingException(
                AccountingException.ErrorCode.HOLD_EXPIRED,
                "Hold " + holdId + " expired at " + hold.expires()
            );
        }
        long remaining = hold.remaining();
        if (captureAmount > remaining) {
            throw new AccountingException(
                AccountingException.ErrorCode.HOLD_EXCEEDED,
                "Capture amount " + captureAmount + " exceeds remaining hold " + remaining
            );
        }

        boolean linkedInstruction = false;
        long netDepositDebit = 0;
        for (PostingLine line : basePostingRequest.lines()) {
            if (holdAccountId.equals(line.accountId()) && ("2010".equals(line.glCode()) || "2020".equals(line.glCode()))) {
                if (autoOverdraftDraw && !"2010".equals(line.glCode())) {
                    throw new AccountingException(AccountingException.ErrorCode.INVALID_REQUEST, "Only current deposits support overdraft draws");
                }
                netDepositDebit = line.side() == Side.D
                    ? MoneyMath.addExact(netDepositDebit, line.amount(), "netDepositDebit")
                    : MoneyMath.subtractExact(netDepositDebit, line.amount(), "netDepositDebit");
            }
            for (var detail : line.details()) {
                if (detail.targetKind() == LineDetailRef.TargetKind.INSTRUCTION) linkedInstruction = true;
                if (detail.targetKind() == LineDetailRef.TargetKind.INSTRUCTION
                        && !detail.targetId().equals(hold.instructionId())) {
                    throw new AccountingException(AccountingException.ErrorCode.INVALID_REQUEST, "Capture instruction mismatch");
                }
            }
        }
        if (!linkedInstruction) {
            throw new AccountingException(AccountingException.ErrorCode.MISSING_SUBSIDIARY_DETAIL,
                "A capture must reference its hold instruction");
        }
        if (netDepositDebit != captureAmount) {
            throw new AccountingException(AccountingException.ErrorCode.INVALID_AMOUNT, "Capture must debit the held account by the captured amount");
        }

        long releaseDelta = releaseRemainder ? MoneyMath.subtractExact(remaining, captureAmount, "releaseDelta") : 0L;
        long reservedReduction = MoneyMath.addExact(captureAmount, releaseDelta, "reservedReduction");
        long newCaptured = MoneyMath.addExact(hold.captured(), captureAmount, "newCaptured");
        long newReleased = MoneyMath.addExact(hold.released(), releaseDelta, "newReleased");
        HoldState newState = (MoneyMath.addExact(newCaptured, newReleased, "consumed") == hold.original())
            ? HoldState.CAPTURED
            : HoldState.ACTIVE;

        AccountPosition holdPos = lockedPositions.get(holdAccountId);
        if (holdPos == null) {
            throw new AccountingException(AccountingException.ErrorCode.POSITION_NOT_FOUND, "Missing position for hold account " + holdAccountId);
        }
        long newReserved = MoneyMath.subtractExact(holdPos.reserved(), reservedReduction, "newReserved");
        if (newReserved < 0L) {
            throw new AccountingException(AccountingException.ErrorCode.HOLD_EXCEEDED, "Reserved balance underflow on capture");
        }

        // A rejected posting must not consume any part of the reservation,
        // even if a caller catches the error and commits unrelated work.
        java.sql.Savepoint beforeCapture;
        try {
            beforeCapture = conn.setSavepoint();
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "create capture savepoint");
        }
        try {
            HoldRecord updatedHold = updateHold(
                conn, run, holdId, newCaptured, newReleased, newState,
                basePostingRequest.actor(), basePostingRequest.correlation()
            );
            updatePositionReserved(conn, run, holdAccountId, newReserved, basePostingRequest.actor(), basePostingRequest.correlation());

            // Reflect the reduced reservation in our in-memory locked snapshot before posting.
            AccountPosition updatedHoldPos = new AccountPosition(
                holdPos.run(), holdPos.accountId(), holdPos.book(), holdPos.currency(),
                holdPos.booked(), newReserved, holdPos.overdraftLimit(), holdPos.overdraftUtilized(),
                holdPos.facilityId(), holdPos.lastSeq(), holdPos.version() + 1, holdPos.updatedAt()
            );
            lockedPositions.put(holdAccountId, updatedHoldPos);

            PostingRequest effectiveRequest = basePostingRequest;
            if (autoOverdraftDraw) {
                if (netDepositDebit > 0L && updatedHoldPos.booked() < netDepositDebit) {
                    long shortfall = MoneyMath.subtractExact(netDepositDebit, updatedHoldPos.booked(), "overdraft shortfall");
                    if (updatedHoldPos.facilityId() == null || updatedHoldPos.overdraftLimit() == 0L) {
                        throw new AccountingException(
                            AccountingException.ErrorCode.INSUFFICIENT_FUNDS,
                            "Insufficient deposit balance and no overdraft facility for hold capture"
                        );
                    }
                    if (shortfall > updatedHoldPos.unusedOverdraft()) {
                        throw new AccountingException(
                            AccountingException.ErrorCode.OVERDRAFT_EXCEEDED,
                            "Overdraft shortfall " + shortfall + " exceeds unused capacity " + updatedHoldPos.unusedOverdraft()
                        );
                    }
                    List<PostingLine> augmented = new ArrayList<>(basePostingRequest.lines().size() + 2);
                    augmented.add(PostingLine.forGl(
                        "1220", Book.CONV, overdraftBranchId, Side.D, shortfall, LineDetailRef.facility(updatedHoldPos.facilityId())
                    ));
                    augmented.add(PostingLine.forAccount(
                        "2010", Book.CONV, overdraftBranchId, holdAccountId, Side.C, shortfall
                    ));
                    augmented.addAll(basePostingRequest.lines());
                    effectiveRequest = new PostingRequest(
                        basePostingRequest.run(), basePostingRequest.effect(), basePostingRequest.kind(),
                        basePostingRequest.rule(), basePostingRequest.periodId(), basePostingRequest.revisionId(),
                        basePostingRequest.originalJournalId(), basePostingRequest.valueDate(),
                        basePostingRequest.postedAt(), basePostingRequest.sourceRef(), basePostingRequest.currency(),
                        basePostingRequest.actor(), basePostingRequest.correlation(), augmented
                    );
                }
            }

            PostingResult posting = LedgerService.postInternal(conn, effectiveRequest, baseDigest, lockedPositions);
            conn.releaseSavepoint(beforeCapture);
            return new HoldRecord.CaptureResult(updatedHold, posting);
        } catch (RuntimeException | SQLException failure) {
            try {
                conn.rollback(beforeCapture);
                conn.releaseSavepoint(beforeCapture);
            } catch (SQLException rollback) {
                rollback.addSuppressed(failure);
                throw AccountingException.fromSql(rollback, "rollback capture");
            }
            if (failure instanceof RuntimeException original) throw original;
            throw AccountingException.fromSql((SQLException) failure, "release capture savepoint");
        }
    }

    /**
     * Releases unused hold amount (partial or full remaining). Frees only up to remaining unused amount.
     */
    public static HoldRecord releaseHold(
        Connection conn,
        UUID run,
        UUID holdId,
        long releaseAmount,
        UUID actor,
        UUID correlation
    ) {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(holdId, "holdId");
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(correlation, "correlation");
        ChartCatalog.requireActiveTransaction(conn);
        MoneyMath.requirePositive(releaseAmount, "releaseAmount");

        UUID accountId = findHoldAccountId(conn, run, holdId)
            .orElseThrow(() -> new AccountingException(AccountingException.ErrorCode.HOLD_NOT_FOUND, "Unknown hold " + holdId));
        AccountPosition pos = PositionService.lockPositionsInOrder(conn, run, List.of(accountId)).get(accountId);
        HoldRecord hold = lockHoldExclusive(conn, run, holdId);

        if (hold.state() != HoldState.ACTIVE) {
            throw new AccountingException(
                AccountingException.ErrorCode.HOLD_NOT_ACTIVE,
                "Hold " + holdId + " is not ACTIVE (state=" + hold.state() + ")"
            );
        }
        long remaining = hold.remaining();
        if (releaseAmount > remaining) {
            throw new AccountingException(
                AccountingException.ErrorCode.HOLD_EXCEEDED,
                "Release amount " + releaseAmount + " exceeds unused remainder " + remaining
            );
        }

        long newReleased = MoneyMath.addExact(hold.released(), releaseAmount, "newReleased");
        HoldState newState = (MoneyMath.addExact(hold.captured(), newReleased, "consumed") == hold.original())
            ? HoldState.RELEASED
            : HoldState.ACTIVE;
        HoldRecord updated = updateHold(conn, run, holdId, hold.captured(), newReleased, newState, actor, correlation);

        long newReserved = MoneyMath.subtractExact(pos.reserved(), releaseAmount, "newReserved");
        updatePositionReserved(conn, run, accountId, newReserved, actor, correlation);
        return updated;
    }

    /**
     * Expires an ACTIVE hold whose expiry instant has been reached, freeing only its unused remainder.
     */
    public static HoldRecord expireHold(
        Connection conn,
        UUID run,
        UUID holdId,
        Instant now,
        UUID actor,
        UUID correlation
    ) {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(holdId, "holdId");
        Objects.requireNonNull(now, "now");
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(correlation, "correlation");
        ChartCatalog.requireActiveTransaction(conn);

        UUID accountId = findHoldAccountId(conn, run, holdId)
            .orElseThrow(() -> new AccountingException(AccountingException.ErrorCode.HOLD_NOT_FOUND, "Unknown hold " + holdId));
        AccountPosition pos = PositionService.lockPositionsInOrder(conn, run, List.of(accountId)).get(accountId);
        HoldRecord hold = lockHoldExclusive(conn, run, holdId);

        if (hold.state() != HoldState.ACTIVE) {
            throw new AccountingException(
                AccountingException.ErrorCode.HOLD_NOT_ACTIVE,
                "Hold " + holdId + " is not ACTIVE (state=" + hold.state() + ")"
            );
        }
        if (now.isBefore(hold.expires())) {
            throw new AccountingException(
                AccountingException.ErrorCode.INVALID_REQUEST,
                "Hold " + holdId + " has not reached expiry " + hold.expires()
            );
        }

        long remaining = hold.remaining();
        long newReleased = MoneyMath.addExact(hold.released(), remaining, "newReleased");
        HoldRecord updated = updateHold(conn, run, holdId, hold.captured(), newReleased, HoldState.EXPIRED, actor, correlation);
        long newReserved = MoneyMath.subtractExact(pos.reserved(), remaining, "newReserved");
        updatePositionReserved(conn, run, accountId, newReserved, actor, correlation);
        return updated;
    }

    public static Optional<HoldRecord> getHold(Connection conn, UUID run, UUID holdId) {
        String sql = """
            SELECT id, run, account, instruction, original, captured, released, expires, state, version, updated_at
            FROM accounts.hold
            WHERE run = ? AND id = ?
            """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, run);
            ps.setObject(2, holdId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapHold(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "getHold");
        }
    }

    private static Optional<HoldRecord> findHoldByInstruction(Connection conn, UUID run, UUID accountId, UUID instructionId) {
        String sql = """
            SELECT id, run, account, instruction, original, captured, released, expires, state, version, updated_at
            FROM accounts.hold
            WHERE run = ? AND account = ? AND instruction = ?
            """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, run);
            ps.setObject(2, accountId);
            ps.setObject(3, instructionId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapHold(rs)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "findHoldByInstruction");
        }
    }

    private static Optional<UUID> findHoldAccountId(Connection conn, UUID run, UUID holdId) {
        String sql = "SELECT account FROM accounts.hold WHERE run = ? AND id = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, run);
            ps.setObject(2, holdId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(rs.getObject("account", UUID.class)) : Optional.empty();
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "findHoldAccountId");
        }
    }

    private static HoldRecord lockHoldExclusive(Connection conn, UUID run, UUID holdId) {
        String sql = """
            SELECT id, run, account, instruction, original, captured, released, expires, state, version, updated_at
            FROM accounts.hold
            WHERE run = ? AND id = ?
            FOR UPDATE
            """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, run);
            ps.setObject(2, holdId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new AccountingException(AccountingException.ErrorCode.HOLD_NOT_FOUND, "Unknown hold " + holdId);
                }
                return mapHold(rs);
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "lockHoldExclusive");
        }
    }

    private static HoldRecord updateHold(
        Connection conn,
        UUID run,
        UUID holdId,
        long captured,
        long released,
        HoldState state,
        UUID actor,
        UUID correlation
    ) {
        String sql = """
            UPDATE accounts.hold
            SET captured = ?, released = ?, state = ?, version = version + 1, updated_at = now(), actor = ?, correlation = ?
            WHERE run = ? AND id = ?
            RETURNING id, run, account, instruction, original, captured, released, expires, state, version, updated_at
            """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, captured);
            ps.setLong(2, released);
            ps.setString(3, state.name());
            ps.setObject(4, actor);
            ps.setObject(5, correlation);
            ps.setObject(6, run);
            ps.setObject(7, holdId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return mapHold(rs);
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "updateHold");
        }
    }

    private static void updatePositionReserved(
        Connection conn,
        UUID run,
        UUID accountId,
        long newReserved,
        UUID actor,
        UUID correlation
    ) {
        String sql = """
            UPDATE accounts.position
            SET reserved = ?, version = version + 1, updated_at = now(), actor = ?, correlation = ?
            WHERE run = ? AND account = ?
            """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, newReserved);
            ps.setObject(2, actor);
            ps.setObject(3, correlation);
            ps.setObject(4, run);
            ps.setObject(5, accountId);
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "updatePositionReserved");
        }
    }

    private static HoldRecord mapHold(ResultSet rs) throws SQLException {
        Timestamp updated = rs.getTimestamp("updated_at");
        return new HoldRecord(
            rs.getObject("id", UUID.class),
            rs.getObject("run", UUID.class),
            rs.getObject("account", UUID.class),
            rs.getObject("instruction", UUID.class),
            rs.getLong("original"),
            rs.getLong("captured"),
            rs.getLong("released"),
            rs.getTimestamp("expires").toInstant(),
            HoldState.valueOf(rs.getString("state")),
            rs.getLong("version"),
            updated == null ? null : updated.toInstant()
        );
    }
}
