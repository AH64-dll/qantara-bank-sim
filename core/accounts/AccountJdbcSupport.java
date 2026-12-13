package bank.accounts;

import bank.accounting.Book;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

/** Internal JDBC and validation helpers shared across bank.accounts services. */
final class AccountJdbcSupport {

    private AccountJdbcSupport() {}

    static void requireActiveTransaction(Connection conn, UUID correlationId) {
        try {
            if (conn.getAutoCommit()) {
                throw new AccountException(
                        AccountErrorCode.TRANSACTION_REQUIRED,
                        correlationId,
                        "transaction",
                        "Account and template writes require an explicit caller-managed JDBC transaction (autoCommit=false)");
            }
        } catch (SQLException ex) {
            throw AccountException.fromSql(ex, correlationId, "requireActiveTransaction");
        }
    }

    static bank.access.Book toAccessBook(Book book) {
        return book == null ? null : bank.access.Book.valueOf(book.name());
    }

    static void requireNonBlank(String value, String field, UUID correlationId) {
        if (value == null || value.isBlank()) {
            throw new AccountException(
                    AccountErrorCode.INVALID_REQUEST,
                    correlationId,
                    field,
                    field + " must be non-blank");
        }
    }
}
