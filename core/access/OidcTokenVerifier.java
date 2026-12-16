package bank.access;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.security.spec.X509EncodedKeySpec;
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
 * Cryptographic OIDC bearer-token verifier backed by Keycloak discovery and JWKS.
 * Enforces crypto-agile EdDSA (Ed25519) and ECDSA (ES256/ES384) by default and
 * rejects legacy RSA (RS256) unless {@code BANK_ALLOW_LEGACY_RSA_JWT=true}.
 * Caches only JWKS public keys and short-lived token verification metadata (never authorization grants).
 * Live PostgreSQL actor/person/grant/mandate checks are always executed per operation.
 */
public final class OidcTokenVerifier {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final byte[] ED25519_SPKI_PREFIX = {
        0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00
    };

    public record JwkEntry(String kty, String alg, String crv, PublicKey key) {}

    private final String expectedIssuer;
    private final Set<String> allowedClients;
    private final boolean allowLegacyRsa;
    private final HttpClient httpClient;
    private final Map<String, JwkEntry> jwksCache = new ConcurrentHashMap<>();
    private final Map<String, CachedSession> sessionCache = new ConcurrentHashMap<>();
    private volatile String jwksUri;
    private volatile Instant lastRefresh = Instant.EPOCH;

    public OidcTokenVerifier(String expectedIssuer, Set<String> allowedClients) {
        this(
                expectedIssuer,
                allowedClients,
                "true".equalsIgnoreCase(System.getenv().getOrDefault("BANK_ALLOW_LEGACY_RSA_JWT", "false")));
    }

    public OidcTokenVerifier(String expectedIssuer, Set<String> allowedClients, boolean allowLegacyRsa) {
        this.expectedIssuer = Objects.requireNonNull(expectedIssuer, "expectedIssuer").replaceAll("/+$", "");
        this.allowedClients = allowedClients == null ? Collections.emptySet() : Set.copyOf(allowedClients);
        this.allowLegacyRsa = allowLegacyRsa;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    /** Discovers OIDC endpoints and loads JWKS signing keys from the configured issuer. */
    public synchronized void refreshJwks() {
        refreshJwks(false);
    }

    private synchronized void refreshJwks(boolean force) {
        Instant now = Instant.now();
        if (!force && Duration.between(lastRefresh, now).getSeconds() < 2 && !jwksCache.isEmpty()) {
            return;
        }
        try {
            String discoveryUrl = expectedIssuer + "/.well-known/openid-configuration";
            JsonNode discovery = fetchJson(discoveryUrl);
            String discoveredIssuer = discovery.path("issuer").asText("");
            if (!expectedIssuer.equals(discoveredIssuer)) {
                throw new IllegalStateException("Issuer mismatch from OIDC discovery");
            }
            String uri = discovery.path("jwks_uri").asText("");
            if (uri.isBlank() || !isSameIssuerOrigin(expectedIssuer, uri)) {
                throw new IllegalStateException("OIDC discovery invalid or cross-origin jwks_uri");
            }
            this.jwksUri = uri;
            JsonNode jwks = fetchJson(uri);
            Map<String, JwkEntry> loaded = new HashMap<>();
            for (JsonNode keyNode : jwks.path("keys")) {
                String kid = keyNode.path("kid").asText("");
                if (kid.isBlank()) {
                    continue;
                }
                JwkEntry entry = parseJwkEntry(keyNode, allowLegacyRsa);
                if (entry != null) {
                    loaded.put(kid, entry);
                }
            }
            jwksCache.clear();
            jwksCache.putAll(loaded);
            lastRefresh = Instant.now();
        } catch (IOException | InterruptedException | GeneralSecurityException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("Failed to load OIDC discovery/JWKS", e);
        }
    }

    /** Checks that JWT {@code aud} contains {@code bank-api}. */
    public static boolean hasExpectedAudience(JsonNode claims, String azp) {
        if (claims == null) return false;
        JsonNode audNode = claims.path("aud");
        if (audNode.isTextual()) {
            return "bank-api".equals(audNode.asText(""));
        }
        if (audNode.isArray()) {
            for (JsonNode item : audNode) {
                if ("bank-api".equals(item.asText(""))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isSameIssuerOrigin(String issuerStr, String jwksStr) {
        try {
            URI expected = URI.create(issuerStr);
            URI jwks = URI.create(jwksStr);
            String expScheme = expected.getScheme();
            String jwksScheme = jwks.getScheme();
            if (expScheme == null || !expScheme.equalsIgnoreCase(jwksScheme)) return false;
            String expHost = expected.getHost();
            String jwksHost = jwks.getHost();
            if (expHost == null || !expHost.equalsIgnoreCase(jwksHost)) return false;
            if (!"https".equalsIgnoreCase(jwksScheme)
                    && !"127.0.0.1".equals(jwksHost)
                    && !"localhost".equalsIgnoreCase(jwksHost)) {
                return false;
            }
            int expPort = expected.getPort() != -1 ? expected.getPort() : ("https".equalsIgnoreCase(expScheme) ? 443 : 80);
            int jwksPort = jwks.getPort() != -1 ? jwks.getPort() : ("https".equalsIgnoreCase(jwksScheme) ? 443 : 80);
            return expPort == jwksPort;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    /** Parses an active signing JWK entry (`OKP/Ed25519`, `EC/P-256`, `EC/P-384`, or opt-in `RSA`). */
    public static JwkEntry parseJwkEntry(JsonNode keyNode, boolean allowLegacyRsa)
            throws GeneralSecurityException {
        if (!"sig".equals(keyNode.path("use").asText("sig"))) {
            return null;
        }
        String kty = keyNode.path("kty").asText("");
        String jwkAlg = keyNode.path("alg").asText("");
        String crv = keyNode.path("crv").asText("");
        if ("OKP".equals(kty) && "Ed25519".equals(crv)) {
            String x = keyNode.path("x").asText("");
            if (x.isBlank()) return null;
            return new JwkEntry(kty, jwkAlg, crv, buildEd25519PublicKey(x));
        }
        if ("EC".equals(kty) && ("P-256".equals(crv) || "P-384".equals(crv))) {
            String x = keyNode.path("x").asText("");
            String y = keyNode.path("y").asText("");
            if (x.isBlank() || y.isBlank()) return null;
            return new JwkEntry(kty, jwkAlg, crv, buildEcPublicKey(crv, x, y));
        }
        if ("RSA".equals(kty) && allowLegacyRsa) {
            String n = keyNode.path("n").asText("");
            String e = keyNode.path("e").asText("");
            if (n.isBlank() || e.isBlank()) return null;
            return new JwkEntry(kty, jwkAlg, crv, buildRsaPublicKey(n, e));
        }
        return null;
    }

    /**
     * Verifies an EdDSA/ES256/ES384 (or opt-in RS256) JWT access token against Keycloak's JWKS
     * and validates issuer, client, algorithm pinning, and expiry.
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
            if (!isSupportedAlg(alg, allowLegacyRsa) || kid.isBlank()) {
                throw new AccessDeniedException(
                        AccessDenialCode.UNAUTHENTICATED, correlationId, "authorization", "Unsupported JWT algorithm");
            }

            JwkEntry entry = resolveKey(kid);
            if (entry == null || !matchesKeyType(alg, entry, allowLegacyRsa)) {
                throw new AccessDeniedException(
                        AccessDenialCode.UNAUTHENTICATED, correlationId, "authorization", "Unknown or mismatched signing key");
            }

            byte[] signingInput = (parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII);
            byte[] sigBytes = Base64.getUrlDecoder().decode(parts[2]);
            if (!verifySignature(alg, entry.key(), signingInput, sigBytes, allowLegacyRsa)) {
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
            if (!hasExpectedAudience(payload, azp)) {
                throw new AccessDeniedException(
                        AccessDenialCode.UNAUTHENTICATED, correlationId, "authorization", "Invalid JWT audience");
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
                if (sessionCache.size() >= 4096) {
                    sessionCache.entrySet().removeIf(e -> !now.isBefore(e.getValue().token().expiresAt()));
                    if (sessionCache.size() >= 4096) {
                        sessionCache.clear();
                    }
                }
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

    private JwkEntry resolveKey(String kid) {
        JwkEntry cached = jwksCache.get(kid);
        if (cached != null) {
            return cached;
        }
        refreshJwks();
        return jwksCache.get(kid);
    }

    public static boolean isSupportedAlg(String alg, boolean allowLegacyRsa) {
        return switch (alg) {
            case "EdDSA", "ES256", "ES384" -> true;
            case "RS256" -> allowLegacyRsa;
            default -> false;
        };
    }

    public static boolean matchesKeyType(String alg, JwkEntry entry, boolean allowLegacyRsa) {
        if (entry.alg() != null && !entry.alg().isBlank() && !entry.alg().equals(alg)) {
            return false;
        }
        return switch (alg) {
            case "EdDSA" -> "OKP".equals(entry.kty()) && "Ed25519".equals(entry.crv());
            case "ES256" -> "EC".equals(entry.kty()) && "P-256".equals(entry.crv());
            case "ES384" -> "EC".equals(entry.kty()) && "P-384".equals(entry.crv());
            case "RS256" -> allowLegacyRsa && "RSA".equals(entry.kty());
            default -> false;
        };
    }

    public static boolean verifySignature(
            String alg, PublicKey key, byte[] signingInput, byte[] sigBytes, boolean allowLegacyRsa)
            throws GeneralSecurityException {
        if ("EdDSA".equals(alg)) {
            if (sigBytes.length != 64) return false;
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(key);
            verifier.update(signingInput);
            return verifier.verify(sigBytes);
        }
        if ("ES256".equals(alg)) {
            if (sigBytes.length != 64) return false;
            Signature verifier = Signature.getInstance("SHA256withECDSA");
            verifier.initVerify(key);
            verifier.update(signingInput);
            return verifier.verify(p1363ToDer(sigBytes, 32));
        }
        if ("ES384".equals(alg)) {
            if (sigBytes.length != 96) return false;
            Signature verifier = Signature.getInstance("SHA384withECDSA");
            verifier.initVerify(key);
            verifier.update(signingInput);
            return verifier.verify(p1363ToDer(sigBytes, 48));
        }
        if ("RS256".equals(alg) && allowLegacyRsa) {
            Signature verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(key);
            verifier.update(signingInput);
            return verifier.verify(sigBytes);
        }
        return false;
    }

    private static byte[] p1363ToDer(byte[] sig, int partLen) {
        if (sig.length != partLen * 2) {
            throw new IllegalArgumentException("Invalid ECDSA P1363 signature length");
        }
        byte[] rRaw = new byte[partLen];
        byte[] sRaw = new byte[partLen];
        System.arraycopy(sig, 0, rRaw, 0, partLen);
        System.arraycopy(sig, partLen, sRaw, 0, partLen);
        BigInteger r = new BigInteger(1, rRaw);
        BigInteger s = new BigInteger(1, sRaw);
        if (r.signum() <= 0 || s.signum() <= 0) {
            throw new IllegalArgumentException("Zero ECDSA signature component");
        }
        byte[] rDer = r.toByteArray();
        byte[] sDer = s.toByteArray();
        int totalLen = 2 + rDer.length + 2 + sDer.length;
        ByteArrayOutputStream out = new ByteArrayOutputStream(2 + totalLen);
        out.write(0x30);
        out.write(totalLen);
        out.write(0x02);
        out.write(rDer.length);
        out.writeBytes(rDer);
        out.write(0x02);
        out.write(sDer.length);
        out.writeBytes(sDer);
        return out.toByteArray();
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

    private static PublicKey buildEd25519PublicKey(String xB64Url) throws GeneralSecurityException {
        byte[] raw = Base64.getUrlDecoder().decode(xB64Url);
        if (raw.length != 32) {
            throw new GeneralSecurityException("Invalid Ed25519 key length");
        }
        byte[] spki = new byte[ED25519_SPKI_PREFIX.length + raw.length];
        System.arraycopy(ED25519_SPKI_PREFIX, 0, spki, 0, ED25519_SPKI_PREFIX.length);
        System.arraycopy(raw, 0, spki, ED25519_SPKI_PREFIX.length, raw.length);
        return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(spki));
    }

    private static PublicKey buildEcPublicKey(String crv, String xB64Url, String yB64Url)
            throws GeneralSecurityException {
        int coordLen = "P-384".equals(crv) ? 48 : 32;
        byte[] xBytes = Base64.getUrlDecoder().decode(xB64Url);
        byte[] yBytes = Base64.getUrlDecoder().decode(yB64Url);
        if (xBytes.length == 0 || xBytes.length > coordLen || yBytes.length == 0 || yBytes.length > coordLen) {
            throw new GeneralSecurityException("Invalid EC JWK coordinate length");
        }
        AlgorithmParameters params = AlgorithmParameters.getInstance("EC");
        params.init(new ECGenParameterSpec("P-384".equals(crv) ? "secp384r1" : "secp256r1"));
        ECParameterSpec ecSpec = params.getParameterSpec(ECParameterSpec.class);
        ECPoint pt = new ECPoint(new BigInteger(1, xBytes), new BigInteger(1, yBytes));
        return KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(pt, ecSpec));
    }

    private static PublicKey buildRsaPublicKey(String nB64Url, String eB64Url) throws GeneralSecurityException {
        BigInteger modulus = new BigInteger(1, Base64.getUrlDecoder().decode(nB64Url));
        BigInteger exponent = new BigInteger(1, Base64.getUrlDecoder().decode(eB64Url));
        RSAPublicKeySpec spec = new RSAPublicKeySpec(modulus, exponent);
        return KeyFactory.getInstance("RSA").generatePublic(spec);
    }

    private record CachedSession(VerifiedToken token, Instant cachedAt) {}
}
