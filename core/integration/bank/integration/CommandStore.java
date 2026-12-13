package bank.integration;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.TreeSet;
import java.util.UUID;
import javax.sql.DataSource;

/** Request deduplication at the same commit boundary as the caller's business writes.
 * The domain owns business-intent and journal-effect uniqueness across request keys.
 */
public final class CommandStore {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final DataSource database;

    public CommandStore(DataSource database) {
        this.database = Objects.requireNonNull(database);
    }

    public record Key(UUID run, UUID principal, String operation, String requestKey) {
        public Key {
            Objects.requireNonNull(run);
            Objects.requireNonNull(principal);
            if (!operation.matches("[a-zA-Z0-9._:-]{1,128}") ||
                    !requestKey.matches("[a-zA-Z0-9._:-]{1,128}"))
                throw new IllegalArgumentException("INVALID_KEY");
        }

        void bind(PreparedStatement query) throws SQLException {
            query.setObject(1, run);
            query.setObject(2, principal);
            query.setString(3, operation);
            query.setString(4, requestKey);
        }
    }

    public record Result(int status, ObjectNode body) {
        public Result {
            Objects.requireNonNull(body);
            if (status < 200 || status > 299) throw new IllegalArgumentException("EXPECTED_SUCCESS");
        }
    }
    public static final class KeyReused extends RuntimeException {
        public KeyReused() { super("KEY_REUSED"); }
    }
    @FunctionalInterface public interface Authorization {
        void check(Connection tx) throws SQLException;
    }
    @FunctionalInterface public interface Operation {
        Result execute(Connection tx) throws SQLException;
    }

    /** Pass only validated economic fields, including path parameters and revision.
     * Never include language, session data or secrets. Arrays retain order.
     */
    public static String digest(ObjectNode economicInput) {
        try {
            byte[] bytes = MAPPER.writeValueAsBytes(canonical(economicInput));
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException | JsonProcessingException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static JsonNode canonical(JsonNode value) {
        if (value.isObject()) {
            var sorted = MAPPER.createObjectNode();
            var keys = new TreeSet<String>();
            value.fieldNames().forEachRemaining(keys::add);
            for (var key : keys) sorted.set(key, canonical(value.get(key)));
            return sorted;
        }
        if (value.isArray()) {
            var array = MAPPER.createArrayNode();
            value.forEach(item -> array.add(canonical(item)));
            return array;
        }
        if (value.isFloatingPointNumber()) throw new IllegalArgumentException("INEXACT_INPUT");
        return value;
    }

    /** Execute only database work. An ambiguous commit must be retried with the same key. */
    public Result run(Key key, ObjectNode input, Authorization authorize, Operation operation) throws SQLException {
        var hash = digest(input);
        for (int attempt = 1; ; attempt++) {
            try (var tx = database.getConnection()) {
                tx.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                tx.setAutoCommit(false);
                try {
                    try (var lock = tx.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended(?, 71))")) {
                        lock.setString(1, key.toString());
                        lock.execute();
                    }
                    authorize.check(tx);
                    var result = lookup(tx, key, hash);
                    if (result == null) {
                        result = operation.execute(tx);
                        try (var save = tx.prepareStatement("""
                                INSERT INTO integration.request_result
                                (run,principal,operation,request_key,input_hash,status,result,completed)
                                VALUES (?,?,?,?,?,?,?::jsonb,clock_timestamp())
                                """)) {
                            key.bind(save);
                            save.setString(5, hash);
                            save.setInt(6, result.status());
                            save.setString(7, result.body().toString());
                            save.executeUpdate();
                        }
                    }
                    tx.commit();
                    return result;
                } catch (SQLException | RuntimeException failure) {
                    try { tx.rollback(); } catch (SQLException abort) { failure.addSuppressed(abort); }
                    throw failure;
                }
            } catch (SQLException failure) {
                if (attempt >= 3 || !("40001".equals(failure.getSQLState()) ||
                        "40P01".equals(failure.getSQLState()))) throw failure;
            }
        }
    }

    private static Result lookup(Connection tx, Key key, String hash) throws SQLException {
        try (var read = tx.prepareStatement("""
                SELECT input_hash,status,result FROM integration.request_result
                WHERE run=? AND principal=? AND operation=? AND request_key=?
                """)) {
            key.bind(read);
            try (var rows = read.executeQuery()) {
                if (!rows.next()) return null;
                if (!hash.equals(rows.getString(1))) throw new KeyReused();
                return new Result(rows.getInt(2), (ObjectNode) MAPPER.readTree(rows.getString(3)));
            } catch (JsonProcessingException corrupt) {
                throw new SQLException("Invalid stored response", corrupt);
            }
        }
    }
}
