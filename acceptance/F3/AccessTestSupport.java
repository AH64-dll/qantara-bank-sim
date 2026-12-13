package bank.access;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.UUID;

final class AccessTestSupport {

    static final ObjectMapper MAPPER = new ObjectMapper();
    static final String SAMPLE_DIGEST = "0".repeat(64);
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private AccessTestSupport() {}

    static String requireEnv(String name) {
        String val = System.getenv(name);
        if (val == null || val.isBlank()) {
            throw new IllegalStateException(
                    "Missing required test environment variable " + name
                            + " (source deploy/local/test-db or run ./verify F3)");
        }
        return val;
    }

    static Connection openConnection() throws SQLException {
        return DriverManager.getConnection(
                requireEnv("BANK_DB_URL"),
                requireEnv("BANK_DB_USER"),
                requireEnv("BANK_DB_PASSWORD"));
    }

    static ConnectionSupplier connectionSupplier() {
        return AccessTestSupport::openConnection;
    }

    static UUID createRun(Connection conn, String entity) throws SQLException {
        UUID runId = UUID.randomUUID();
        createRunWithId(conn, runId, entity);
        return runId;
    }

    static void createRunWithId(Connection conn, UUID runId, String entity) throws SQLException {
        String sql = """
                INSERT INTO integration.run (id, entity, calendar, policy, fixture_digest)
                VALUES (?, ?, 'Africa/Cairo', 'ORG-1', ?)
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setString(2, entity);
            ps.setString(3, SAMPLE_DIGEST);
            ps.executeUpdate();
        }
    }

    static JsonNode readProvisionedIdpFixture() throws IOException {
        String path = requireEnv("BANK_F3_IDP_FIXTURE");
        return MAPPER.readTree(Files.readString(Path.of(path), StandardCharsets.UTF_8));
    }

    static String fetchKeycloakAccessToken(String clientId, String username, String password)
            throws IOException, InterruptedException {
        String issuer = requireEnv("BANK_ISSUER").replaceAll("/+$", "");
        String tokenUrl = issuer + "/protocol/openid-connect/token";
        String form = "grant_type=password"
                + "&client_id=" + URLEncoder.encode(clientId, StandardCharsets.UTF_8)
                + "&username=" + URLEncoder.encode(username, StandardCharsets.UTF_8)
                + "&password=" + URLEncoder.encode(password, StandardCharsets.UTF_8);
        HttpRequest req = HttpRequest.newBuilder(URI.create(tokenUrl))
                .POST(HttpRequest.BodyPublishers.ofString(form))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .build();
        HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) {
            throw new IllegalStateException("Keycloak token endpoint returned HTTP " + resp.statusCode());
        }
        JsonNode json = MAPPER.readTree(resp.body());
        String token = json.path("access_token").asText("");
        if (token.isBlank()) {
            throw new IllegalStateException("Keycloak token response missing access_token");
        }
        return token;
    }
}
