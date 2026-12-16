package bank.bootstrap;

import bank.access.OidcTokenVerifier;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Cryptographic OIDC JWT verifier and PKCE authorization-code client targeting Keycloak.
 * Enforces EdDSA (Ed25519) / ES256 / ES384 by default and rejects RS256 unless
 * {@code BANK_ALLOW_LEGACY_RSA_JWT=true}. Never trusts unsigned tokens, wrong issuers,
 * non-Bearer token types, or disallowed client IDs.
 */
public final class KeycloakVerifier {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Set<String> ALLOWED_CLIENTS = Set.of("bank-web", "bank-ops", "bank-audit", "bank-kiosk", "bank-worker");
    private static final String IPV4_OCTET = "(?:25[0-5]|2[0-4][0-9]|1[0-9][0-9]|[1-9]?[0-9])";
    private static final Pattern PRIVATE_IPV4 = Pattern.compile(
            "^(?:10\\." + IPV4_OCTET + "|192\\.168|172\\.(?:1[6-9]|2[0-9]|3[0-1]))\\."
                    + IPV4_OCTET + "\\." + IPV4_OCTET + "$");

    public record VerifiedToken(String subject, String clientId, Instant expiresAt, String preferredUsername) {}

    public static final class AuthException extends RuntimeException {
        public AuthException(String message) { super(message); }
    }

    private final String issuer;
    private final String internalIssuer;
    private final boolean allowLegacyRsa;
    private final URI jwksUri;
    private final URI tokenUri;
    private final URI authUri;
    private final HttpClient http;
    private final Map<String, OidcTokenVerifier.JwkEntry> jwksCache = new ConcurrentHashMap<>();
    private volatile Instant lastRefresh = Instant.EPOCH;

    public KeycloakVerifier(String issuer) {
        this(issuer, null);
    }

    public KeycloakVerifier(String issuer, String internalIssuer) {
        this(
                issuer,
                internalIssuer,
                "true".equalsIgnoreCase(System.getenv().getOrDefault("BANK_ALLOW_LEGACY_RSA_JWT", "false")));
    }

    public KeycloakVerifier(String issuer, String internalIssuer, boolean allowLegacyRsa) {
        this.allowLegacyRsa = allowLegacyRsa;
        this.issuer = Objects.requireNonNull(issuer, "issuer").replaceAll("/+$", "");
        URI parsed = URI.create(this.issuer);
        if (!"https".equals(parsed.getScheme())
                && (!"http".equals(parsed.getScheme())
                || (!"127.0.0.1".equals(parsed.getHost()) && !"localhost".equals(parsed.getHost())))) {
            throw new IllegalArgumentException("Refusing insecure non-loopback OIDC issuer: " + issuer);
        }
        String backchannel = (internalIssuer != null && !internalIssuer.isBlank())
                ? internalIssuer.replaceAll("/+$", "")
                : this.issuer;
        URI internalParsed = URI.create(backchannel);
        if (!"https".equals(internalParsed.getScheme())
                && (!"http".equals(internalParsed.getScheme()) || !isPermittedInternalHost(internalParsed.getHost()))) {
            throw new IllegalArgumentException("Refusing unsafe internal OIDC issuer: " + backchannel);
        }
        this.internalIssuer = backchannel;
        this.jwksUri = URI.create(this.internalIssuer + "/protocol/openid-connect/certs");
        this.tokenUri = URI.create(this.internalIssuer + "/protocol/openid-connect/token");
        this.authUri = URI.create(this.issuer + "/protocol/openid-connect/auth");
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    private static boolean isPermittedInternalHost(String host) {
        if (host == null || host.isBlank()) return false;
        return "127.0.0.1".equals(host)
                || "localhost".equals(host)
                || "identity".equals(host)
                || "keycloak".equals(host)
                || host.endsWith(".local")
                || host.endsWith(".internal")
                || host.endsWith(".svc")
                || PRIVATE_IPV4.matcher(host).matches();
    }

    public String issuer() { return issuer; }

    public String buildAuthorizeUrl(String clientId, String redirectUri, String state, String codeChallenge, String locale) {
        if (!ALLOWED_CLIENTS.contains(clientId)) {
            throw new AuthException("Unsupported OIDC client");
        }
        return authUri + "?response_type=code"
                + "&client_id=" + enc(clientId)
                + "&redirect_uri=" + enc(redirectUri)
                + "&scope=" + enc("openid profile")
                + "&state=" + enc(state)
                + "&code_challenge=" + enc(codeChallenge)
                + "&code_challenge_method=S256"
                + "&ui_locales=" + enc("ar".equals(locale) ? "ar" : "en");
    }

    public VerifiedToken exchangeAuthorizationCode(String clientId, String code, String redirectUri, String codeVerifier) {
        if (!ALLOWED_CLIENTS.contains(clientId)) {
            throw new AuthException("Unsupported OIDC client");
        }
        String form = "grant_type=authorization_code"
                + "&client_id=" + enc(clientId)
                + "&code=" + enc(code)
                + "&redirect_uri=" + enc(redirectUri)
                + "&code_verifier=" + enc(codeVerifier);
        HttpRequest req = HttpRequest.newBuilder(tokenUri)
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form))
                .build();
        try {
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                throw new AuthException("OIDC code exchange failed");
            }
            JsonNode json = MAPPER.readTree(resp.body());
            String accessToken = json.path("access_token").asText("");
            if (accessToken.isBlank()) {
                throw new AuthException("Missing access_token in token response");
            }
            return verifyAccessToken(accessToken);
        } catch (IOException | InterruptedException ex) {
            if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new AuthException("OIDC token endpoint unreachable");
        }
    }

    public VerifiedToken exchangePasswordGrant(String clientId, String username, String password) {
        if (!ALLOWED_CLIENTS.contains(clientId) || "bank-kiosk".equals(clientId) || "bank-worker".equals(clientId)) {
            throw new AuthException("Unsupported OIDC client for interactive login");
        }
        if (username == null || username.isBlank() || password == null || password.isBlank()) {
            throw new AuthException("Missing OIDC credentials");
        }
        String form = "grant_type=password"
                + "&client_id=" + enc(clientId)
                + "&username=" + enc(username)
                + "&password=" + enc(password)
                + "&scope=" + enc("openid profile");
        HttpRequest req = HttpRequest.newBuilder(tokenUri)
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form))
                .build();
        try {
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                throw new AuthException("OIDC password exchange failed");
            }
            JsonNode json = MAPPER.readTree(resp.body());
            String accessToken = json.path("access_token").asText("");
            if (accessToken.isBlank()) {
                throw new AuthException("Missing access_token in token response");
            }
            return verifyAccessToken(accessToken);
        } catch (IOException | InterruptedException ex) {
            if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new AuthException("OIDC token endpoint unreachable");
        }
    }

    public VerifiedToken verifyAccessToken(String jwt) {
        if (jwt == null || jwt.isBlank()) {
            throw new AuthException("Missing bearer token");
        }
        String[] parts = jwt.split("\\.", -1);
        if (parts.length != 3) {
            throw new AuthException("Malformed JWT");
        }
        try {
            JsonNode header = MAPPER.readTree(Base64.getUrlDecoder().decode(parts[0]));
            JsonNode claims = MAPPER.readTree(Base64.getUrlDecoder().decode(parts[1]));
            byte[] sigBytes = Base64.getUrlDecoder().decode(parts[2]);

            String alg = header.path("alg").asText("");
            String kid = header.path("kid").asText("");
            if (!OidcTokenVerifier.isSupportedAlg(alg, allowLegacyRsa) || kid.isBlank()) {
                throw new AuthException("Unsupported JWT algorithm or missing kid");
            }
            OidcTokenVerifier.JwkEntry entry = resolveKey(kid);
            if (entry == null || !OidcTokenVerifier.matchesKeyType(alg, entry, allowLegacyRsa)) {
                throw new AuthException("Unknown or mismatched signing key");
            }
            byte[] signingInput = (parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII);
            if (!OidcTokenVerifier.verifySignature(alg, entry.key(), signingInput, sigBytes, allowLegacyRsa)) {
                throw new AuthException("Invalid JWT signature");
            }

            if (!issuer.equals(claims.path("iss").asText(""))) {
                throw new AuthException("JWT issuer mismatch");
            }
            String typ = claims.path("typ").asText("");
            if (!"Bearer".equalsIgnoreCase(typ)) {
                throw new AuthException("Invalid JWT token type");
            }
            Instant now = Instant.now();
            long exp = claims.path("exp").asLong(0L);
            if (exp <= now.getEpochSecond()) {
                throw new AuthException("JWT expired");
            }
            long nbf = claims.path("nbf").asLong(0L);
            if (nbf > now.getEpochSecond() + 30L) {
                throw new AuthException("JWT not yet valid");
            }
            String azp = claims.path("azp").asText("");
            if (!ALLOWED_CLIENTS.contains(azp)) {
                throw new AuthException("Disallowed OIDC client");
            }
            if (!OidcTokenVerifier.hasExpectedAudience(claims, azp)) {
                throw new AuthException("Invalid JWT audience");
            }
            String sub = claims.path("sub").asText("");
            if (sub.isBlank()) {
                throw new AuthException("Missing JWT subject");
            }
            String username = claims.path("preferred_username").asText("");
            return new VerifiedToken(sub, azp, Instant.ofEpochSecond(exp), username);
        } catch (AuthException ex) {
            throw ex;
        } catch (IllegalArgumentException | IOException | GeneralSecurityException ex) {
            throw new AuthException("JWT verification failed");
        }
    }

    private OidcTokenVerifier.JwkEntry resolveKey(String kid) {
        OidcTokenVerifier.JwkEntry cached = jwksCache.get(kid);
        if (cached != null) return cached;
        refreshJwks();
        return jwksCache.get(kid);
    }

    private synchronized void refreshJwks() {
        Instant now = Instant.now();
        if (Duration.between(lastRefresh, now).getSeconds() < 2 && !jwksCache.isEmpty()) {
            return;
        }
        HttpRequest req = HttpRequest.newBuilder(jwksUri).timeout(Duration.ofSeconds(5)).GET().build();
        try {
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                throw new AuthException("Unable to load Keycloak JWKS");
            }
            JsonNode root = MAPPER.readTree(resp.body());
            Map<String, OidcTokenVerifier.JwkEntry> fresh = new ConcurrentHashMap<>();
            for (JsonNode k : root.path("keys")) {
                String kid = k.path("kid").asText("");
                if (kid.isBlank()) continue;
                OidcTokenVerifier.JwkEntry entry = OidcTokenVerifier.parseJwkEntry(k, allowLegacyRsa);
                if (entry != null) {
                    fresh.put(kid, entry);
                }
            }
            if (!fresh.isEmpty()) {
                jwksCache.keySet().retainAll(fresh.keySet());
                jwksCache.putAll(fresh);
            }
            lastRefresh = now;
        } catch (IOException | InterruptedException | GeneralSecurityException ex) {
            if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new AuthException("Failed to fetch JWKS");
        }
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
