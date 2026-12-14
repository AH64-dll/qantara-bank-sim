package bank.payments.day;

import bank.accounting.Book;
import bank.contracts.PaymentPosted;
import bank.payments.day.PaymentModels.CashCountView;
import bank.payments.day.PaymentModels.CashUnitKind;
import bank.payments.day.PaymentModels.CashUnitState;
import bank.payments.day.PaymentModels.CashUnitView;
import bank.payments.day.PaymentModels.InstructionKind;
import bank.payments.day.PaymentModels.InstructionState;
import bank.payments.day.PaymentModels.OutboxEventView;
import bank.payments.day.PaymentModels.TransitionView;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Package-private JDBC repository for payments.* tables and integration.outbox.
 * All operations participate in caller's active JDBC transaction and enforce run scoping.
 */
final class PaymentRepository {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    record InstructionRow(
            UUID id,
            InstructionKind kind,
            UUID initiatingParty,
            String initiatingPartyKind,
            String clientInstructionId,
            String creationHash,
            UUID makerActorId,
            InstructionState state,
            int currentRevision,
            UUID parentInstructionId,
            UUID postedJournalId,
            long version) {}

    record RevisionRow(
            UUID id,
            UUID instructionId,
            int revision,
            UUID sourceAccountId,
            UUID targetAccountId,
            UUID cashUnitId,
            UUID branchId,
            UUID originalJournalId,
            long totalPiastres,
            String currency,
            String digest,
            String policy,
            String reason,
            Instant submittedAt) {}

    record PayrollItemRow(
            UUID id,
            UUID revisionId,
            String itemKey,
            UUID destinationAccountId,
            long amountPiastres,
            String state,
            String effect,
            UUID journalId,
            String failureCode) {}

    void acquireIntentLock(
            Connection conn, UUID runId, UUID initiatingParty, InstructionKind kind, String clientInstructionId)
            throws SQLException {
        String key = "intent:" + runId + ":" + initiatingParty + ":" + kind.name() + ":" + clientInstructionId;
        try (PreparedStatement ps = conn.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended(?, 83))")) {
            ps.setString(1, key);
            ps.execute();
        }
    }

    // ---- Cash Units & Counts ----

    CashUnitView insertCashUnit(
            Connection conn,
            UUID runId,
            UUID id,
            UUID branchId,
            CashUnitKind kind,
            String code,
            Book book,
            UUID custodianActorId,
            UUID actorId,
            UUID correlationId) throws SQLException {
        String sql = """
                INSERT INTO payments.cash_unit
                    (run, id, branch, kind, code, book, custodian, state, balance, actor, correlation)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'OPEN', 0, ?, ?)
                RETURNING id, branch, kind, code, book, custodian, state, balance, version
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, id);
            ps.setObject(3, branchId);
            ps.setString(4, kind.name());
            ps.setString(5, code);
            ps.setString(6, book.name());
            if (custodianActorId != null) {
                ps.setObject(7, custodianActorId);
            } else {
                ps.setNull(7, Types.OTHER);
            }
            ps.setObject(8, actorId);
            ps.setObject(9, correlationId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return mapCashUnit(rs);
            }
        }
    }

    Optional<CashUnitView> findCashUnit(Connection conn, UUID runId, UUID cashUnitId, boolean forUpdate)
            throws SQLException {
        String sql = """
                SELECT id, branch, kind, code, book, custodian, state, balance, version
                FROM payments.cash_unit
                WHERE run = ? AND id = ?
                """ + (forUpdate ? " FOR UPDATE" : "");
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, cashUnitId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapCashUnit(rs)) : Optional.empty();
            }
        }
    }

    Optional<CashUnitView> findCashUnitByCode(Connection conn, UUID runId, UUID branchId, String code, Book book)
            throws SQLException {
        String sql = """
                SELECT id, branch, kind, code, book, custodian, state, balance, version
                FROM payments.cash_unit
                WHERE run = ? AND branch = ? AND code = ? AND book = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, branchId);
            ps.setString(3, code);
            ps.setString(4, book.name());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapCashUnit(rs)) : Optional.empty();
            }
        }
    }

    CashUnitView updateCashUnitBalance(
            Connection conn, UUID runId, UUID cashUnitId, long newBalance, UUID actorId, UUID correlationId)
            throws SQLException {
        String sql = """
                UPDATE payments.cash_unit
                SET balance = ?, version = version + 1, updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                RETURNING id, branch, kind, code, book, custodian, state, balance, version
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, newBalance);
            ps.setObject(2, actorId);
            ps.setObject(3, correlationId);
            ps.setObject(4, runId);
            ps.setObject(5, cashUnitId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return mapCashUnit(rs);
            }
        }
    }

    long computeLedgerCashUnitBalance(Connection conn, UUID runId, UUID cashUnitId) throws SQLException {
        String sql = """
                SELECT COALESCE(SUM(CASE WHEN l.side = 'D' THEN l.amount::numeric ELSE -l.amount::numeric END), 0)
                FROM ledger.line l
                JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
                WHERE l.run = ? AND l.cash_unit = ? AND g.code IN ('1010', '1020', '1030')
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, cashUnitId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getBigDecimal(1).longValueExact();
            }
        }
    }

    CashCountView insertCashCount(
            Connection conn,
            UUID runId,
            UUID id,
            UUID cashUnitId,
            LocalDate businessDate,
            int attempt,
            long expected,
            long counted,
            long variance,
            UUID counterPersonId,
            UUID discrepancyCaseId,
            String status,
            UUID actorId,
            UUID correlationId) throws SQLException {
        String sql = """
                INSERT INTO payments.cash_count
                    (run, id, unit, business_date, attempt, expected, counted, variance,
                     counter, reviewer, discrepancy_case, status, actor, correlation)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, ?, ?, ?)
                RETURNING id, unit, business_date, attempt, expected, counted, variance,
                          counter, reviewer, discrepancy_case, status, version
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, id);
            ps.setObject(3, cashUnitId);
            ps.setDate(4, Date.valueOf(businessDate));
            ps.setInt(5, attempt);
            ps.setLong(6, expected);
            ps.setLong(7, counted);
            ps.setLong(8, variance);
            ps.setObject(9, counterPersonId);
            if (discrepancyCaseId != null) {
                ps.setObject(10, discrepancyCaseId);
            } else {
                ps.setNull(10, Types.OTHER);
            }
            ps.setString(11, status);
            ps.setObject(12, actorId);
            ps.setObject(13, correlationId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return mapCashCount(rs);
            }
        }
    }

    Optional<CashCountView> findCashCount(Connection conn, UUID runId, UUID cashCountId, boolean forUpdate)
            throws SQLException {
        String sql = """
                SELECT id, unit, business_date, attempt, expected, counted, variance,
                       counter, reviewer, discrepancy_case, status, version
                FROM payments.cash_count
                WHERE run = ? AND id = ?
                """ + (forUpdate ? " FOR UPDATE" : "");
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, cashCountId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapCashCount(rs)) : Optional.empty();
            }
        }
    }

    CashCountView markCashCountReviewed(
            Connection conn, UUID runId, UUID cashCountId, UUID reviewerPersonId, UUID actorId, UUID correlationId,
            Instant reviewedAt, String note)
            throws SQLException {
        String sql = """
                UPDATE payments.cash_count
                SET reviewer = ?, status = 'REVIEWED', version = version + 1, updated_at = now(),
                    review_actor = ?, review_correlation = ?, reviewed_at = ?, review_note = ?
                WHERE run = ? AND id = ?
                RETURNING id, unit, business_date, attempt, expected, counted, variance,
                          counter, reviewer, discrepancy_case, status, version
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, reviewerPersonId);
            ps.setObject(2, actorId);
            ps.setObject(3, correlationId);
            ps.setTimestamp(4, Timestamp.from(reviewedAt));
            ps.setString(5, note);
            ps.setObject(6, runId);
            ps.setObject(7, cashCountId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return mapCashCount(rs);
            }
        }
    }

    boolean hasOpenCashVariances(Connection conn, UUID runId, LocalDate businessDate) throws SQLException {
        String sql = """
                SELECT 1
                FROM payments.cash_count
                WHERE run = ? AND business_date = ? AND status = 'VARIANCE_OPEN'
                LIMIT 1
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setDate(2, Date.valueOf(businessDate));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    // ---- Instructions, Revisions, Payroll Items, Transitions ----

    Optional<InstructionRow> findInstructionByIntent(
            Connection conn, UUID runId, UUID initiatingParty, InstructionKind kind, String clientInstructionId)
            throws SQLException {
        String sql = """
                SELECT id, kind, initiating_party, initiating_party_kind, client_instruction_id,
                       creation_hash, maker, state, current_revision, parent, posted_journal, version
                FROM payments.instruction
                WHERE run = ? AND initiating_party = ? AND kind = ? AND client_instruction_id = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, initiatingParty);
            ps.setString(3, kind.name());
            ps.setString(4, clientInstructionId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapInstruction(rs)) : Optional.empty();
            }
        }
    }

    Optional<InstructionRow> findInstruction(Connection conn, UUID runId, UUID instructionId, boolean forUpdate)
            throws SQLException {
        String sql = """
                SELECT id, kind, initiating_party, initiating_party_kind, client_instruction_id,
                       creation_hash, maker, state, current_revision, parent, posted_journal, version
                FROM payments.instruction
                WHERE run = ? AND id = ?
                """ + (forUpdate ? " FOR UPDATE" : "");
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, instructionId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapInstruction(rs)) : Optional.empty();
            }
        }
    }

    InstructionRow insertInstruction(
            Connection conn,
            UUID runId,
            UUID id,
            InstructionKind kind,
            UUID initiatingParty,
            String initiatingPartyKind,
            String clientInstructionId,
            String creationHash,
            UUID makerActorId,
            InstructionState initialState,
            UUID parentInstructionId,
            UUID actorId,
            UUID correlationId) throws SQLException {
        String sql = """
                INSERT INTO payments.instruction
                    (run, id, kind, initiating_party, initiating_party_kind, client_instruction_id,
                     creation_hash, maker, state, current_revision, parent, posted_journal, actor, correlation)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?, NULL, ?, ?)
                RETURNING id, kind, initiating_party, initiating_party_kind, client_instruction_id,
                          creation_hash, maker, state, current_revision, parent, posted_journal, version
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, id);
            ps.setString(3, kind.name());
            ps.setObject(4, initiatingParty);
            ps.setString(5, initiatingPartyKind);
            ps.setString(6, clientInstructionId);
            ps.setString(7, creationHash);
            ps.setObject(8, makerActorId);
            ps.setString(9, initialState.name());
            if (parentInstructionId != null) {
                ps.setObject(10, parentInstructionId);
            } else {
                ps.setNull(10, Types.OTHER);
            }
            ps.setObject(11, actorId);
            ps.setObject(12, correlationId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return mapInstruction(rs);
            }
        }
    }

    InstructionRow updateInstruction(
            Connection conn,
            UUID runId,
            UUID instructionId,
            InstructionState newState,
            int newCurrentRevision,
            UUID postedJournalId,
            UUID actorId,
            UUID correlationId) throws SQLException {
        String sql = """
                UPDATE payments.instruction
                SET state = ?, current_revision = ?, posted_journal = COALESCE(?, posted_journal),
                    version = version + 1, updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                RETURNING id, kind, initiating_party, initiating_party_kind, client_instruction_id,
                          creation_hash, maker, state, current_revision, parent, posted_journal, version
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, newState.name());
            ps.setInt(2, newCurrentRevision);
            if (postedJournalId != null) {
                ps.setObject(3, postedJournalId);
            } else {
                ps.setNull(3, Types.OTHER);
            }
            ps.setObject(4, actorId);
            ps.setObject(5, correlationId);
            ps.setObject(6, runId);
            ps.setObject(7, instructionId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return mapInstruction(rs);
            }
        }
    }

    RevisionRow insertRevision(
            Connection conn,
            UUID runId,
            UUID id,
            UUID instructionId,
            int revision,
            UUID sourceAccountId,
            UUID targetAccountId,
            UUID cashUnitId,
            UUID branchId,
            UUID originalJournalId,
            long totalPiastres,
            String digest,
            String policy,
            String reason,
            Instant submittedAt,
            UUID actorId,
            UUID correlationId) throws SQLException {
        String sql = """
                INSERT INTO payments.instruction_revision
                    (run, id, instruction, revision, source, target, cash_unit, branch,
                     original_journal, total, currency, digest, policy, reason, submitted_at, actor, correlation)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'EGP', ?, ?, ?, ?, ?, ?)
                RETURNING id, instruction, revision, source, target, cash_unit, branch,
                          original_journal, total, currency, digest, policy, reason, submitted_at
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, id);
            ps.setObject(3, instructionId);
            ps.setInt(4, revision);
            setNullableUuid(ps, 5, sourceAccountId);
            setNullableUuid(ps, 6, targetAccountId);
            setNullableUuid(ps, 7, cashUnitId);
            setNullableUuid(ps, 8, branchId);
            setNullableUuid(ps, 9, originalJournalId);
            ps.setLong(10, totalPiastres);
            ps.setString(11, digest);
            ps.setString(12, policy);
            if (reason != null) {
                ps.setString(13, reason);
            } else {
                ps.setNull(13, Types.VARCHAR);
            }
            ps.setTimestamp(14, Timestamp.from(submittedAt));
            ps.setObject(15, actorId);
            ps.setObject(16, correlationId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return mapRevision(rs);
            }
        }
    }

    Optional<RevisionRow> findRevision(Connection conn, UUID runId, UUID instructionId, int revision)
            throws SQLException {
        String sql = """
                SELECT id, instruction, revision, source, target, cash_unit, branch,
                       original_journal, total, currency, digest, policy, reason, submitted_at
                FROM payments.instruction_revision
                WHERE run = ? AND instruction = ? AND revision = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, instructionId);
            ps.setInt(3, revision);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRevision(rs)) : Optional.empty();
            }
        }
    }

    void insertPayrollItem(
            Connection conn,
            UUID runId,
            UUID id,
            UUID revisionId,
            String itemKey,
            UUID destinationAccountId,
            long amountPiastres,
            UUID actorId,
            UUID correlationId) throws SQLException {
        String sql = """
                INSERT INTO payments.payroll_item
                    (run, id, revision, item_key, destination, amount, state, effect, journal, failure_code, actor, correlation)
                VALUES (?, ?, ?, ?, ?, ?, 'PENDING', NULL, NULL, NULL, ?, ?)
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, id);
            ps.setObject(3, revisionId);
            ps.setString(4, itemKey);
            ps.setObject(5, destinationAccountId);
            ps.setLong(6, amountPiastres);
            ps.setObject(7, actorId);
            ps.setObject(8, correlationId);
            ps.executeUpdate();
        }
    }

    List<PayrollItemRow> listPayrollItems(Connection conn, UUID runId, UUID revisionId) throws SQLException {
        String sql = """
                SELECT id, revision, item_key, destination, amount, state, effect, journal, failure_code
                FROM payments.payroll_item
                WHERE run = ? AND revision = ?
                ORDER BY item_key ASC
                """;
        List<PayrollItemRow> rows = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, revisionId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(new PayrollItemRow(
                            rs.getObject("id", UUID.class),
                            rs.getObject("revision", UUID.class),
                            rs.getString("item_key"),
                            rs.getObject("destination", UUID.class),
                            rs.getLong("amount"),
                            rs.getString("state"),
                            rs.getString("effect"),
                            rs.getObject("journal", UUID.class),
                            rs.getString("failure_code")));
                }
            }
        }
        return rows;
    }

    void updatePayrollItemState(
            Connection conn,
            UUID runId,
            UUID itemId,
            String state,
            String effect,
            UUID journalId,
            String failureCode,
            UUID actorId,
            UUID correlationId) throws SQLException {
        String sql = """
                UPDATE payments.payroll_item
                SET state = ?, effect = COALESCE(?, effect), journal = COALESCE(?, journal),
                    failure_code = ?, version = version + 1, updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, state);
            if (effect != null) {
                ps.setString(2, effect);
            } else {
                ps.setNull(2, Types.VARCHAR);
            }
            setNullableUuid(ps, 3, journalId);
            if (failureCode != null) {
                ps.setString(4, failureCode);
            } else {
                ps.setNull(4, Types.VARCHAR);
            }
            ps.setObject(5, actorId);
            ps.setObject(6, correlationId);
            ps.setObject(7, runId);
            ps.setObject(8, itemId);
            ps.executeUpdate();
        }
    }

    void markPendingPayrollItemsTerminal(
            Connection conn, UUID runId, UUID revisionId, String terminalState, UUID actorId, UUID correlationId)
            throws SQLException {
        String sql = """
                UPDATE payments.payroll_item
                SET state = ?, version = version + 1, updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND revision = ? AND state = 'PENDING'
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, terminalState);
            ps.setObject(2, actorId);
            ps.setObject(3, correlationId);
            ps.setObject(4, runId);
            ps.setObject(5, revisionId);
            ps.executeUpdate();
        }
    }

    void appendTransition(
            Connection conn,
            UUID runId,
            UUID instructionId,
            int revision,
            InstructionState previous,
            InstructionState next,
            String reason,
            Instant at,
            UUID actorId,
            UUID correlationId) throws SQLException {
        int nextSeq;
        String seqSql = "SELECT COALESCE(MAX(seq), 0) + 1 FROM payments.transition WHERE run = ? AND instruction = ?";
        try (PreparedStatement ps = conn.prepareStatement(seqSql)) {
            ps.setObject(1, runId);
            ps.setObject(2, instructionId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                nextSeq = rs.getInt(1);
            }
        }

        String sql = """
                INSERT INTO payments.transition
                    (run, id, instruction, seq, revision, previous, next, reason, at, actor, correlation)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, UUID.randomUUID());
            ps.setObject(3, instructionId);
            ps.setInt(4, nextSeq);
            ps.setInt(5, revision);
            if (previous != null) {
                ps.setString(6, previous.name());
            } else {
                ps.setNull(6, Types.VARCHAR);
            }
            ps.setString(7, next.name());
            ps.setString(8, reason);
            ps.setTimestamp(9, Timestamp.from(at));
            ps.setObject(10, actorId);
            ps.setObject(11, correlationId);
            ps.executeUpdate();
        }
    }

    List<TransitionView> listTransitions(Connection conn, UUID runId, UUID instructionId) throws SQLException {
        String sql = """
                SELECT seq, revision, previous, next, reason, at, actor
                FROM payments.transition
                WHERE run = ? AND instruction = ?
                ORDER BY seq ASC
                """;
        List<TransitionView> list = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, instructionId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String prev = rs.getString("previous");
                    list.add(new TransitionView(
                            rs.getInt("seq"),
                            rs.getInt("revision"),
                            prev == null ? null : InstructionState.valueOf(prev),
                            InstructionState.valueOf(rs.getString("next")),
                            rs.getString("reason"),
                            rs.getTimestamp("at").toInstant(),
                            rs.getObject("actor", UUID.class)));
                }
            }
        }
        return list;
    }

    List<String> listPostedJournalIds(Connection conn, UUID runId, InstructionRow inst, UUID revisionId)
            throws SQLException {
        if (inst.postedJournalId() != null) {
            return List.of(inst.postedJournalId().toString());
        }
        if (inst.kind() == InstructionKind.PAYROLL && revisionId != null) {
            List<String> ids = new ArrayList<>();
            for (PayrollItemRow item : listPayrollItems(conn, runId, revisionId)) {
                if (item.journalId() != null) {
                    ids.add(item.journalId().toString());
                }
            }
            return List.copyOf(ids);
        }
        return List.of();
    }

    // ---- Integration Outbox (written in same JDBC transaction) ----

    UUID emitPaymentPostedOutbox(
            Connection conn,
            UUID runId,
            UUID instructionId,
            long aggregateVersion,
            UUID correlationId,
            UUID postingId,
            Instant occurredAt,
            LocalDate businessDate) throws SQLException {
        String kind = "payment.posted.v1";
        UUID eventId = deterministicEventId(runId, instructionId, aggregateVersion, kind);
        PaymentPosted event = new PaymentPosted(
                eventId.toString(),
                kind,
                runId.toString(),
                instructionId.toString(),
                aggregateVersion,
                correlationId.toString(),
                postingId.toString(),
                occurredAt.toString(),
                businessDate.toString());
        try {
            String json = MAPPER.writeValueAsString(event);
            insertOutboxRow(conn, runId, eventId, instructionId, kind, aggregateVersion, json, occurredAt);
            return eventId;
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize PaymentPosted event", ex);
        }
    }

    UUID emitOutboxEvent(
            Connection conn,
            UUID runId,
            UUID aggregateId,
            String kind,
            long aggregateVersion,
            ObjectNode payload,
            Instant occurredAt) throws SQLException {
        UUID eventId = deterministicEventId(runId, aggregateId, aggregateVersion, kind);
        payload.put("eventId", eventId.toString());
        payload.put("type", kind);
        payload.put("simulationId", runId.toString());
        payload.put("aggregateId", aggregateId.toString());
        payload.put("version", aggregateVersion);
        payload.put("occurredAt", occurredAt.toString());
        insertOutboxRow(conn, runId, eventId, aggregateId, kind, aggregateVersion, payload.toString(), occurredAt);
        return eventId;
    }

    List<OutboxEventView> listOutboxEventsForAggregate(Connection conn, UUID runId, UUID aggregateId)
            throws SQLException {
        String sql = """
                SELECT id, aggregate, kind, aggregate_version, payload::text, occurred, published
                FROM integration.outbox
                WHERE run = ? AND aggregate = ?
                ORDER BY aggregate_version ASC, occurred ASC, id ASC
                """;
        List<OutboxEventView> events = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, aggregateId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Timestamp pub = rs.getTimestamp("published");
                    events.add(new OutboxEventView(
                            rs.getObject("id", UUID.class),
                            rs.getObject("aggregate", UUID.class),
                            rs.getString("kind"),
                            rs.getLong("aggregate_version"),
                            rs.getString(5),
                            rs.getTimestamp("occurred").toInstant(),
                            pub == null ? null : pub.toInstant()));
                }
            }
        }
        return events;
    }

    private void insertOutboxRow(
            Connection conn,
            UUID runId,
            UUID eventId,
            UUID aggregateId,
            String kind,
            long aggregateVersion,
            String payloadJson,
            Instant occurredAt) throws SQLException {
        String sql = """
                INSERT INTO integration.outbox
                    (run, id, aggregate, kind, aggregate_version, payload, occurred, published)
                VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, NULL)
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, eventId);
            ps.setObject(3, aggregateId);
            ps.setString(4, kind);
            ps.setLong(5, aggregateVersion);
            ps.setString(6, payloadJson);
            ps.setTimestamp(7, Timestamp.from(occurredAt));
            ps.executeUpdate();
        }
    }

    private static UUID deterministicEventId(UUID runId, UUID aggregateId, long version, String kind) {
        String key = "outbox:" + runId + ":" + aggregateId + ":" + version + ":" + kind;
        return UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8));
    }

    private static void setNullableUuid(PreparedStatement ps, int index, UUID value) throws SQLException {
        if (value != null) {
            ps.setObject(index, value);
        } else {
            ps.setNull(index, Types.OTHER);
        }
    }

    private static CashUnitView mapCashUnit(ResultSet rs) throws SQLException {
        return new CashUnitView(
                rs.getObject("id", UUID.class),
                rs.getObject("branch", UUID.class),
                CashUnitKind.valueOf(rs.getString("kind")),
                rs.getString("code"),
                Book.valueOf(rs.getString("book")),
                rs.getObject("custodian", UUID.class),
                CashUnitState.valueOf(rs.getString("state")),
                rs.getLong("balance"),
                rs.getLong("version"));
    }

    private static CashCountView mapCashCount(ResultSet rs) throws SQLException {
        return new CashCountView(
                rs.getObject("id", UUID.class),
                rs.getObject("unit", UUID.class),
                rs.getDate("business_date").toLocalDate(),
                rs.getInt("attempt"),
                rs.getLong("expected"),
                rs.getLong("counted"),
                rs.getLong("variance"),
                rs.getObject("counter", UUID.class),
                rs.getObject("reviewer", UUID.class),
                rs.getObject("discrepancy_case", UUID.class),
                rs.getString("status"),
                rs.getLong("version"));
    }

    private static InstructionRow mapInstruction(ResultSet rs) throws SQLException {
        return new InstructionRow(
                rs.getObject("id", UUID.class),
                InstructionKind.valueOf(rs.getString("kind")),
                rs.getObject("initiating_party", UUID.class),
                rs.getString("initiating_party_kind"),
                rs.getString("client_instruction_id"),
                rs.getString("creation_hash"),
                rs.getObject("maker", UUID.class),
                InstructionState.valueOf(rs.getString("state")),
                rs.getInt("current_revision"),
                rs.getObject("parent", UUID.class),
                rs.getObject("posted_journal", UUID.class),
                rs.getLong("version"));
    }

    private static RevisionRow mapRevision(ResultSet rs) throws SQLException {
        return new RevisionRow(
                rs.getObject("id", UUID.class),
                rs.getObject("instruction", UUID.class),
                rs.getInt("revision"),
                rs.getObject("source", UUID.class),
                rs.getObject("target", UUID.class),
                rs.getObject("cash_unit", UUID.class),
                rs.getObject("branch", UUID.class),
                rs.getObject("original_journal", UUID.class),
                rs.getLong("total"),
                rs.getString("currency"),
                rs.getString("digest"),
                rs.getString("policy"),
                rs.getString("reason"),
                rs.getTimestamp("submitted_at").toInstant());
    }
}
