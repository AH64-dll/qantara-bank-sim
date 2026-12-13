package bank.accounting;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Sole journal posting interface (LEDGER.md).
 * Participates in caller's JDBC transaction; never commits, rolls back or closes caller Connection.
 */
public final class LedgerService {

    private LedgerService() {}

    public static UUID deterministicJournalId(UUID run, String effect) {
        String key = "journal:" + run + ":" + effect;
        return UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Posts an atomic, balanced, immutable journal inside caller's transaction.
     * Deterministic and idempotent on (run, effect): retries with identical economic payload
     * return the existing PostingResult with idempotentReplay=true; conflicting payloads throw EFFECT_CONFLICT.
     */
    public static PostingResult post(Connection conn, PostingRequest request) {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(request, "request");
        ChartCatalog.requireActiveTransaction(conn);

        String digest = request.canonicalDigest();
        return postInternal(conn, request, digest, null);
    }

    /**
     * Posts a customer debit/payment using J07 atomic overdraft shortfall draw (1220 -> 2010)
     * when booked deposits alone are insufficient but approved unused overdraft capacity covers the shortfall.
     * Checks idempotency on baseRequest.effect() before computing shortfall so post-commit retries replay cleanly.
     */
    public static PostingResult postWithOverdraftDraw(
        Connection conn,
        PostingRequest baseRequest,
        UUID debitAccountId,
        UUID overdraftBranchId
    ) {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(baseRequest, "baseRequest");
        Objects.requireNonNull(debitAccountId, "debitAccountId");
        Objects.requireNonNull(overdraftBranchId, "overdraftBranchId");
        ChartCatalog.requireActiveTransaction(conn);

        String baseDigest = MoneyMath.sha256Hex("draw:v1|" + debitAccountId + "|" + overdraftBranchId
                + "|" + baseRequest.canonicalDigest());
        acquireEffectLock(conn, baseRequest.run(), baseRequest.effect());
        Optional<PostingResult> replay = findExistingJournal(conn, baseRequest.run(), baseRequest.effect(), baseDigest);
        if (replay.isPresent()) {
            return replay.get();
        }

        // Lock period (SHARE) and all affected positions in ascending account order before computing shortfall.
        PeriodService.lockPeriodShare(conn, baseRequest.run(), baseRequest.periodId());
        Set<UUID> accountsToLock = collectAffectedAccounts(conn, baseRequest);
        accountsToLock.add(debitAccountId);
        Map<UUID, AccountPosition> lockedPositions = PositionService.lockPositionsInOrder(conn, baseRequest.run(), accountsToLock);

        AccountPosition pos = lockedPositions.get(debitAccountId);
        if (pos == null) {
            throw new AccountingException(AccountingException.ErrorCode.POSITION_NOT_FOUND, "Unknown account position " + debitAccountId);
        }

        // Compute net customer deposit debit on debitAccountId in baseRequest.
        long netDepositDebit = 0L;
        for (PostingLine line : baseRequest.lines()) {
            if (debitAccountId.equals(line.accountId()) && ("2010".equals(line.glCode()) || "2020".equals(line.glCode()))) {
                if (!"2010".equals(line.glCode()) || line.book() != Book.CONV) {
                    throw new AccountingException(AccountingException.ErrorCode.INVALID_REQUEST, "Invalid overdraft account");
                }
                netDepositDebit = line.side() == Side.D
                    ? MoneyMath.addExact(netDepositDebit, line.amount(), "netDepositDebit")
                    : MoneyMath.subtractExact(netDepositDebit, line.amount(), "netDepositDebit");
            }
        }

        PostingRequest effectiveRequest = baseRequest;
        if (netDepositDebit > 0L && pos.booked() < netDepositDebit) {
            long shortfall = MoneyMath.subtractExact(netDepositDebit, pos.booked(), "overdraft shortfall");
            if (pos.facilityId() == null || pos.overdraftLimit() == 0L) {
                throw new AccountingException(
                    AccountingException.ErrorCode.INSUFFICIENT_FUNDS,
                    "Insufficient deposit balance and no overdraft facility for account " + debitAccountId
                );
            }
            if (shortfall > pos.unusedOverdraft()) {
                throw new AccountingException(
                    AccountingException.ErrorCode.OVERDRAFT_EXCEEDED,
                    "Overdraft shortfall " + shortfall + " exceeds unused capacity " + pos.unusedOverdraft()
                );
            }
            List<PostingLine> augmented = new ArrayList<>(baseRequest.lines().size() + 2);
            augmented.add(PostingLine.forGl(
                "1220", Book.CONV, overdraftBranchId, Side.D, shortfall, LineDetailRef.facility(pos.facilityId())
            ));
            augmented.add(PostingLine.forAccount(
                "2010", Book.CONV, overdraftBranchId, debitAccountId, Side.C, shortfall
            ));
            augmented.addAll(baseRequest.lines());
            effectiveRequest = new PostingRequest(
                baseRequest.run(),
                baseRequest.effect(),
                baseRequest.kind(),
                baseRequest.rule(),
                baseRequest.periodId(),
                baseRequest.revisionId(),
                baseRequest.originalJournalId(),
                baseRequest.valueDate(),
                baseRequest.postedAt(),
                baseRequest.sourceRef(),
                baseRequest.currency(),
                baseRequest.actor(),
                baseRequest.correlation(),
                augmented
            );
        }

        return postInternal(conn, effectiveRequest, baseDigest, lockedPositions);
    }

    static PostingResult postInternal(
        Connection conn,
        PostingRequest request,
        String payloadDigest,
        Map<UUID, AccountPosition> preLockedPositions
    ) {
        return postInternal(conn, request, payloadDigest, preLockedPositions, null);
    }

    private static PostingResult postInternal(
        Connection conn,
        PostingRequest request,
        String payloadDigest,
        Map<UUID, AccountPosition> preLockedPositions,
        UUID authorizedSettlementPairId
    ) {
        // 1. Validate pure structural invariants before touching DB rows.
        validateRequestStructure(request);

        // 2. Serialize on (run, effect) via transaction-scoped advisory lock and check idempotency.
        acquireEffectLock(conn, request.run(), request.effect());
        Optional<PostingResult> existing = findExistingJournal(conn, request.run(), request.effect(), payloadDigest);
        if (existing.isPresent()) {
            return existing.get();
        }

        // 3. Serialize concurrent reversals against the same original journal.
        if (request.kind() == JournalKind.REVERSAL) {
            acquireAdvisoryLock(conn, "rev:" + request.run() + ":" + request.originalJournalId());
        }

        // 4. Acquire shared period gate (FOR SHARE) and check period state.
        PeriodRecord period = PeriodService.lockPeriodShare(conn, request.run(), request.periodId());
        if (period.state() == PeriodState.SEALED) {
            throw new AccountingException(
                AccountingException.ErrorCode.PERIOD_CLOSED,
                "Cannot post to SEALED period " + period.businessDate()
            );
        }
        if (period.state() == PeriodState.CLOSING
            && request.kind() != JournalKind.CLOSE_ADJUSTMENT
            && request.kind() != JournalKind.YEAR_CLOSE) {
            throw new AccountingException(
                AccountingException.ErrorCode.PERIOD_CLOSED,
                "Period " + period.businessDate() + " is CLOSING; ordinary postings are frozen"
            );
        }

        // 5. Resolve active GL accounts on period.businessDate and validate chart rules & subsidiary details.
        List<ChartCatalog.GlAccount> resolvedGls = new ArrayList<>(request.lines().size());
        for (PostingLine line : request.lines()) {
            ChartCatalog.ChartRule rule = ChartCatalog.requireRule(line.glCode(), line.book());
            validateSubsidiaryDetail(line, rule);
            ChartCatalog.GlAccount gl = ChartCatalog.findActiveGlAccount(
                conn, request.run(), line.glCode(), line.book(), period.businessDate()
            ).orElseThrow(() -> new AccountingException(
                AccountingException.ErrorCode.CHART_INELIGIBLE,
                "No active GL account for code " + line.glCode() + " in book " + line.book() + " on " + period.businessDate()
            ));
            resolvedGls.add(gl);
        }

        // 6. Validate reversal eligibility against original journal.
        if (request.kind() == JournalKind.REVERSAL) {
            validateReversalCap(conn, request);
        }

        // 7. Lock all affected accounts.position rows in strict ascending account UUID order.
        Set<UUID> facilityIds = collectFacilitiesFrom1220(request);
        Map<UUID, UUID> facilityToAccount = PositionService.findAccountsByFacilities(conn, request.run(), facilityIds);
        Set<UUID> allAccounts = new HashSet<>();
        for (PostingLine line : request.lines()) {
            if (line.accountId() != null) {
                allAccounts.add(line.accountId());
            }
        }
        allAccounts.addAll(facilityToAccount.values());

        Map<UUID, AccountPosition> lockedPositions;
        if (preLockedPositions != null && preLockedPositions.keySet().containsAll(allAccounts)) {
            lockedPositions = preLockedPositions;
        } else {
            lockedPositions = PositionService.lockPositionsInOrder(conn, request.run(), allAccounts);
        }

        for (UUID acctId : allAccounts) {
            if (!lockedPositions.containsKey(acctId)) {
                throw new AccountingException(
                    AccountingException.ErrorCode.POSITION_NOT_FOUND,
                    "Missing account position for account " + acctId
                );
            }
        }

        // 7b. Serialize and enforce reciprocal pair single-use lifecycle after locking positions.
        validateAndLockReciprocalPairs(conn, request, authorizedSettlementPairId);

        // 8. Compute deltas, check book alignment, overdraft bounds, and availability; assign monotonic account_seq.
        Map<UUID, Long> bookedDeltas = new HashMap<>();
        Map<UUID, Long> overdraftDeltas = new HashMap<>();
        Map<UUID, Integer> nextSeqs = new HashMap<>();
        for (AccountPosition pos : lockedPositions.values()) {
            nextSeqs.put(pos.accountId(), pos.lastSeq());
        }

        Integer[] assignedAccountSeqs = new Integer[request.lines().size()];
        for (int i = 0; i < request.lines().size(); i++) {
            PostingLine line = request.lines().get(i);
            if (line.accountId() != null) {
                AccountPosition pos = lockedPositions.get(line.accountId());
                if (("2010".equals(line.glCode()) || "2020".equals(line.glCode())) && pos.book() != line.book()) {
                    throw new AccountingException(
                        AccountingException.ErrorCode.CHART_INELIGIBLE,
                        "Account " + line.accountId() + " belongs to book " + pos.book() + ", not " + line.book()
                    );
                }
                int seq = nextSeqs.get(line.accountId()) + 1;
                nextSeqs.put(line.accountId(), seq);
                assignedAccountSeqs[i] = seq;

                if ("2010".equals(line.glCode()) || "2020".equals(line.glCode())) {
                    long delta = line.side() == Side.C ? line.amount() : -line.amount();
                    bookedDeltas.merge(line.accountId(), delta, (a, b) -> MoneyMath.addExact(a, b, "bookedDelta"));
                }
            }
            if ("1220".equals(line.glCode())) {
                UUID facilityId = findContractDetail(line);
                if (facilityId != null && facilityToAccount.containsKey(facilityId)) {
                    UUID acctId = facilityToAccount.get(facilityId);
                    long delta = line.side() == Side.D ? line.amount() : -line.amount();
                    overdraftDeltas.merge(acctId, delta, (a, b) -> MoneyMath.addExact(a, b, "overdraftDelta"));
                }
            }
        }

        for (UUID acctId : allAccounts) {
            AccountPosition pos = lockedPositions.get(acctId);
            long newBooked = MoneyMath.addExact(pos.booked(), bookedDeltas.getOrDefault(acctId, 0L), "newBooked");
            long newOverdraft = MoneyMath.addExact(pos.overdraftUtilized(), overdraftDeltas.getOrDefault(acctId, 0L), "newOverdraft");

            if (newOverdraft < 0L) {
                throw new AccountingException(
                    AccountingException.ErrorCode.OVERDRAFT_EXCEEDED,
                    "Overdraft repayment exceeds utilized GL 1220 balance for account " + acctId
                );
            }
            if (newOverdraft > pos.overdraftLimit()) {
                throw new AccountingException(
                    AccountingException.ErrorCode.OVERDRAFT_EXCEEDED,
                    "Overdraft utilization " + newOverdraft + " exceeds ceiling " + pos.overdraftLimit() + " for account " + acctId
                );
            }
            if (newBooked < 0L) {
                throw new AccountingException(
                    AccountingException.ErrorCode.INSUFFICIENT_FUNDS,
                    "Insufficient deposit balance for account " + acctId + " (use J07 overdraft draw for facility headroom)"
                );
            }
            long newUnused = MoneyMath.subtractExact(pos.overdraftLimit(), newOverdraft, "newUnused");
            long newAvailable = MoneyMath.addExact(
                MoneyMath.subtractExact(newBooked, pos.reserved(), "newBooked - reserved"),
                newUnused,
                "newAvailable"
            );
            if (newAvailable < 0L) {
                throw new AccountingException(
                    AccountingException.ErrorCode.INSUFFICIENT_FUNDS,
                    "Insufficient available funds for account " + acctId
                );
            }
        }

        // 9-10. Wrap all ledger and position writes in a savepoint so any caught
        // Java or SQL failure leaves zero journal rows without matching positions.
        Savepoint beforeWrite;
        try {
            beforeWrite = conn.setSavepoint();
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "post.savepoint");
        }
        try {
            // 9. Insert immutable journal, lines, and line details.
            UUID journalId = deterministicJournalId(request.run(), request.effect());
            insertJournal(conn, journalId, request, payloadDigest);

            List<PostingResult.PostedLine> postedLines = new ArrayList<>(request.lines().size());
            for (int i = 0; i < request.lines().size(); i++) {
                int seq = i + 1;
                PostingLine line = request.lines().get(i);
                ChartCatalog.GlAccount gl = resolvedGls.get(i);
                Integer acctSeq = assignedAccountSeqs[i];
                insertLine(conn, request, journalId, seq, gl.id(), line, acctSeq);
                for (LineDetailRef detail : line.details()) {
                    insertLineDetail(conn, request, journalId, seq, detail);
                }
                postedLines.add(new PostingResult.PostedLine(
                    seq, gl.id(), line.glCode(), line.book(), line.branchId(),
                    line.accountId(), line.cashUnitId(), line.side(), line.amount(), acctSeq
                ));
            }

            // Check the actual persisted dimensions before changing any position.
            if (request.kind() == JournalKind.REVERSAL) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT ledger.verify_reversal(j) FROM ledger.journal j WHERE run = ? AND id = ?")) {
                    ps.setObject(1, request.run());
                    ps.setObject(2, journalId);
                    ps.execute();
                } catch (SQLException ex) {
                    throw AccountingException.fromSql(ex, "post.verifyReversal");
                }
                // A matched J03 reversal extinguishes only pairs referenced on 1120/2120 lines.
                for (UUID pair : request.lines().stream()
                        .filter(line -> isReciprocalGl(line.glCode()))
                        .flatMap(line -> line.details().stream())
                        .filter(detail -> detail.targetKind() == LineDetailRef.TargetKind.PAIR)
                        .map(LineDetailRef::targetId).distinct().sorted().toList()) {
                    try (var ps = conn.prepareStatement("""
                            UPDATE ledger.reciprocal_pair SET state='REVERSED', version=version+1,
                                updated_at=now(), actor=?, correlation=?
                            WHERE run=? AND id=? AND state='OPEN'
                            """)) {
                        ps.setObject(1, request.actor());
                        ps.setObject(2, request.correlation());
                        ps.setObject(3, request.run());
                        ps.setObject(4, pair);
                        if (ps.executeUpdate() != 1) {
                            throw new AccountingException(
                                AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                                "Reversal requires an open pair"
                            );
                        }
                    } catch (SQLException ex) {
                        throw AccountingException.fromSql(ex, "post.reversePair");
                    }
                }
            }

            // 10. Persist updated positions atomically in ascending account order.
            if (!allAccounts.isEmpty()) {
                String updatePosSql = """
                    UPDATE accounts.position
                    SET booked = ?, overdraft_utilized = ?, last_seq = ?,
                        version = version + 1, updated_at = now(), actor = ?, correlation = ?
                    WHERE run = ? AND account = ?
                    """;
                try (PreparedStatement ps = conn.prepareStatement(updatePosSql)) {
                    for (UUID acctId : lockedPositions.keySet()) {
                        if (!allAccounts.contains(acctId)) {
                            continue;
                        }
                        AccountPosition pos = lockedPositions.get(acctId);
                        long newBooked = MoneyMath.addExact(pos.booked(), bookedDeltas.getOrDefault(acctId, 0L), "newBooked");
                        long newOverdraft = MoneyMath.addExact(pos.overdraftUtilized(), overdraftDeltas.getOrDefault(acctId, 0L), "newOverdraft");
                        int newLastSeq = nextSeqs.get(acctId);
                        if (newBooked == pos.booked() && newOverdraft == pos.overdraftUtilized() && newLastSeq == pos.lastSeq()) {
                            continue;
                        }
                        ps.setLong(1, newBooked);
                        ps.setLong(2, newOverdraft);
                        ps.setInt(3, newLastSeq);
                        ps.setObject(4, request.actor());
                        ps.setObject(5, request.correlation());
                        ps.setObject(6, request.run());
                        ps.setObject(7, acctId);
                        if (ps.executeUpdate() != 1) {
                            throw new AccountingException(
                                AccountingException.ErrorCode.POSITION_NOT_FOUND,
                                "Missing account position during update for account " + acctId
                            );
                        }
                    }
                } catch (SQLException ex) {
                    throw AccountingException.fromSql(ex, "post.updatePositions");
                }
            }

            conn.releaseSavepoint(beforeWrite);
            return new PostingResult(
                journalId,
                request.effect(),
                request.periodId(),
                period.businessDate(),
                request.postedAt(),
                payloadDigest,
                false,
                List.copyOf(postedLines)
            );
        } catch (RuntimeException | SQLException | Error failure) {
            try {
                conn.rollback(beforeWrite);
                conn.releaseSavepoint(beforeWrite);
            } catch (SQLException rollbackEx) {
                failure.addSuppressed(rollbackEx);
            }
            if (failure instanceof RuntimeException re) {
                throw re;
            }
            if (failure instanceof Error err) {
                throw err;
            }
            throw AccountingException.fromSql((SQLException) failure, "post.releaseSavepoint");
        }
    }

    /**
     * Creates an immutable subsidiary evidence record (idempotent on run, kind, externalKey, versionNo).
     */
    public static UUID createEvidence(
        Connection conn,
        UUID run,
        String kind,
        String externalKey,
        int versionNo,
        String digest,
        String sourceScope,
        UUID actor,
        UUID correlation
    ) {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(run, "run");
        ChartCatalog.requireActiveTransaction(conn);

        UUID id = UUID.nameUUIDFromBytes(
            ("evidence:" + run + ":" + kind + ":" + externalKey + ":" + versionNo).getBytes(StandardCharsets.UTF_8)
        );
        String insertSql = """
            INSERT INTO ledger.evidence_item
                (run, id, kind, external_key, version_no, digest, source_scope, actor, correlation)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (run, kind, external_key, version_no) DO NOTHING
            """;
        try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
            ps.setObject(1, run);
            ps.setObject(2, id);
            ps.setString(3, kind);
            ps.setString(4, externalKey);
            ps.setInt(5, versionNo);
            ps.setString(6, digest);
            ps.setString(7, sourceScope);
            ps.setObject(8, actor);
            ps.setObject(9, correlation);
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "createEvidence.insert");
        }

        String selectSql = """
            SELECT id, digest
            FROM ledger.evidence_item
            WHERE run = ? AND kind = ? AND external_key = ? AND version_no = ?
            """;
        try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
            ps.setObject(1, run);
            ps.setString(2, kind);
            ps.setString(3, externalKey);
            ps.setInt(4, versionNo);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new SQLException("Concurrent evidence outside transaction snapshot", "40001");
                }
                String existingDigest = rs.getString("digest");
                if (!existingDigest.equals(digest)) {
                    throw new AccountingException(
                        AccountingException.ErrorCode.EFFECT_CONFLICT,
                        "Evidence item already exists with different digest"
                    );
                }
                return rs.getObject("id", UUID.class);
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "createEvidence.select");
        }
    }

    public static ReciprocalPairRecord createReciprocalPair(
        Connection conn,
        UUID run,
        UUID pairId,
        UUID instructionId,
        Book sourceBook,
        Book destinationBook,
        long amount,
        UUID originalPairId,
        UUID actor,
        UUID correlation
    ) {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(pairId, "pairId");
        Objects.requireNonNull(instructionId, "instructionId");
        Objects.requireNonNull(sourceBook, "sourceBook");
        Objects.requireNonNull(destinationBook, "destinationBook");
        ChartCatalog.requireActiveTransaction(conn);
        MoneyMath.requirePositive(amount, "reciprocalPair.amount");
        if (sourceBook == destinationBook) {
            throw new AccountingException(
                AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                "Reciprocal pair requires distinct source and destination books"
            );
        }

        String sql = """
            INSERT INTO ledger.reciprocal_pair
                (run, id, instruction, source_book, destination_book, amount, state, original, actor, correlation)
            VALUES (?, ?, ?, ?, ?, ?, 'OPEN', ?, ?, ?)
            RETURNING id, run, instruction, source_book, destination_book, amount, state, original, version
            """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, run);
            ps.setObject(2, pairId);
            ps.setObject(3, instructionId);
            ps.setString(4, sourceBook.name());
            ps.setString(5, destinationBook.name());
            ps.setLong(6, amount);
            ps.setObject(7, originalPairId);
            ps.setObject(8, actor);
            ps.setObject(9, correlation);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return mapReciprocalPair(rs);
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "createReciprocalPair");
        }
    }

    /**
     * Settles an OPEN reciprocal pair atomically with its 2120 -> 1100 and 1100 -> 1120 journal.
     */
    public static PostingResult settleReciprocalPair(
        Connection conn,
        UUID run,
        UUID pairId,
        PostingRequest settlementRequest
    ) {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(pairId, "pairId");
        Objects.requireNonNull(settlementRequest, "settlementRequest");
        ChartCatalog.requireActiveTransaction(conn);

        if (!run.equals(settlementRequest.run()) || settlementRequest.kind() != JournalKind.ORDINARY) {
            throw new AccountingException(AccountingException.ErrorCode.INVALID_REQUEST, "Invalid settlement scope");
        }
        String digest = MoneyMath.sha256Hex("settle:v1|" + pairId + "|" + settlementRequest.canonicalDigest());
        acquireEffectLock(conn, run, settlementRequest.effect());
        Optional<PostingResult> replay = findExistingJournal(conn, run, settlementRequest.effect(), digest);
        if (replay.isPresent()) {
            return replay.get();
        }

        // Follow canonical lock order: period (SHARE) -> positions (ASC) -> reciprocal_pair (FOR UPDATE).
        PeriodService.lockPeriodShare(conn, run, settlementRequest.periodId());
        Set<UUID> affectedAccounts = collectAffectedAccounts(conn, settlementRequest);
        Map<UUID, AccountPosition> lockedPositions = affectedAccounts.isEmpty()
            ? null
            : PositionService.lockPositionsInOrder(conn, run, affectedAccounts);

        ReciprocalPairRecord pair = lockReciprocalPair(conn, run, pairId);

        if (pair.state() != ReciprocalPairState.OPEN) {
            throw new AccountingException(
                AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                "Reciprocal pair " + pairId + " is not OPEN (state=" + pair.state() + ")"
            );
        }

        int payable = 0, receivable = 0;
        BigInteger net1100SourceCredit = BigInteger.ZERO;
        BigInteger net1100DestDebit = BigInteger.ZERO;
        for (PostingLine line : settlementRequest.lines()) {
            if (!isReciprocalGl(line.glCode())) {
                if (hasDetailKind(line, LineDetailRef.TargetKind.PAIR)) {
                    throw new AccountingException(
                        AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                        "Reciprocal pair detail is only permitted on GL 1120 or 2120 (found GL " + line.glCode() + ")"
                    );
                }
                if ("1100".equals(line.glCode())) {
                    BigInteger amt = BigInteger.valueOf(line.amount());
                    if (line.book() == pair.sourceBook()) {
                        net1100SourceCredit = line.side() == Side.C
                            ? net1100SourceCredit.add(amt)
                            : net1100SourceCredit.subtract(amt);
                    } else if (line.book() == pair.destinationBook()) {
                        net1100DestDebit = line.side() == Side.D
                            ? net1100DestDebit.add(amt)
                            : net1100DestDebit.subtract(amt);
                    }
                }
                continue;
            }
            UUID linePairId = requireSinglePairDetail(line);
            if (line.amount() != pair.amount() || !pairId.equals(linePairId)) {
                throw new AccountingException(AccountingException.ErrorCode.RECIPROCAL_MISMATCH, "Wrong pair or amount");
            }
            if ("2120".equals(line.glCode()) && line.side() == Side.D && line.book() == pair.sourceBook()) payable++;
            else if ("1120".equals(line.glCode()) && line.side() == Side.C && line.book() == pair.destinationBook()) receivable++;
            else throw new AccountingException(AccountingException.ErrorCode.RECIPROCAL_MISMATCH, "Wrong settlement direction");
        }
        if (payable != 1 || receivable != 1) {
            throw new AccountingException(AccountingException.ErrorCode.RECIPROCAL_MISMATCH, "Missing settlement legs");
        }
        BigInteger requiredAmount = BigInteger.valueOf(pair.amount());
        if (net1100SourceCredit.compareTo(requiredAmount) < 0 || net1100DestDebit.compareTo(requiredAmount) < 0) {
            throw new AccountingException(
                AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                "Reciprocal pair settlement requires net 1100 settlement legs in both books"
            );
        }

        Savepoint beforeSettle;
        try {
            beforeSettle = conn.setSavepoint();
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "settleReciprocalPair.savepoint");
        }
        try {
            PostingResult result = postInternal(conn, settlementRequest, digest, lockedPositions, pairId);

            String updateSql = """
                UPDATE ledger.reciprocal_pair
                SET state = 'SETTLED', version = version + 1, updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND id = ? AND state = 'OPEN'
                """;
            try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
                ps.setObject(1, settlementRequest.actor());
                ps.setObject(2, settlementRequest.correlation());
                ps.setObject(3, run);
                ps.setObject(4, pairId);
                if (ps.executeUpdate() != 1) {
                    throw new AccountingException(
                        AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                        "Reciprocal pair " + pairId + " is no longer OPEN for settlement"
                    );
                }
            } catch (SQLException ex) {
                throw AccountingException.fromSql(ex, "settleReciprocalPair.update");
            }
            conn.releaseSavepoint(beforeSettle);
            return result;
        } catch (RuntimeException | SQLException | Error failure) {
            try {
                conn.rollback(beforeSettle);
                conn.releaseSavepoint(beforeSettle);
            } catch (SQLException rollbackEx) {
                failure.addSuppressed(rollbackEx);
            }
            if (failure instanceof RuntimeException re) {
                throw re;
            }
            if (failure instanceof Error err) {
                throw err;
            }
            throw AccountingException.fromSql((SQLException) failure, "settleReciprocalPair.releaseSavepoint");
        }
    }

    /**
     * Computes exact trial balance for a single book through businessDate (inclusive) using BigInteger totals.
     */
    public static TrialBalance trialBalance(Connection conn, UUID run, Book book, LocalDate throughDate) {
        String sql = """
            SELECT
                g.code,
                r.name,
                g.normal_side,
                g.class,
                COALESCE(SUM(CASE WHEN l.side = 'D' THEN l.amount::numeric ELSE 0 END), 0) AS total_d,
                COALESCE(SUM(CASE WHEN l.side = 'C' THEN l.amount::numeric ELSE 0 END), 0) AS total_c
            FROM ledger.line l
            JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
            JOIN ledger.chart_rule r ON r.code = g.code
            JOIN ledger.journal j ON j.run = l.run AND j.id = l.journal
            JOIN ledger.period p ON p.run = j.run AND p.id = j.period
            WHERE l.run = ? AND l.book = ? AND p.business_date <= ?
            GROUP BY g.code, r.name, g.normal_side, g.class
            ORDER BY g.code ASC
            """;
        List<TrialBalance.Line> lines = new ArrayList<>();
        BigInteger grossD = BigInteger.ZERO;
        BigInteger grossC = BigInteger.ZERO;
        StringBuilder digestInput = new StringBuilder();
        digestInput.append("tb|").append(run).append('|').append(book.name()).append('|').append(throughDate);

        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, run);
            ps.setString(2, book.name());
            ps.setDate(3, Date.valueOf(throughDate));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String code = rs.getString("code");
                    String name = rs.getString("name");
                    Side normalSide = Side.valueOf(rs.getString("normal_side"));
                    GlClass glClass = GlClass.valueOf(rs.getString("class"));
                    BigInteger d = rs.getBigDecimal("total_d").toBigIntegerExact();
                    BigInteger c = rs.getBigDecimal("total_c").toBigIntegerExact();
                    BigInteger net = normalSide == Side.D ? d.subtract(c) : c.subtract(d);
                    grossD = grossD.add(d);
                    grossC = grossC.add(c);
                    lines.add(new TrialBalance.Line(code, name, normalSide, glClass, d, c, net));
                    digestInput.append('\n').append(code).append('|').append(d).append('|').append(c);
                }
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "trialBalance");
        }

        digestInput.append("\nTOTAL|").append(grossD).append('|').append(grossC);
        return new TrialBalance(run, book, throughDate, List.copyOf(lines), grossD, grossC, MoneyMath.sha256Hex(digestInput.toString()));
    }

    static String reciprocalReconciliationDigest(Connection conn, UUID run, LocalDate throughDate) {
        String sql = """
            SELECT
                g.code,
                l.book,
                COALESCE(SUM(CASE WHEN l.side = 'D' THEN l.amount::numeric ELSE -l.amount::numeric END), 0) AS net_debit
            FROM ledger.line l
            JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
            JOIN ledger.journal j ON j.run = l.run AND j.id = l.journal
            JOIN ledger.period p ON p.run = j.run AND p.id = j.period
            WHERE l.run = ? AND g.code IN ('1120', '2120') AND p.business_date <= ?
            GROUP BY g.code, l.book
            ORDER BY g.code, l.book
            """;
        BigInteger total1120NetDebit = BigInteger.ZERO;
        BigInteger total2120NetCredit = BigInteger.ZERO;
        StringBuilder sb = new StringBuilder("recip|").append(run).append('|').append(throughDate);
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, run);
            ps.setDate(2, Date.valueOf(throughDate));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String code = rs.getString("code");
                    String book = rs.getString("book");
                    BigInteger netDebit = rs.getBigDecimal("net_debit").toBigIntegerExact();
                    if ("1120".equals(code)) {
                        total1120NetDebit = total1120NetDebit.add(netDebit);
                    } else {
                        total2120NetCredit = total2120NetCredit.add(netDebit.negate());
                    }
                    sb.append('|').append(code).append(':').append(book).append('=').append(netDebit);
                }
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "reciprocalReconciliationDigest");
        }
        if (!total1120NetDebit.equals(total2120NetCredit)) {
            throw new AccountingException(
                AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                "Unmatched reciprocal balances across books: 1120=" + total1120NetDebit + " vs 2120=" + total2120NetCredit
            );
        }
        return MoneyMath.sha256Hex(sb.toString());
    }

    static void acquireEffectLock(Connection conn, UUID run, String effect) {
        acquireAdvisoryLock(conn, "effect:" + run + ":" + effect);
    }

    static void acquireAdvisoryLock(Connection conn, String key) {
        String sql = "SELECT pg_advisory_xact_lock(hashtextextended(?, 0))";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, key);
            ps.execute();
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "acquireAdvisoryLock");
        }
    }

    static Optional<PostingResult> findExistingJournal(
        Connection conn,
        UUID run,
        String effect,
        String expectedPayloadDigest
    ) {
        String sql = """
            SELECT j.id, j.effect, j.period, p.business_date, j.posted, j.payload_digest
            FROM ledger.journal j
            JOIN ledger.period p ON p.run = j.run AND p.id = j.period
            WHERE j.run = ? AND j.effect = ?
            """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, run);
            ps.setString(2, effect);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                String storedDigest = rs.getString("payload_digest");
                if (!storedDigest.equals(expectedPayloadDigest)) {
                    throw new AccountingException(
                        AccountingException.ErrorCode.EFFECT_CONFLICT,
                        "Effect " + effect + " already committed with a different economic payload"
                    );
                }
                UUID journalId = rs.getObject("id", UUID.class);
                UUID periodId = rs.getObject("period", UUID.class);
                LocalDate businessDate = rs.getDate("business_date").toLocalDate();
                java.time.Instant postedAt = rs.getTimestamp("posted").toInstant();
                List<PostingResult.PostedLine> lines = loadPostedLines(conn, run, journalId);
                return Optional.of(new PostingResult(
                    journalId, effect, periodId, businessDate, postedAt, storedDigest, true, lines
                ));
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "findExistingJournal");
        }
    }

    private static List<PostingResult.PostedLine> loadPostedLines(Connection conn, UUID run, UUID journalId) throws SQLException {
        String sql = """
            SELECT l.seq, l.gl, g.code, l.book, l.branch, l.account, l.cash_unit, l.side, l.amount, l.account_seq
            FROM ledger.line l
            JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
            WHERE l.run = ? AND l.journal = ?
            ORDER BY l.seq ASC
            """;
        List<PostingResult.PostedLine> lines = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, run);
            ps.setObject(2, journalId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    int rawSeq = rs.getInt("account_seq");
                    Integer acctSeq = rs.wasNull() ? null : rawSeq;
                    lines.add(new PostingResult.PostedLine(
                        rs.getInt("seq"),
                        rs.getObject("gl", UUID.class),
                        rs.getString("code"),
                        Book.valueOf(rs.getString("book")),
                        rs.getObject("branch", UUID.class),
                        rs.getObject("account", UUID.class),
                        rs.getObject("cash_unit", UUID.class),
                        Side.valueOf(rs.getString("side")),
                        rs.getLong("amount"),
                        acctSeq
                    ));
                }
            }
        }
        return List.copyOf(lines);
    }

    private static void validateRequestStructure(PostingRequest request) {
        if (request.lines().size() < 2) {
            throw new AccountingException(
                AccountingException.ErrorCode.INVALID_REQUEST,
                "Journal requires at least two lines"
            );
        }
        Map<Book, BigInteger> debitsByBook = new EnumMap<>(Book.class);
        Map<Book, BigInteger> creditsByBook = new EnumMap<>(Book.class);
        for (PostingLine line : request.lines()) {
            BigInteger amt = BigInteger.valueOf(line.amount());
            if (line.side() == Side.D) {
                debitsByBook.merge(line.book(), amt, BigInteger::add);
                creditsByBook.putIfAbsent(line.book(), BigInteger.ZERO);
            } else {
                creditsByBook.merge(line.book(), amt, BigInteger::add);
                debitsByBook.putIfAbsent(line.book(), BigInteger.ZERO);
            }
        }
        for (Book book : debitsByBook.keySet()) {
            BigInteger d = debitsByBook.get(book);
            BigInteger c = creditsByBook.get(book);
            if (!d.equals(c)) {
                throw new AccountingException(
                    AccountingException.ErrorCode.UNBALANCED_BOOK,
                    "Book " + book + " is unbalanced: debits=" + d + " credits=" + c
                );
            }
        }
    }

    private static void validateSubsidiaryDetail(PostingLine line, ChartCatalog.ChartRule rule) {
        boolean satisfied = switch (rule.requiredDetailKind()) {
            case ACCOUNT -> line.accountId() != null;
            case CASH_UNIT -> line.cashUnitId() != null;
            case RECIPROCAL_PAIR -> hasDetailKind(line, LineDetailRef.TargetKind.PAIR);
            case CONTRACT -> hasDetailKind(line, LineDetailRef.TargetKind.CONTRACT);
            case ASSET -> hasDetailKind(line, LineDetailRef.TargetKind.ASSET);
            case CASE -> hasDetailKind(line, LineDetailRef.TargetKind.CASE);
            case INSTRUCTION -> hasDetailKind(line, LineDetailRef.TargetKind.INSTRUCTION);
            case INSTRUCTION_OR_CASE -> hasDetailKind(line, LineDetailRef.TargetKind.INSTRUCTION)
                || hasDetailKind(line, LineDetailRef.TargetKind.CASE);
            case EVIDENCE -> hasDetailKind(line, LineDetailRef.TargetKind.EVIDENCE);
        };
        if (!satisfied) {
            throw new AccountingException(
                AccountingException.ErrorCode.MISSING_SUBSIDIARY_DETAIL,
                "GL " + line.glCode() + " requires subsidiary detail " + rule.requiredDetailKind()
            );
        }
        int pairCount = 0;
        for (LineDetailRef ref : line.details()) {
            if (ref.targetKind() == LineDetailRef.TargetKind.PAIR) {
                pairCount++;
            }
        }
        if (pairCount > 0 && !isReciprocalGl(line.glCode())) {
            throw new AccountingException(
                AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                "Reciprocal pair detail is only permitted on GL 1120 or 2120 (found GL " + line.glCode() + ")"
            );
        }
        if (pairCount > 1) {
            throw new AccountingException(
                AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                "Reciprocal pair detail may appear at most once per line on GL " + line.glCode()
            );
        }
    }

    private static boolean isReciprocalGl(String glCode) {
        return "1120".equals(glCode) || "2120".equals(glCode);
    }

    private static UUID requireSinglePairDetail(PostingLine line) {
        UUID found = null;
        for (LineDetailRef ref : line.details()) {
            if (ref.targetKind() == LineDetailRef.TargetKind.PAIR) {
                if (found != null) {
                    throw new AccountingException(
                        AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                        "Reciprocal pair detail may appear at most once per line on GL " + line.glCode()
                    );
                }
                found = ref.targetId();
            }
        }
        if (found == null) {
            throw new AccountingException(
                AccountingException.ErrorCode.MISSING_SUBSIDIARY_DETAIL,
                "GL " + line.glCode() + " requires subsidiary detail RECIPROCAL_PAIR"
            );
        }
        return found;
    }

    private static ReciprocalPairRecord lockReciprocalPair(Connection conn, UUID run, UUID pairId) {
        String lockSql = """
            SELECT id, run, instruction, source_book, destination_book, amount, state, original, version
            FROM ledger.reciprocal_pair
            WHERE run = ? AND id = ?
            FOR UPDATE
            """;
        try (PreparedStatement ps = conn.prepareStatement(lockSql)) {
            ps.setObject(1, run);
            ps.setObject(2, pairId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new AccountingException(
                        AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                        "Unknown reciprocal pair " + pairId
                    );
                }
                return mapReciprocalPair(rs);
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "lockReciprocalPair");
        }
    }

    private static void validateAndLockReciprocalPairs(
        Connection conn,
        PostingRequest request,
        UUID authorizedSettlementPairId
    ) {
        TreeMap<UUID, List<PostingLine>> linesByPair = new TreeMap<>();
        for (PostingLine line : request.lines()) {
            if (!isReciprocalGl(line.glCode())) {
                continue;
            }
            UUID pairId = requireSinglePairDetail(line);
            linesByPair.computeIfAbsent(pairId, k -> new ArrayList<>()).add(line);
        }
        if (linesByPair.isEmpty()) {
            return;
        }
        if (request.kind() != JournalKind.ORDINARY && request.kind() != JournalKind.REVERSAL) {
            throw new AccountingException(
                AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                "Reciprocal pair postings require ORDINARY or REVERSAL journal kind"
            );
        }

        String usageSql = """
            SELECT
                COUNT(DISTINCT d.journal) AS total_journals,
                COUNT(DISTINCT d.journal) FILTER (
                    WHERE g.code = '2120' AND l.book = ? AND l.side = 'C'
                ) AS open_2120,
                COUNT(DISTINCT d.journal) FILTER (
                    WHERE g.code = '1120' AND l.book = ? AND l.side = 'D'
                ) AS open_1120,
                COUNT(DISTINCT d.journal) FILTER (
                    WHERE g.code = '2120' AND l.book = ? AND l.side = 'D'
                ) AS clear_2120,
                COUNT(DISTINCT d.journal) FILTER (
                    WHERE g.code = '1120' AND l.book = ? AND l.side = 'C'
                ) AS clear_1120
            FROM ledger.line_detail d
            JOIN ledger.line l ON l.run = d.run AND l.journal = d.journal AND l.seq = d.seq
            JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
            WHERE d.run = ? AND d.pair = ?
            """;

        for (Map.Entry<UUID, List<PostingLine>> entry : linesByPair.entrySet()) {
            UUID pairId = entry.getKey();
            ReciprocalPairRecord pair = lockReciprocalPair(conn, request.run(), pairId);
            if (pair.state() != ReciprocalPairState.OPEN) {
                throw new AccountingException(
                    AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                    "Reciprocal pair " + pairId + " is not OPEN (state=" + pair.state() + ")"
                );
            }

            int open2120 = 0, open1120 = 0, clear2120 = 0, clear1120 = 0;
            for (PostingLine line : entry.getValue()) {
                if (line.amount() != pair.amount()) {
                    throw new AccountingException(
                        AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                        "Reciprocal pair " + pairId + " line amount " + line.amount() + " does not match pair amount " + pair.amount()
                    );
                }
                if ("2120".equals(line.glCode())) {
                    if (line.book() != pair.sourceBook()) {
                        throw new AccountingException(
                            AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                            "GL 2120 for reciprocal pair " + pairId + " must post to source book " + pair.sourceBook()
                        );
                    }
                    if (line.side() == Side.C) open2120++;
                    else clear2120++;
                } else {
                    if (line.book() != pair.destinationBook()) {
                        throw new AccountingException(
                            AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                            "GL 1120 for reciprocal pair " + pairId + " must post to destination book " + pair.destinationBook()
                        );
                    }
                    if (line.side() == Side.D) open1120++;
                    else clear1120++;
                }
            }

            if (open2120 > 1 || open1120 > 1 || clear2120 > 1 || clear1120 > 1
                || ((open2120 + open1120) > 0 && (clear2120 + clear1120) > 0)) {
                throw new AccountingException(
                    AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                    "Reciprocal pair " + pairId + " has duplicate or conflicting 2120/1120 legs"
                );
            }

            boolean isOpening = (open2120 + open1120) > 0;
            boolean isClearing = (clear2120 + clear1120) > 0;

            int existingTotal;
            int existingOpen2120;
            int existingOpen1120;
            int existingClear2120;
            int existingClear1120;
            try (PreparedStatement ps = conn.prepareStatement(usageSql)) {
                ps.setString(1, pair.sourceBook().name());
                ps.setString(2, pair.destinationBook().name());
                ps.setString(3, pair.sourceBook().name());
                ps.setString(4, pair.destinationBook().name());
                ps.setObject(5, request.run());
                ps.setObject(6, pairId);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    existingTotal = rs.getInt("total_journals");
                    existingOpen2120 = rs.getInt("open_2120");
                    existingOpen1120 = rs.getInt("open_1120");
                    existingClear2120 = rs.getInt("clear_2120");
                    existingClear1120 = rs.getInt("clear_1120");
                }
            } catch (SQLException ex) {
                throw AccountingException.fromSql(ex, "validateAndLockReciprocalPairs.usage");
            }

            if (isOpening) {
                if (request.kind() != JournalKind.ORDINARY || pairId.equals(authorizedSettlementPairId)) {
                    throw new AccountingException(
                        AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                        "Opening legs for reciprocal pair " + pairId + " require an ordinary J03 posting"
                    );
                }
                if (existingTotal != 0) {
                    throw new AccountingException(
                        AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                        "Reciprocal pair " + pairId + " has already been opened and cannot be reused"
                    );
                }
            } else if (isClearing) {
                if (request.kind() == JournalKind.ORDINARY && !pairId.equals(authorizedSettlementPairId)) {
                    throw new AccountingException(
                        AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                        "Ordinary clearing of reciprocal pair " + pairId + " requires settleReciprocalPair with 1100 settlement"
                    );
                }
                if (clear2120 != 1 || clear1120 != 1) {
                    throw new AccountingException(
                        AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                        "Clearing reciprocal pair " + pairId + " requires matched 2120 D and 1120 C legs"
                    );
                }
                if (existingTotal != 1 || existingOpen2120 != 1 || existingOpen1120 != 1
                    || existingClear2120 != 0 || existingClear1120 != 0) {
                    throw new AccountingException(
                        AccountingException.ErrorCode.RECIPROCAL_MISMATCH,
                        "Reciprocal pair " + pairId + " requires a single open posting before clearing"
                    );
                }
            }
        }
    }

    private static boolean hasDetailKind(PostingLine line, LineDetailRef.TargetKind kind) {
        for (LineDetailRef ref : line.details()) {
            if (ref.targetKind() == kind) {
                return true;
            }
        }
        return false;
    }

    private static UUID findContractDetail(PostingLine line) {
        for (LineDetailRef ref : line.details()) {
            if (ref.targetKind() == LineDetailRef.TargetKind.CONTRACT) {
                return ref.targetId();
            }
        }
        return null;
    }

    private static Set<UUID> collectFacilitiesFrom1220(PostingRequest request) {
        Set<UUID> facilities = new HashSet<>();
        for (PostingLine line : request.lines()) {
            if ("1220".equals(line.glCode())) {
                UUID f = findContractDetail(line);
                if (f != null) {
                    facilities.add(f);
                }
            }
        }
        return facilities;
    }

    static Set<UUID> collectAffectedAccounts(Connection conn, PostingRequest request) {
        Set<UUID> accounts = new HashSet<>();
        for (PostingLine line : request.lines()) {
            if (line.accountId() != null) {
                accounts.add(line.accountId());
            }
        }
        Set<UUID> facilities = collectFacilitiesFrom1220(request);
        if (!facilities.isEmpty()) {
            accounts.addAll(PositionService.findAccountsByFacilities(conn, request.run(), facilities).values());
        }
        return accounts;
    }

    private static void validateReversalCap(Connection conn, PostingRequest request) {
        Map<Book, BigInteger> origByBook = new EnumMap<>(Book.class);
        String origSql = """
            SELECT book, COALESCE(SUM(amount::numeric), 0) AS total_d
            FROM ledger.line
            WHERE run = ? AND journal = ? AND side = 'D'
            GROUP BY book
            """;
        try (PreparedStatement ps = conn.prepareStatement(origSql)) {
            ps.setObject(1, request.run());
            ps.setObject(2, request.originalJournalId());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    origByBook.put(Book.valueOf(rs.getString("book")), rs.getBigDecimal("total_d").toBigIntegerExact());
                }
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "validateReversalCap.orig");
        }
        if (origByBook.isEmpty()) {
            throw new AccountingException(
                AccountingException.ErrorCode.INVALID_REQUEST,
                "Original journal " + request.originalJournalId() + " not found"
            );
        }

        Map<Book, BigInteger> priorRevByBook = new EnumMap<>(Book.class);
        String revSql = """
            SELECT l.book, COALESCE(SUM(l.amount::numeric), 0) AS total_d
            FROM ledger.journal j
            JOIN ledger.line l ON l.run = j.run AND l.journal = j.id
            WHERE j.run = ? AND j.original = ? AND j.kind = 'REVERSAL' AND l.side = 'D'
            GROUP BY l.book
            """;
        try (PreparedStatement ps = conn.prepareStatement(revSql)) {
            ps.setObject(1, request.run());
            ps.setObject(2, request.originalJournalId());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    priorRevByBook.put(Book.valueOf(rs.getString("book")), rs.getBigDecimal("total_d").toBigIntegerExact());
                }
            }
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "validateReversalCap.prior");
        }

        Map<Book, BigInteger> newRevByBook = new EnumMap<>(Book.class);
        for (PostingLine line : request.lines()) {
            if (line.side() == Side.D) {
                newRevByBook.merge(line.book(), BigInteger.valueOf(line.amount()), BigInteger::add);
            }
        }
        for (Map.Entry<Book, BigInteger> entry : newRevByBook.entrySet()) {
            Book book = entry.getKey();
            BigInteger orig = origByBook.getOrDefault(book, BigInteger.ZERO);
            BigInteger cumulative = priorRevByBook.getOrDefault(book, BigInteger.ZERO).add(entry.getValue());
            if (cumulative.compareTo(orig) > 0) {
                throw new AccountingException(
                    AccountingException.ErrorCode.REVERSAL_EXCEEDED,
                    "Cumulative reversal " + cumulative + " exceeds original amount " + orig + " in book " + book
                );
            }
        }
    }

    private static void insertJournal(Connection conn, UUID journalId, PostingRequest request, String payloadDigest) {
        String sql = """
            INSERT INTO ledger.journal
                (run, id, effect, payload_digest, kind, rule, period, revision, original, value_date, posted, source_ref, currency, actor, correlation)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, request.run());
            ps.setObject(2, journalId);
            ps.setString(3, request.effect());
            ps.setString(4, payloadDigest);
            ps.setString(5, request.kind().name());
            ps.setString(6, request.rule());
            ps.setObject(7, request.periodId());
            ps.setObject(8, request.revisionId());
            ps.setObject(9, request.originalJournalId());
            ps.setDate(10, Date.valueOf(request.valueDate()));
            ps.setTimestamp(11, Timestamp.from(request.postedAt()));
            ps.setString(12, request.sourceRef());
            ps.setString(13, request.currency());
            ps.setObject(14, request.actor());
            ps.setObject(15, request.correlation());
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "insertJournal");
        }
    }

    private static void insertLine(
        Connection conn,
        PostingRequest request,
        UUID journalId,
        int seq,
        UUID glId,
        PostingLine line,
        Integer accountSeq
    ) {
        String sql = """
            INSERT INTO ledger.line
                (run, journal, seq, gl, book, branch, servicing_branch, account, cash_unit, side, amount, account_seq, actor, correlation)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, request.run());
            ps.setObject(2, journalId);
            ps.setInt(3, seq);
            ps.setObject(4, glId);
            ps.setString(5, line.book().name());
            ps.setObject(6, line.branchId());
            ps.setObject(7, line.servicingBranchId());
            ps.setObject(8, line.accountId());
            ps.setObject(9, line.cashUnitId());
            ps.setString(10, line.side().name());
            ps.setLong(11, line.amount());
            if (accountSeq == null) {
                ps.setNull(12, Types.INTEGER);
            } else {
                ps.setInt(12, accountSeq);
            }
            ps.setObject(13, request.actor());
            ps.setObject(14, request.correlation());
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "insertLine");
        }
    }

    private static void insertLineDetail(
        Connection conn,
        PostingRequest request,
        UUID journalId,
        int seq,
        LineDetailRef detail
    ) {
        String sql = """
            INSERT INTO ledger.line_detail
                (run, journal, seq, role, pair, contract, asset, case_id, instruction, evidence, actor, correlation)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, request.run());
            ps.setObject(2, journalId);
            ps.setInt(3, seq);
            ps.setString(4, detail.role());
            ps.setObject(5, detail.targetKind() == LineDetailRef.TargetKind.PAIR ? detail.targetId() : null);
            ps.setObject(6, detail.targetKind() == LineDetailRef.TargetKind.CONTRACT ? detail.targetId() : null);
            ps.setObject(7, detail.targetKind() == LineDetailRef.TargetKind.ASSET ? detail.targetId() : null);
            ps.setObject(8, detail.targetKind() == LineDetailRef.TargetKind.CASE ? detail.targetId() : null);
            ps.setObject(9, detail.targetKind() == LineDetailRef.TargetKind.INSTRUCTION ? detail.targetId() : null);
            ps.setObject(10, detail.targetKind() == LineDetailRef.TargetKind.EVIDENCE ? detail.targetId() : null);
            ps.setObject(11, request.actor());
            ps.setObject(12, request.correlation());
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw AccountingException.fromSql(ex, "insertLineDetail");
        }
    }

    private static ReciprocalPairRecord mapReciprocalPair(ResultSet rs) throws SQLException {
        return new ReciprocalPairRecord(
            rs.getObject("id", UUID.class),
            rs.getObject("run", UUID.class),
            rs.getObject("instruction", UUID.class),
            Book.valueOf(rs.getString("source_book")),
            Book.valueOf(rs.getString("destination_book")),
            rs.getLong("amount"),
            ReciprocalPairState.valueOf(rs.getString("state")),
            rs.getObject("original", UUID.class),
            rs.getLong("version")
        );
    }
}
