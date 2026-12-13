package bank.access;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** ORG-1 grant limits follow the granting scope, independent of the requested book. */
public record GrantBudget(String scope, long cap) {
    public static List<GrantBudget> limits(Connection conn, UUID run, UUID grant, UUID person) throws SQLException {
        // A narrower delegation can add a book-specific limit alongside an inherited
        // aggregate limit. Always acquire aggregate buckets first.
        try (var ps = conn.prepareStatement("""
                WITH RECURSIVE chain(id,parent,cap,book) AS (
                    SELECT id,delegated_from,daily_cap,book FROM organization.role_grant WHERE run=? AND id=?
                    UNION
                    SELECT g.id,g.delegated_from,g.daily_cap,g.book FROM organization.role_grant g
                    JOIN chain c ON c.parent=g.id WHERE g.run=?
                )
                SELECT coalesce(book,'ALL'), min(cap) FROM chain
                WHERE cap IS NOT NULL GROUP BY book ORDER BY book NULLS FIRST
                """)) {
            ps.setObject(1, run);
            ps.setObject(2, grant);
            ps.setObject(3, run);
            var limits = new ArrayList<GrantBudget>();
            try (var rs = ps.executeQuery()) {
                while (rs.next()) {
                    limits.add(new GrantBudget("GRANT:" + person + ":" + rs.getString(1), rs.getLong(2)));
                }
            }
            return List.copyOf(limits);
        }
    }
}
