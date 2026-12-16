package bank.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * Single-writer fencing and frozen operational snapshot manifest manager backed by PostgreSQL
 * ({@code integration.writer_lease}, immutable {@code integration.writer_lease_audit}, and
 * {@code integration.operational_snapshot_manifest}).
 */
public final class WriterFenceService {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public record Lease(
            UUID runId,
            String writerId,
            long fencingToken,
            String state,
            Instant acquiredAt,
            Instant heartbeatAt,
            Instant expiresAt) {}

    public static final class WriterFencedException extends RuntimeException {
        private final UUID runId;
        private final String writerId;
        private final long expectedToken;

        public WriterFencedException(UUID runId, String writerId, long expectedToken, String message) {
            super(message);
            this.runId = runId;
            this.writerId = writerId;
            this.expectedToken = expectedToken;
        }

        public UUID runId() { return runId; }
        public String writerId() { return writerId; }
        public long expectedToken() { return expectedToken; }
    }

    private final DataSource dataSource;

    public WriterFenceService(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
    }

    /** Acquire the initial lease or promote only an inactive, expired, or self-held lease. */
    public Lease acquireExclusive(UUID runId, String writerId, Duration ttl, String reason) throws SQLException {
        return acquireInternal(runId, writerId, ttl, reason, false);
    }

    /** Acquire the initial lease or atomically promote a replacement writer with fencing_token + 1. */
    public Lease acquireOrPromote(UUID runId, String writerId, Duration ttl, String reason) throws SQLException {
        return acquireInternal(runId, writerId, ttl, reason, true);
    }

    private Lease acquireInternal(UUID runId, String writerId, Duration ttl, String reason, boolean forcePromote)
            throws SQLException {
        Objects.requireNonNull(runId, "runId");
        if (writerId == null || writerId.isBlank()) throw new IllegalArgumentException("writerId required");
        Objects.requireNonNull(ttl, "ttl");
        long ttlMs = Math.max(1000L, ttl.toMillis());
        String note = reason != null ? reason : "acquire";

        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                long token = 0L;
                String action = null;
                for (int attempt = 0; attempt < 2 && action == null; attempt++) {
                    try (PreparedStatement sel = conn.prepareStatement(
                            "SELECT writer_id, fencing_token, state, (expires_at > now()) "
                                    + "FROM integration.writer_lease WHERE run = ? FOR UPDATE")) {
                        sel.setObject(1, runId);
                        try (ResultSet rs = sel.executeQuery()) {
                            if (!rs.next()) {
                                try (PreparedStatement ins = conn.prepareStatement("""
                                        INSERT INTO integration.writer_lease
                                            (run, writer_id, fencing_token, state, acquired_at, heartbeat_at, expires_at, metadata_json)
                                        VALUES (?, ?, 1, 'ACTIVE', now(), now(), now() + (? * interval '1 millisecond'), '{}'::jsonb)
                                        ON CONFLICT (run) DO NOTHING
                                        """)) {
                                    ins.setObject(1, runId);
                                    ins.setString(2, writerId);
                                    ins.setLong(3, ttlMs);
                                    if (ins.executeUpdate() == 1) {
                                        token = 1L;
                                        action = "ACQUIRE";
                                    }
                                }
                            } else {
                                String existingWriter = rs.getString(1);
                                long existingToken = rs.getLong(2);
                                String existingState = rs.getString(3);
                                boolean unexpired = rs.getBoolean(4);
                                if (!forcePromote && "ACTIVE".equals(existingState)
                                        && unexpired && !existingWriter.equals(writerId)) {
                                    conn.rollback();
                                    String msg = "Active unexpired lease held by " + existingWriter
                                            + " token=" + existingToken;
                                    recordRejectSeparate(runId, writerId, existingToken, msg);
                                    throw new WriterFencedException(runId, writerId, existingToken, msg);
                                }
                                token = existingToken + 1L;
                                action = "PROMOTE";
                                try (PreparedStatement upd = conn.prepareStatement("""
                                        UPDATE integration.writer_lease
                                        SET writer_id = ?, fencing_token = ?, state = 'ACTIVE',
                                            acquired_at = now(), heartbeat_at = now(),
                                            expires_at = now() + (? * interval '1 millisecond')
                                        WHERE run = ?
                                        """)) {
                                    upd.setString(1, writerId);
                                    upd.setLong(2, token);
                                    upd.setLong(3, ttlMs);
                                    upd.setObject(4, runId);
                                    upd.executeUpdate();
                                }
                            }
                        }
                    }
                }
                if (action == null) {
                    throw new SQLException("Concurrent writer lease initialization retry exhausted for run " + runId);
                }
                insertAudit(conn, runId, writerId, token, action, note);
                Lease lease = readLease(conn, runId).orElseThrow();
                conn.commit();
                return lease;
            } catch (WriterFencedException wfe) {
                throw wfe;
            } catch (SQLException | RuntimeException ex) {
                conn.rollback();
                throw ex;
            }
        }
    }

    public boolean renew(UUID runId, String writerId, long fencingToken, Duration ttl) throws SQLException {
        Objects.requireNonNull(runId, "runId");
        long ttlMs = Math.max(1000L, ttl.toMillis());
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                int updated;
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE integration.writer_lease
                        SET heartbeat_at = now(), expires_at = now() + (? * interval '1 millisecond')
                        WHERE run = ? AND writer_id = ? AND fencing_token = ? AND state = 'ACTIVE' AND expires_at > now()
                        """)) {
                    ps.setLong(1, ttlMs);
                    ps.setObject(2, runId);
                    ps.setString(3, writerId);
                    ps.setLong(4, fencingToken);
                    updated = ps.executeUpdate();
                }
                conn.commit();
                return updated == 1;
            } catch (SQLException | RuntimeException ex) {
                conn.rollback();
                throw ex;
            }
        }
    }

    /**
     * Enforces single-writer authorization.
     * If {@code expectedWriterId != null}, requires an ACTIVE non-expired matching lease.
     * If {@code expectedWriterId == null}, allows writes only if no lease exists for the run (so fenced runs reject stray writers).
     */
    public void assertActiveWriter(UUID runId, String expectedWriterId, long expectedToken) throws SQLException {
        Objects.requireNonNull(runId, "runId");
        try (Connection conn = dataSource.getConnection()) {
            assertActiveOnConnection(conn, conn, runId, expectedWriterId, expectedToken, false);
        }
    }

    /**
     * Enforces single-writer authorization inside an open SQL transaction using {@code FOR SHARE}
     * so concurrent lease promotions block until this transaction commits or rolls back.
     */
    public void assertActiveWriterInTx(Connection tx, UUID runId, String expectedWriterId, long expectedToken)
            throws SQLException {
        Objects.requireNonNull(tx, "tx");
        Objects.requireNonNull(runId, "runId");
        assertActiveOnConnection(tx, null, runId, expectedWriterId, expectedToken, true);
    }

    private void assertActiveOnConnection(
            Connection queryConn,
            Connection inlineAuditConn,
            UUID runId,
            String expectedWriterId,
            long expectedToken,
            boolean forShare) throws SQLException {
        Optional<LeaseStatus> current = readLeaseStatus(queryConn, runId, forShare);
        if (expectedWriterId == null || expectedWriterId.isBlank()) {
            if (current.isPresent()) {
                Lease l = current.get().lease();
                String msg = "Run has writer lease token=" + l.fencingToken() + " state=" + l.state();
                if (inlineAuditConn != null) recordReject(inlineAuditConn, runId, "unleased-writer", 0L, msg);
                else recordRejectSeparate(runId, "unleased-writer", 0L, msg);
                throw new WriterFencedException(runId, "unleased-writer", l.fencingToken(),
                        "Unleased writer rejected on fenced run");
            }
            return;
        }
        if (current.isEmpty()) {
            if (inlineAuditConn != null) recordReject(inlineAuditConn, runId, expectedWriterId, expectedToken, "Lease missing");
            else recordRejectSeparate(runId, expectedWriterId, expectedToken, "Lease missing");
            throw new WriterFencedException(runId, expectedWriterId, expectedToken,
                    "Writer lease missing for run " + runId);
        }
        Lease lease = current.get().lease();
        boolean unexpired = current.get().unexpired();
        if (!"ACTIVE".equals(lease.state())
                || !expectedWriterId.equals(lease.writerId())
                || lease.fencingToken() != expectedToken
                || !unexpired) {
            String msg = "Writer " + expectedWriterId + " token=" + expectedToken
                    + " fenced by current holder=" + lease.writerId()
                    + " token=" + lease.fencingToken() + " state=" + lease.state();
            if (inlineAuditConn != null) recordReject(inlineAuditConn, runId, expectedWriterId, expectedToken, msg);
            else recordRejectSeparate(runId, expectedWriterId, expectedToken, msg);
            throw new WriterFencedException(runId, expectedWriterId, expectedToken, msg);
        }
    }

    private void recordRejectSeparate(UUID runId, String writerId, long token, String reason) {
        try (Connection auditConn = dataSource.getConnection()) {
            recordReject(auditConn, runId, writerId, token, reason);
        } catch (SQLException ignored) {}
    }

    public long drain(UUID runId, String reason) throws SQLException {
        return transitionState(runId, "DRAINING", "DRAIN", reason);
    }

    public long fence(UUID runId, String reason) throws SQLException {
        return transitionState(runId, "FENCED", "FENCE", reason);
    }

    private long transitionState(UUID runId, String targetState, String auditAction, String reason) throws SQLException {
        Objects.requireNonNull(runId, "runId");
        String note = reason != null ? reason : auditAction.toLowerCase();
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                long token;
                String holder;
                try (PreparedStatement sel = conn.prepareStatement(
                        "SELECT writer_id, fencing_token FROM integration.writer_lease WHERE run = ? FOR UPDATE")) {
                    sel.setObject(1, runId);
                    try (ResultSet rs = sel.executeQuery()) {
                        if (rs.next()) {
                            holder = rs.getString(1);
                            token = rs.getLong(2);
                            try (PreparedStatement upd = conn.prepareStatement(
                                    "UPDATE integration.writer_lease SET state = ?, heartbeat_at = now() WHERE run = ?")) {
                                upd.setString(1, targetState);
                                upd.setObject(2, runId);
                                upd.executeUpdate();
                            }
                        } else {
                            holder = "manual-" + auditAction.toLowerCase();
                            token = 1L;
                            try (PreparedStatement ins = conn.prepareStatement("""
                                    INSERT INTO integration.writer_lease
                                        (run, writer_id, fencing_token, state, acquired_at, heartbeat_at, expires_at)
                                    VALUES (?, ?, 1, ?, now(), now(), now())
                                    """)) {
                                ins.setObject(1, runId);
                                ins.setString(2, holder);
                                ins.setString(3, targetState);
                                ins.executeUpdate();
                            }
                        }
                    }
                }
                insertAudit(conn, runId, holder, token, auditAction, note);
                conn.commit();
                return token;
            } catch (SQLException | RuntimeException ex) {
                conn.rollback();
                throw ex;
            }
        }
    }

    public Optional<Lease> currentLease(UUID runId) throws SQLException {
        try (Connection conn = dataSource.getConnection()) {
            return readLease(conn, runId);
        }
    }

    /** Evaluates lease activity and expiration strictly against PostgreSQL {@code now()}. */
    public boolean isLeaseActive(UUID runId, String expectedWriterId, long expectedToken) throws SQLException {
        Objects.requireNonNull(runId, "runId");
        if (expectedWriterId == null || expectedWriterId.isBlank()) return false;
        try (Connection conn = dataSource.getConnection()) {
            Optional<LeaseStatus> current = readLeaseStatus(conn, runId, false);
            if (current.isEmpty()) return false;
            Lease lease = current.get().lease();
            return "ACTIVE".equals(lease.state())
                    && expectedWriterId.equals(lease.writerId())
                    && lease.fencingToken() == expectedToken
                    && current.get().unexpired();
        }
    }

    public ObjectNode captureSnapshotManifest(UUID runId, String manifestId) throws SQLException {
        Objects.requireNonNull(runId, "runId");
        if (manifestId == null || manifestId.isBlank()) throw new IllegalArgumentException("manifestId required");
        try (Connection conn = dataSource.getConnection()) {
            conn.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            conn.setAutoCommit(false);
            try {
                long token = readLease(conn, runId).map(Lease::fencingToken).orElse(0L);
                String walLsn;
                try (PreparedStatement ps = conn.prepareStatement("SELECT pg_current_wal_lsn()::text");
                     ResultSet rs = ps.executeQuery()) {
                    walLsn = rs.next() ? rs.getString(1) : "0/0";
                }
                long journalCount;
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT COUNT(*) FROM ledger.journal WHERE run = ?")) {
                    ps.setObject(1, runId);
                    try (ResultSet rs = ps.executeQuery()) {
                        journalCount = rs.next() ? rs.getLong(1) : 0L;
                    }
                }
                StringBuilder tb = new StringBuilder();
                try (PreparedStatement ps = conn.prepareStatement("""
                        SELECT l.book, g.code,
                               COALESCE(SUM(CASE WHEN l.side = 'D' THEN l.amount ELSE 0 END), 0),
                               COALESCE(SUM(CASE WHEN l.side = 'C' THEN l.amount ELSE 0 END), 0)
                        FROM ledger.line l
                        JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
                        WHERE l.run = ? GROUP BY l.book, g.code ORDER BY l.book, g.code
                        """)) {
                    ps.setObject(1, runId);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            tb.append(rs.getString(1)).append(':').append(rs.getString(2))
                                    .append('=').append(rs.getLong(3)).append('/').append(rs.getLong(4)).append('\n');
                        }
                    }
                }
                String digest = sha256Hex(tb.toString());

                ArrayNode pendingClose = MAPPER.createArrayNode();
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT period::text, state FROM integration.close_job WHERE run = ? AND state <> 'SEALED' ORDER BY created_at")) {
                    ps.setObject(1, runId);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            pendingClose.addObject().put("periodId", rs.getString(1)).put("state", rs.getString(2));
                        }
                    }
                }

                ArrayNode pendingInst = MAPPER.createArrayNode();
                try (PreparedStatement ps = conn.prepareStatement("""
                        SELECT id::text, kind, state
                        FROM payments.instruction
                        WHERE run = ? AND state IN ('PENDING_APPROVAL', 'APPROVED', 'RECONCILIATION_PENDING')
                        ORDER BY created_at
                        LIMIT 1000
                        """)) {
                    ps.setObject(1, runId);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            pendingInst.addObject()
                                    .put("instructionId", rs.getString(1))
                                    .put("kind", rs.getString(2))
                                    .put("state", rs.getString(3));
                        }
                    }
                }

                try (PreparedStatement ins = conn.prepareStatement("""
                        INSERT INTO integration.operational_snapshot_manifest
                            (run, manifest_id, fencing_token, wal_lsn, journal_count, trial_balance_digest, pending_close_jobs, pending_instructions)
                        VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb)
                        """)) {
                    ins.setObject(1, runId);
                    ins.setString(2, manifestId);
                    ins.setLong(3, token);
                    ins.setString(4, walLsn);
                    ins.setLong(5, journalCount);
                    ins.setString(6, digest);
                    ins.setString(7, pendingClose.toString());
                    ins.setString(8, pendingInst.toString());
                    ins.executeUpdate();
                }
                conn.commit();

                ObjectNode out = MAPPER.createObjectNode();
                out.put("runId", runId.toString());
                out.put("manifestId", manifestId);
                out.put("fencingToken", token);
                out.put("walLsn", walLsn);
                out.put("journalCount", journalCount);
                out.put("trialBalanceDigest", digest);
                out.set("pendingCloseJobs", pendingClose);
                out.set("pendingInstructions", pendingInst);
                return out;
            } catch (SQLException | RuntimeException ex) {
                conn.rollback();
                throw ex;
            }
        }
    }

    private record LeaseStatus(Lease lease, boolean unexpired) {}

    private Optional<LeaseStatus> readLeaseStatus(Connection conn, UUID runId, boolean forShare) throws SQLException {
        String sql = """
                SELECT writer_id, fencing_token, state, acquired_at, heartbeat_at, expires_at, (expires_at > now())
                FROM integration.writer_lease
                WHERE run = ?
                """ + (forShare ? "FOR SHARE" : "");
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return Optional.empty();
                Lease lease = new Lease(
                        runId,
                        rs.getString(1),
                        rs.getLong(2),
                        rs.getString(3),
                        rs.getTimestamp(4).toInstant(),
                        rs.getTimestamp(5).toInstant(),
                        rs.getTimestamp(6).toInstant());
                return Optional.of(new LeaseStatus(lease, rs.getBoolean(7)));
            }
        }
    }

    private Optional<Lease> readLease(Connection conn, UUID runId) throws SQLException {
        return readLeaseStatus(conn, runId, false).map(LeaseStatus::lease);
    }

    private void recordReject(Connection conn, UUID runId, String writerId, long token, String reason) {
        try {
            insertAudit(conn, runId, writerId, Math.max(0L, token), "REJECT_STALE", reason);
        } catch (SQLException ignored) {}
    }

    private static void insertAudit(
            Connection conn, UUID runId, String writerId, long token, String action, String reason) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO integration.writer_lease_audit (run, writer_id, fencing_token, action, reason)
                VALUES (?, ?, ?, ?, ?)
                """)) {
            ps.setObject(1, runId);
            ps.setString(2, writerId);
            ps.setLong(3, token);
            ps.setString(4, action);
            ps.setString(5, reason != null ? reason : "");
            ps.executeUpdate();
        }
    }

    private static String sha256Hex(String input) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("Usage: WriterFenceService <status|acquire|drain|fence|manifest> <runId> [arg1] [arg2]");
            System.exit(2);
        }
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setURL(requireEnv("BANK_DB_URL"));
        ds.setUser(requireEnv("BANK_DB_USER"));
        ds.setPassword(requireEnv("BANK_DB_PASSWORD"));

        WriterFenceService svc = new WriterFenceService(ds);
        String cmd = args[0];
        UUID runId = UUID.fromString(args[1]);
        switch (cmd) {
            case "status" -> {
                Optional<Lease> l = svc.currentLease(runId);
                ObjectNode out = MAPPER.createObjectNode().put("runId", runId.toString());
                if (l.isPresent()) {
                    Lease v = l.get();
                    out.put("present", true)
                            .put("writerId", v.writerId())
                            .put("fencingToken", v.fencingToken())
                            .put("state", v.state())
                            .put("acquiredAt", v.acquiredAt().toString())
                            .put("heartbeatAt", v.heartbeatAt().toString())
                            .put("expiresAt", v.expiresAt().toString());
                } else {
                    out.put("present", false);
                }
                System.out.println(MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(out));
            }
            case "acquire" -> {
                String writerId = args.length >= 3 ? args[2] : "cli-writer";
                long ttlSec = args.length >= 4 ? Long.parseLong(args[3]) : 30L;
                Lease l = svc.acquireOrPromote(runId, writerId, Duration.ofSeconds(ttlSec), "cli-acquire");
                System.out.println(MAPPER.createObjectNode()
                        .put("runId", l.runId().toString())
                        .put("writerId", l.writerId())
                        .put("fencingToken", l.fencingToken())
                        .put("state", l.state())
                        .toString());
            }
            case "drain" -> {
                String reason = args.length >= 3 ? args[2] : "operator-drain";
                long tok = svc.drain(runId, reason);
                System.out.println(MAPPER.createObjectNode().put("runId", runId.toString()).put("state", "DRAINING").put("fencingToken", tok));
            }
            case "fence" -> {
                String reason = args.length >= 3 ? args[2] : "operator-fence";
                long tok = svc.fence(runId, reason);
                System.out.println(MAPPER.createObjectNode().put("runId", runId.toString()).put("state", "FENCED").put("fencingToken", tok));
            }
            case "manifest" -> {
                if (args.length < 3) {
                    System.err.println("manifest requires <manifestId>");
                    System.exit(2);
                }
                ObjectNode m = svc.captureSnapshotManifest(runId, args[2]);
                System.out.println(MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(m));
            }
            default -> {
                System.err.println("Unknown command: " + cmd);
                System.exit(2);
            }
        }
    }

    private static String requireEnv(String name) {
        String val = System.getenv(name);
        if (val == null || val.isBlank()) throw new IllegalStateException("Missing env " + name);
        return val;
    }
}
