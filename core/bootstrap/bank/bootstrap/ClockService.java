package bank.bootstrap;

import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Objects;
import java.util.UUID;
import javax.sql.DataSource;

/** Server-owned synthetic simulation clock per run. Clients never supply business time. */
public final class ClockService {
    public static final ZoneId CAIRO = ZoneId.of("Africa/Cairo");

    public record RunClock(UUID runId, Instant currentInstant, LocalDate businessDate) {}

    private final DataSource dataSource;

    public ClockService(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
    }

    public static void initialize(Connection conn, UUID runId, Instant initialInstant, LocalDate businessDate)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO integration.run_clock (run, current_instant, business_date)
                VALUES (?, ?, ?)
                ON CONFLICT (run) DO UPDATE
                SET current_instant = EXCLUDED.current_instant,
                    business_date = EXCLUDED.business_date,
                    updated_at = now()
                """)) {
            ps.setObject(1, runId);
            ps.setTimestamp(2, Timestamp.from(initialInstant));
            ps.setDate(3, Date.valueOf(businessDate));
            ps.executeUpdate();
        }
    }

    public RunClock current(UUID runId) throws SQLException {
        try (Connection conn = dataSource.getConnection()) {
            return current(conn, runId);
        }
    }

    public RunClock current(Connection conn, UUID runId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT current_instant, business_date
                FROM integration.run_clock
                WHERE run = ?
                """)) {
            ps.setObject(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return new RunClock(runId, rs.getTimestamp(1).toInstant(), rs.getDate(2).toLocalDate());
                }
            }
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT business_date FROM ledger.period
                WHERE run = ? AND state = 'OPEN'
                ORDER BY business_date DESC LIMIT 1
                """)) {
            ps.setObject(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    LocalDate date = rs.getDate(1).toLocalDate();
                    Instant instant = date.atTime(8, 0).atZone(CAIRO).toInstant();
                    return new RunClock(runId, instant, date);
                }
            }
        }
        throw new IllegalStateException("No run_clock or open period found for run " + runId);
    }

    public RunClock advanceTo(Connection conn, UUID runId, Instant nextInstant, LocalDate businessDate)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE integration.run_clock
                SET current_instant = GREATEST(current_instant, ?),
                    business_date = ?,
                    updated_at = now()
                WHERE run = ?
                RETURNING current_instant, business_date
                """)) {
            ps.setTimestamp(1, Timestamp.from(nextInstant));
            ps.setDate(2, Date.valueOf(businessDate));
            ps.setObject(3, runId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("Missing run_clock for run " + runId);
                }
                return new RunClock(runId, rs.getTimestamp(1).toInstant(), rs.getDate(2).toLocalDate());
            }
        }
    }
}
