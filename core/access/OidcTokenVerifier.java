package bank.access;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.RSAPublicKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Cryptographic OIDC RS256 bearer-token verifier backed by Keycloak discovery and JWKS.
 * Caches only JWKS public keys and short-lived token verification metadata (never authorization grants).
 * Live PostgreSQL actor/person/grant/mandate checks are always executed per operation.
 */
public final class OidcTokenVerifier {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final String expectedIssuer;
    private final Set<String> allowedClients;
    private final HttpClient httpClient;
    private final Map<String, PublicKey> jwksCache = new ConcurrentHashMap<>();
    private final Map<String, CachedSession> sessionCache = new ConcurrentHashMap<>();
    private volatile String jwksUri;

    public OidcTokenVerifier(String expectedIssuer, Set<String> allowedClients) {
        this.expectedIssuer = Objects.requireNonNull(expectedIssuer, "expectedIssuer").replaceAll("/+$", "");
        this.allowedClients = allowedClients == null ? Collections.emptySet() : Set.copyOf(allowedClients);
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    /** Discovers OIDC endpoints and loads JWKS signing keys from the configured issuer. */
    public synchronized void refreshJwks() {
        try {
            String discoveryUrl = expectedIssuer + "/.well-known/openid-configuration";
            JsonNode discovery = fetchJson(discoveryUrl);
            String discoveredIssuer = discovery.path("issuer").asText("");
            if (!expectedIssuer.equals(discoveredIssuer)) {
                throw new IllegalStateException("Issuer mismatch from OIDC discovery");
            }
            String uri = discovery.path("jwks_uri").asText("");
            if (uri.isBlank()) {
                throw new IllegalStateException("OIDC discovery missing jwks_uri");
            }
            this.jwksUri = uri;
            JsonNode jwks = fetchJson(uri);
            Map<String, PublicKey> loaded = new HashMap<>();
            for (JsonNode keyNode : jwks.path("keys")) {
                if (!"RSA".equals(keyNode.path("kty").asText())) {
                    continue;
                }
                String use = keyNode.path("use").asText("sig");
                if (!"sig".equals(use)) {
                    continue;
                }
                String kid = keyNode.path("kid").asText("");
                String n = keyNode.path("n").asText("");
                String e = keyNode.path("e").asText("");
                if (kid.isBlank() || n.isBlank() || e.isBlank()) {
                    continue;
                }
                loaded.put(kid, buildRsaPublicKey(n, e));
            }
            jwksCache.clear();
            jwksCache.putAll(loaded);
        } catch (IOException | InterruptedException | GeneralSecurityException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("Failed to load OIDC discovery/JWKS", e);
        }
    }

    /**
     * Verifies an RS256 JWT access token against Keycloak's JWKS and validates issuer, client and expiry.
     * Throws AccessDeniedException(UNAUTHENTICATED) on any validation failure without leaking raw token data.
     */
    public VerifiedToken verify(String rawBearerToken, Instant now, UUID correlationId) {
        if (rawBearerToken == null || rawBearerToken.isBlank()) {
            throw new AccessDeniedException(
                    AccessDenialCode.UNAUTHENTICATED, correlationId, "authorization", "Missing bearer token");
        }
        String token = rawBearerToken.regionMatches(true, 0, "Bearer ", 0, 7)
                ? rawBearerToken.substring(7).trim()
                : rawBearerToken.trim();

        String[] parts = token.split("\\.", -1);
        if (parts.length != 3) {
            throw new AccessDeniedException(
                    AccessDenialCode.UNAUTHENTICATED, correlationId, "authorization", "Malformed JWT");
        }
        try {
            JsonNode header = MAPPER.readTree(Base64.getUrlDecoder().decode(parts[0]));
            JsonNode payload = MAPPER.readTree(Base64.getUrlDecoder().decode(parts[1]));
            String alg = header.path("alg").asText("");
            String kid = header.path("kid").asText("");
            if (!"RS256".equals(alg) || kid.isBlank()) {
                throw new AccessDeniedException(
                        AccessDenialCode.UNAUTHENTICATED, correlationId, "authorization", "Unsupported JWT algorithm");
            }

            PublicKey key = resolveKey(kid);
            if (key == null) {
                throw new AccessDeniedException(
                        AccessDenialCode.UNAUTHENTICATED, correlationId, "authorization", "Unknown signing key");
            }

            byte[] signingInput = (parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII);
            byte[] sigBytes = Base64.getUrlDecoder().decode(parts[2]);
            Signature verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(key);
            verifier.update(signingInput);
            if (!verifier.verify(sigBytes)) {
                throw new AccessDeniedException(
                        AccessDenialCode.UNAUTHENTICATED, correlationId, "authorization", "Invalid JWT signature");
            }

            String iss = payload.path("iss").asText("");
            if (!expectedIssuer.equals(iss)) {
                throw new AccessDeniedException(
                        AccessDenialCode.UNAUTHENTICATED, correlationId, "authorization", "Unexpected token issuer");
            }

            long expEpoch = payload.path("exp").asLong(0);
            if (expEpoch <= 0 || !now.isBefore(Instant.ofEpochSecond(expEpoch))) {
                throw new AccessDeniedException(
                        AccessDenialCode.UNAUTHENTICATED, correlationId, "authorization", "Expired access token");
            }

            long nbfEpoch = payload.path("nbf").asLong(0);
            if (nbfEpoch > 0 && now.isBefore(Instant.ofEpochSecond(nbfEpoch))) {
                throw new AccessDeniedException(
                        AccessDenialCode.UNAUTHENTICATED, correlationId, "authorization", "Token not yet valid");
            }

            String subject = payload.path("sub").asText("");
            if (subject.isBlank()) {
                throw new AccessDeniedException(
                        AccessDenialCode.UNAUTHENTICATED, correlationId, "authorization", "Missing token subject");
            }

            String azp = payload.path("azp").asText("");
            if (!"Bearer".equals(payload.path("typ").asText()) || !allowedClients.contains(azp)) {
                throw new AccessDeniedException(
                        AccessDenialCode.UNAUTHENTICATED, correlationId, "authorization", "Client not permitted");
            }

            String sid = payload.path("sid").asText(null);
            long iatEpoch = payload.path("iat").asLong(0);
            String acr = payload.path("acr").asText(null);
            VerifiedToken verified = new VerifiedToken(
                    iss,
                    subject,
                    sid,
                    azp,
                    iatEpoch > 0 ? Instant.ofEpochSecond(iatEpoch) : now,
                    Instant.ofEpochSecond(expEpoch),
                    acr);
            if (sid != null && !sid.isBlank()) {
                sessionCache.put(sid, new CachedSession(verified, now));
            }
            return verified;
        } catch (AccessDeniedException e) {
            throw e;
        } catch (IllegalArgumentException | IOException | GeneralSecurityException e) {
            throw new AccessDeniedException(
                    AccessDenialCode.UNAUTHENTICATED, correlationId, "authorization", "Token verification failed");
        }
    }

    /** Returns cached token metadata for a session ID if present and unexpired. Never implies authorization. */
    public VerifiedToken getCachedSession(String sessionId, Instant now) {
        if (sessionId == null || sessionId.isBlank()) {
            return null;
        }
        CachedSession cached = sessionCache.get(sessionId);
        if (cached == null || !now.isBefore(cached.token().expiresAt())) {
            sessionCache.remove(sessionId);
            return null;
        }
        return cached.token();
    }

    /** Evicts a cached session (for example on logout or kiosk timeout). */
    public void evictSession(String sessionId) {
        if (sessionId != null) {
            sessionCache.remove(sessionId);
        }
    }

    /** Evicts all cached sessions belonging to a subject. */
    public void evictSubject(String subject) {
        if (subject == null) {
            return;
        }
        sessionCache.entrySet().removeIf(e -> subject.equals(e.getValue().token().subject()));
    }

    private PublicKey resolveKey(String kid) {
        PublicKey cached = jwksCache.get(kid);
        if (cached != null) {
            return cached;
        }
        refreshJwks();
        return jwksCache.get(kid);
    }

    private JsonNode fetchJson(String url) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .GET()
                .timeout(Duration.ofSeconds(5))
                .header("Accept", "application/json")
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("HTTP " + resp.statusCode() + " from " + url);
        }
        return MAPPER.readTree(resp.body());
    }

    private static PublicKey buildRsaPublicKey(String nB64Url, String eB64Url) throws GeneralSecurityException {
        BigInteger modulus = new BigInteger(1, Base64.getUrlDecoder().decode(nB64Url));
        BigInteger exponent = new BigInteger(1, Base64.getUrlDecoder().decode(eB64Url));
        RSAPublicKeySpec spec = new RSAPublicKeySpec(modulus, exponent);
        return KeyFactory.getInstance("RSA").generatePublic(spec);
    }

    private record CachedSession(VerifiedToken token, Instant cachedAt) {}
}
