package bank.access;

import java.sql.Connection;
import java.sql.SQLException;

/** Supplies a fresh JDBC connection, used to persist denial audit evidence independently of business rollbacks. */
@FunctionalInterface
public interface ConnectionSupplier {
    Connection get() throws SQLException;
}
