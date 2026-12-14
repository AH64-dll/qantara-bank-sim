package bank.bootstrap;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * Resolves authenticated Keycloak subjects to unique synthetic (run, actor, person) identities
 * and persists hashed HttpOnly browser sessions in PostgreSQL across server restarts.
 */
public final class SessionStore {
    private static final SecureRandom RNG = new SecureRandom();
    private static final Duration SESSION_TTL = Duration.ofMinutes(30);

    public record AuthenticatedActor(
            UUID runId,
            UUID actorId,
            UUID personId,
            String subject,
            String alias,
            String clientId,
            String policy) {}

    private final DataSource dataSource;

    public SessionStore(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
    }

    /** Resolve a cryptographically verified Keycloak subject uniquely to an active run and actor. */
    public AuthenticatedActor resolveSubject(String subject, String clientId) throws SQLException {
        try (Connection conn = dataSource.getConnection()) {
            return resolveSubject(conn, subject, clientId);
        }
    }

    public AuthenticatedActor resolveSubject(Connection conn, String subject, String clientId) throws SQLException {
        String sql = """
                SELECT a.run, a.id, a.person, a.status, p.alias, p.status, r.policy
                FROM organization.actor a
                JOIN integration.run r ON r.id = a.run
                LEFT JOIN organization.person p ON p.run = a.run AND p.id = a.person
                WHERE a.subject = ?
                """;
        AuthenticatedActor found = null;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, subject);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (found != null) {
                        throw new KeycloakVerifier.AuthException("Subject maps to multiple simulation runs");
                    }
                    String actorStatus = rs.getString(4);
                    String personStatus = rs.getString(6);
                    if (!"ACTIVE".equals(actorStatus) || (rs.getObject(3) != null && !"ACTIVE".equals(personStatus))) {
                        throw new KeycloakVerifier.AuthException("Actor is not active");
                    }
                    found = new AuthenticatedActor(
                            (UUID) rs.getObject(1),
                            (UUID) rs.getObject(2),
                            (UUID) rs.getObject(3),
                            subject,
                            rs.getString(5) != null ? rs.getString(5) : subject,
                            clientId,
                            rs.getString(7));
                }
            }
        }
        if (found == null) {
            throw new KeycloakVerifier.AuthException("Unknown simulation subject");
        }
        return found;
    }

    public String createSession(AuthenticatedActor actor, Instant tokenExp) throws SQLException {
        byte[] raw = new byte[32];
        RNG.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        String hash = sha256Hex(token);
        Instant cap = Instant.now().plus(SESSION_TTL);
        Instant expires = tokenExp != null && tokenExp.isBefore(cap) ? tokenExp : cap;
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("""
                     INSERT INTO integration.browser_session (token_sha256, run, actor, subject, client_id, expires_at)
                     VALUES (?, ?, ?, ?, ?, ?)
                     """)) {
            ps.setString(1, hash);
            ps.setObject(2, actor.runId());
            ps.setObject(3, actor.actorId());
            ps.setString(4, actor.subject());
            ps.setString(5, actor.clientId());
            ps.setTimestamp(6, Timestamp.from(expires));
            ps.executeUpdate();
        }
        return token;
    }

    public Optional<AuthenticatedActor> findSession(String rawToken) throws SQLException {
        if (rawToken == null || rawToken.isBlank()) {
            return Optional.empty();
        }
        String hash = sha256Hex(rawToken);
        String sql = """
                SELECT s.run, s.actor, a.person, s.subject, COALESCE(p.alias, s.subject),
                       s.client_id, r.policy, a.status, p.status, s.expires_at
                FROM integration.browser_session s
                JOIN integration.run r ON r.id = s.run
                JOIN organization.actor a ON a.run = s.run AND a.id = s.actor
                LEFT JOIN organization.person p ON p.run = a.run AND p.id = a.person
                WHERE s.token_sha256 = ?
                """;
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, hash);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                Instant expiresAt = rs.getTimestamp(10).toInstant();
                if (!expiresAt.isAfter(Instant.now())) {
                    deleteSession(rawToken);
                    return Optional.empty();
                }
                if (!"ACTIVE".equals(rs.getString(8))
                        || (rs.getObject(3) != null && !"ACTIVE".equals(rs.getString(9)))) {
                    return Optional.empty();
                }
                return Optional.of(new AuthenticatedActor(
                        (UUID) rs.getObject(1),
                        (UUID) rs.getObject(2),
                        (UUID) rs.getObject(3),
                        rs.getString(4),
                        rs.getString(5),
                        rs.getString(6),
                        rs.getString(7)));
            }
        }
    }

    public void deleteSession(String rawToken) throws SQLException {
        if (rawToken == null || rawToken.isBlank()) return;
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("DELETE FROM integration.browser_session WHERE token_sha256 = ?")) {
            ps.setString(1, sha256Hex(rawToken));
            ps.executeUpdate();
        }
    }

    public static String sha256Hex(String value) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
