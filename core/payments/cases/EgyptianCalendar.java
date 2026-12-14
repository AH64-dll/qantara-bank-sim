package bank.payments.cases;

import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Egyptian banking working-day calendar (Africa/Cairo).
 * Working days are Sunday through Thursday, excluding configured run holidays in controls.holiday.
 * Friday and Saturday are non-working weekend days.
 */
public final class EgyptianCalendar {

    private EgyptianCalendar() {}

    public static void addHoliday(
            Connection conn,
            UUID runId,
            LocalDate holidayDate,
            String nameEn,
            String nameAr,
            UUID actorId,
            UUID correlationId) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(holidayDate, "holidayDate");
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO controls.holiday (run, holiday_date, name_en, name_ar, actor, correlation)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (run, holiday_date) DO NOTHING
                """)) {
            ps.setObject(1, runId);
            ps.setDate(2, Date.valueOf(holidayDate));
            ps.setString(3, nameEn);
            ps.setString(4, nameAr);
            ps.setObject(5, actorId);
            ps.setObject(6, correlationId);
            ps.executeUpdate();
        }
    }

    public static Set<LocalDate> loadHolidays(Connection conn, UUID runId) throws SQLException {
        Set<LocalDate> holidays = new HashSet<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT holiday_date FROM controls.holiday WHERE run = ?
                """)) {
            ps.setObject(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    holidays.add(rs.getDate(1).toLocalDate());
                }
            }
        }
        return holidays;
    }

    public static boolean isWorkingDay(LocalDate date, Set<LocalDate> holidays) {
        DayOfWeek dow = date.getDayOfWeek();
        if (dow == DayOfWeek.FRIDAY || dow == DayOfWeek.SATURDAY) {
            return false;
        }
        return holidays == null || !holidays.contains(date);
    }

    /**
     * Advances {@code start} by {@code workingDays} Egyptian banking working days.
     * If {@code workingDays == 0}, returns {@code start} if it is a working day, or the next working day.
     */
    public static LocalDate addWorkingDays(Connection conn, UUID runId, LocalDate start, int workingDays)
            throws SQLException {
        return addWorkingDays(start, workingDays, loadHolidays(conn, runId));
    }

    public static LocalDate addWorkingDays(LocalDate start, int workingDays, Set<LocalDate> holidays) {
        if (workingDays < 0) {
            throw new IllegalArgumentException("workingDays must be nonnegative");
        }
        LocalDate cur = start;
        if (workingDays == 0) {
            while (!isWorkingDay(cur, holidays)) {
                cur = cur.plusDays(1);
            }
            return cur;
        }
        int added = 0;
        while (added < workingDays) {
            cur = cur.plusDays(1);
            if (isWorkingDay(cur, holidays)) {
                added++;
            }
        }
        return cur;
    }

    public static LocalDate nextWorkingDay(Connection conn, UUID runId, LocalDate fromDate) throws SQLException {
        return addWorkingDays(conn, runId, fromDate, 1);
    }
}
