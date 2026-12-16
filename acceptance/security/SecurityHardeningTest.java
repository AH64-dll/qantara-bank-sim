package bank.bootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bank.access.AccessDeniedException;
import bank.access.OidcTokenVerifier;
import bank.integration.WriterFenceService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/**
 * Automated Round-1 security gate tests covering Zero-RSA OIDC verification,
 * SSRF/issuer protections, HTTP CSP/CORS/CSRF security headers, Secure cookie flags,
 * disabled test fault routes, fail-closed writer fencing, and 0600 key storage.
 */
final class SecurityHardeningTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Base64.Encoder B64U = Base64.getUrlEncoder().withoutPadding();

    @Test
    void zeroRsaOidcEnforcesEdDsaAndEs256RejectsRs256AndConfusionAttacks() throws Exception {
        KeyPairGenerator edGen = KeyPairGenerator.getInstance("Ed25519");
        KeyPair edKp = edGen.generateKeyPair();
        KeyPair edWrongKp = edGen.generateKeyPair();
        byte[] edSpki = edKp.getPublic().getEncoded();
        byte[] edRawPub = Arrays.copyOfRange(edSpki, edSpki.length - 32, edSpki.length);

        KeyPairGenerator ecGen = KeyPairGenerator.getInstance("EC");
        ecGen.initialize(256);
        KeyPair ecKp = ecGen.generateKeyPair();
        ECPublicKey ecPub = (ECPublicKey) ecKp.getPublic();
        byte[] ecX = unsignedFixed(ecPub.getW().getAffineX(), 32);
        byte[] ecY = unsignedFixed(ecPub.getW().getAffineY(), 32);

        KeyPairGenerator rsaGen = KeyPairGenerator.getInstance("RSA");
        rsaGen.initialize(2048);
        KeyPair rsaKp = rsaGen.generateKeyPair();
        RSAPublicKey rsaPub = (RSAPublicKey) rsaKp.getPublic();

        HttpServer oidc = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 16);
        oidc.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        int oidcPort = oidc.getAddress().getPort();
        String issuer = "http://127.0.0.1:" + oidcPort + "/realms/bank-sim";

        ObjectNode jwks = MAPPER.createObjectNode();
        ArrayNode keys = jwks.putArray("keys");
        keys.addObject()
                .put("kid", "ed-1").put("kty", "OKP").put("use", "sig")
                .put("alg", "EdDSA").put("crv", "Ed25519").put("x", B64U.encodeToString(edRawPub));
        keys.addObject()
                .put("kid", "es-1").put("kty", "EC").put("use", "sig")
                .put("alg", "ES256").put("crv", "P-256")
                .put("x", B64U.encodeToString(ecX)).put("y", B64U.encodeToString(ecY));
        keys.addObject()
                .put("kid", "rsa-1").put("kty", "RSA").put("use", "sig").put("alg", "RS256")
                .put("n", B64U.encodeToString(unsignedBytes(rsaPub.getModulus())))
                .put("e", B64U.encodeToString(unsignedBytes(rsaPub.getPublicExponent())));
        byte[] jwksBytes = MAPPER.writeValueAsBytes(jwks);

        ObjectNode disco = MAPPER.createObjectNode()
                .put("issuer", issuer)
                .put("jwks_uri", issuer + "/protocol/openid-connect/certs");
        byte[] discoBytes = MAPPER.writeValueAsBytes(disco);

        oidc.createContext("/realms/bank-sim/.well-known/openid-configuration", ex -> {
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, discoBytes.length);
            ex.getResponseBody().write(discoBytes);
            ex.close();
        });
        AtomicInteger jwksHits = new AtomicInteger();
        oidc.createContext("/realms/bank-sim/protocol/openid-connect/certs", ex -> {
            jwksHits.incrementAndGet();
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, jwksBytes.length);
            ex.getResponseBody().write(jwksBytes);
            ex.close();
        });
        oidc.start();

        try {
            long exp = Instant.now().plusSeconds(600).getEpochSecond();
            String edJwt = signJwt("EdDSA", "ed-1", issuer, "actor-ed", "bank-web", "Bearer", exp, edKp.getPrivate());
            String esJwt = signJwt("ES256", "es-1", issuer, "actor-es", "bank-ops", "Bearer", exp, ecKp.getPrivate());
            String rsJwt = signJwt("RS256", "rsa-1", issuer, "actor-rsa", "bank-web", "Bearer", exp, rsaKp.getPrivate());
            String wrongSigEd = signJwt("EdDSA", "ed-1", issuer, "actor-ed", "bank-web", "Bearer", exp, edWrongKp.getPrivate());
            String noneJwt = B64U.encodeToString("{\"alg\":\"none\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8))
                    + "." + B64U.encodeToString(("{\"iss\":\"" + issuer + "\",\"sub\":\"x\",\"azp\":\"bank-web\",\"typ\":\"Bearer\",\"exp\":" + exp + "}").getBytes(StandardCharsets.UTF_8))
                    + ".";
            String algConfuseEsWithOkp = signJwt("ES256", "ed-1", issuer, "actor-es", "bank-web", "Bearer", exp, ecKp.getPrivate());
            String expiredJwt = signJwt("EdDSA", "ed-1", issuer, "actor-ed", "bank-web", "Bearer", Instant.now().minusSeconds(30).getEpochSecond(), edKp.getPrivate());
            String wrongTypJwt = signJwt("EdDSA", "ed-1", issuer, "actor-ed", "bank-web", "Refresh", exp, edKp.getPrivate());
            String wrongIssJwt = signJwt("EdDSA", "ed-1", "http://127.0.0.1:" + oidcPort + "/realms/evil", "actor-ed", "bank-web", "Bearer", exp, edKp.getPrivate());
            String badClientJwt = signJwt("EdDSA", "ed-1", issuer, "actor-ed", "untrusted-client", "Bearer", exp, edKp.getPrivate());
            String wrongAudJwt = signJwtWithAud("EdDSA", "ed-1", issuer, "actor-ed", "bank-web", "Bearer", "other-service", exp, edKp.getPrivate());
            String azpOnlyAudJwt = signJwtWithAud("EdDSA", "ed-1", issuer, "actor-ed", "bank-web", "Bearer", "bank-web", exp, edKp.getPrivate());
            String missingAudJwt = signJwtWithAud("EdDSA", "ed-1", issuer, "actor-ed", "bank-web", "Bearer", null, exp, edKp.getPrivate());

            // 1. KeycloakVerifier default (Zero-RSA + strict bank-api aud check)
            KeycloakVerifier strictKc = new KeycloakVerifier(issuer, issuer, false);
            assertEquals("actor-ed", strictKc.verifyAccessToken(edJwt).subject());
            assertEquals("actor-es", strictKc.verifyAccessToken(esJwt).subject());
            assertThrows(KeycloakVerifier.AuthException.class, () -> strictKc.verifyAccessToken(rsJwt));
            assertThrows(KeycloakVerifier.AuthException.class, () -> strictKc.verifyAccessToken(wrongSigEd));
            assertThrows(KeycloakVerifier.AuthException.class, () -> strictKc.verifyAccessToken(noneJwt));
            assertThrows(KeycloakVerifier.AuthException.class, () -> strictKc.verifyAccessToken(algConfuseEsWithOkp));
            assertThrows(KeycloakVerifier.AuthException.class, () -> strictKc.verifyAccessToken(expiredJwt));
            assertThrows(KeycloakVerifier.AuthException.class, () -> strictKc.verifyAccessToken(wrongTypJwt));
            assertThrows(KeycloakVerifier.AuthException.class, () -> strictKc.verifyAccessToken(wrongIssJwt));
            assertThrows(KeycloakVerifier.AuthException.class, () -> strictKc.verifyAccessToken(badClientJwt));
            assertThrows(KeycloakVerifier.AuthException.class, () -> strictKc.verifyAccessToken(wrongAudJwt));
            assertThrows(KeycloakVerifier.AuthException.class, () -> strictKc.verifyAccessToken(azpOnlyAudJwt));
            assertThrows(KeycloakVerifier.AuthException.class, () -> strictKc.verifyAccessToken(missingAudJwt));
            assertThrows(KeycloakVerifier.AuthException.class, () -> strictKc.verifyAccessToken(edJwt + "."));

            // Opt-in legacy RSA ONLY when explicitly enabled
            KeycloakVerifier compatKc = new KeycloakVerifier(issuer, issuer, true);
            assertEquals("actor-rsa", compatKc.verifyAccessToken(rsJwt).subject());

            // 2. OidcTokenVerifier default (Zero-RSA + strict bank-api aud check)
            OidcTokenVerifier strictOidc = new OidcTokenVerifier(issuer, Set.of("bank-web", "bank-ops"), false);
            UUID cid = UUID.randomUUID();
            Instant now = Instant.now();
            assertEquals("actor-ed", strictOidc.verify(edJwt, now, cid).subject());
            assertEquals("actor-es", strictOidc.verify(esJwt, now, cid).subject());
            assertThrows(AccessDeniedException.class, () -> strictOidc.verify(rsJwt, now, cid));
            assertThrows(AccessDeniedException.class, () -> strictOidc.verify(wrongSigEd, now, cid));
            assertThrows(AccessDeniedException.class, () -> strictOidc.verify(noneJwt, now, cid));
            assertThrows(AccessDeniedException.class, () -> strictOidc.verify(algConfuseEsWithOkp, now, cid));
            assertThrows(AccessDeniedException.class, () -> strictOidc.verify(expiredJwt, now, cid));
            assertThrows(AccessDeniedException.class, () -> strictOidc.verify(wrongTypJwt, now, cid));
            assertThrows(AccessDeniedException.class, () -> strictOidc.verify(wrongIssJwt, now, cid));
            assertThrows(AccessDeniedException.class, () -> strictOidc.verify(badClientJwt, now, cid));
            assertThrows(AccessDeniedException.class, () -> strictOidc.verify(wrongAudJwt, now, cid));
            assertThrows(AccessDeniedException.class, () -> strictOidc.verify(azpOnlyAudJwt, now, cid));
            assertThrows(AccessDeniedException.class, () -> strictOidc.verify(missingAudJwt, now, cid));

            int beforeUnknown = jwksHits.get();
            for (String unknownKid : Set.of("missing-1", "missing-2", "missing-3")) {
                String unkJwt = signJwt("EdDSA", unknownKid, issuer, "actor-ed", "bank-web", "Bearer", exp, edKp.getPrivate());
                assertThrows(AccessDeniedException.class, () -> strictOidc.verify(unkJwt, now, cid));
            }
            assertTrue(jwksHits.get() - beforeUnknown <= 1, "Unknown kid JWKS refresh must be throttled");

            OidcTokenVerifier compatOidc = new OidcTokenVerifier(issuer, Set.of("bank-web", "bank-ops"), true);
            assertEquals("actor-rsa", compatOidc.verify(rsJwt, now, cid).subject());
            assertNull(OidcTokenVerifier.parseJwkEntry(keys.get(2), false));
            assertNotNull(OidcTokenVerifier.parseJwkEntry(keys.get(2), true));

            // 3. Discovery jwks_uri origin mismatch rejected
            HttpServer badDiscoSrv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 4);
            badDiscoSrv.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            String badIssuer = "http://127.0.0.1:" + badDiscoSrv.getAddress().getPort() + "/realms/bank-sim";
            byte[] crossOriginDisco = MAPPER.writeValueAsBytes(MAPPER.createObjectNode()
                    .put("issuer", badIssuer)
                    .put("jwks_uri", "http://127.0.0.1:" + oidcPort + "/realms/bank-sim/protocol/openid-connect/certs"));
            badDiscoSrv.createContext("/realms/bank-sim/.well-known/openid-configuration", ex -> {
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(200, crossOriginDisco.length);
                ex.getResponseBody().write(crossOriginDisco);
                ex.close();
            });
            badDiscoSrv.start();
            try {
                OidcTokenVerifier badUriVerifier = new OidcTokenVerifier(badIssuer, Set.of("bank-web"), false);
                assertThrows(IllegalStateException.class, badUriVerifier::refreshJwks);
            } finally {
                badDiscoSrv.stop(0);
            }
        } finally {
            oidc.stop(0);
        }
    }

    @Test
    void keycloakVerifierBlocksSsrfAndRemoteHttpIssuers() {
        assertThrows(IllegalArgumentException.class, () -> new KeycloakVerifier("http://bank.example.com/realms/bank-sim"));
        assertThrows(IllegalArgumentException.class, () -> new KeycloakVerifier("https://sso.bank.local/realms/bank-sim", "http://169.254.169.254/latest/meta-data"));
        assertThrows(IllegalArgumentException.class, () -> new KeycloakVerifier("https://sso.bank.local/realms/bank-sim", "http://10.999.0.1/realms/bank-sim"));
        KeycloakVerifier validPrivate = new KeycloakVerifier("https://sso.bank.local/realms/bank-sim", "http://10.20.30.40/realms/bank-sim");
        assertEquals("https://sso.bank.local/realms/bank-sim", validPrivate.issuer());
    }

    @Test
    void httpHeadersCspCookiesAndCsrfEnforcedCorrectly() {
        Headers h = new Headers();
        InstitutionalServer.applySecurityHeaders(h, true);
        assertEquals("nosniff", h.getFirst("X-Content-Type-Options"));
        assertEquals("DENY", h.getFirst("X-Frame-Options"));
        assertEquals("no-referrer", h.getFirst("Referrer-Policy"));
        assertTrue(h.getFirst("Permissions-Policy").contains("payment=()"));
        String csp = h.getFirst("Content-Security-Policy");
        assertNotNull(csp);
        assertTrue(csp.contains("script-src 'self'"), csp);
        assertTrue(csp.contains("frame-ancestors 'none'"), csp);
        assertFalse(csp.contains("script-src 'self' 'unsafe-inline'"), csp);

        HttpExchange plainEx = mockExchange(new Headers());
        String httpCookie = InstitutionalServer.sessionCookieHeader(plainEx, "http://127.0.0.1:8080", "tok", -1);
        assertTrue(httpCookie.contains("HttpOnly; SameSite=Lax"));
        assertFalse(httpCookie.contains("; Secure"));

        Headers xfpHeaders = new Headers();
        xfpHeaders.set("X-Forwarded-Proto", "https");
        HttpExchange tlsProxyEx = mockExchange(xfpHeaders);
        assertTrue(InstitutionalServer.sessionCookieHeader(tlsProxyEx, "http://127.0.0.1:8080", "tok", -1).contains("; Secure"));
        assertTrue(InstitutionalServer.sessionCookieHeader(plainEx, "https://127.0.0.1:8443", "tok", -1).contains("; Secure"));
        HttpExchange remoteSpoofEx = mockExchange(xfpHeaders, "198.51.100.10");
        assertFalse(InstitutionalServer.sessionCookieHeader(remoteSpoofEx, "http://bank.internal", "tok", -1).contains("; Secure"));

        assertEquals("/", InstitutionalServer.sanitizeReturnTo("/\\evil.com"));
        assertEquals("/", InstitutionalServer.sanitizeReturnTo("/a\r\nb"));
        assertEquals("/", InstitutionalServer.sanitizeReturnTo("//evil.com"));
        assertEquals("/web/?app=personal", InstitutionalServer.sanitizeReturnTo("/web/?app=personal"));

        Headers loopbackOriginHeaders = new Headers();
        loopbackOriginHeaders.set("Origin", "http://127.0.0.1:8080");
        assertThrows(KeycloakVerifier.AuthException.class,
                () -> InstitutionalServer.enforceCookieOrigin(mockExchange(loopbackOriginHeaders), "https://bank.internal", true));

        HttpExchange noOrigin = mockExchange(new Headers());
        assertThrows(KeycloakVerifier.AuthException.class,
                () -> InstitutionalServer.enforceCookieOrigin(noOrigin, "https://127.0.0.1:8443", true));
        InstitutionalServer.enforceCookieOrigin(noOrigin, "https://127.0.0.1:8443", false);

        Headers evilHeaders = new Headers();
        evilHeaders.set("Origin", "https://attacker.example");
        assertThrows(KeycloakVerifier.AuthException.class,
                () -> InstitutionalServer.enforceCookieOrigin(mockExchange(evilHeaders), "https://127.0.0.1:8443", true));

        Headers crossSiteHeaders = new Headers();
        crossSiteHeaders.set("Origin", "https://127.0.0.1:8443");
        crossSiteHeaders.set("Sec-Fetch-Site", "cross-site");
        assertThrows(KeycloakVerifier.AuthException.class,
                () -> InstitutionalServer.enforceCookieOrigin(mockExchange(crossSiteHeaders), "https://127.0.0.1:8443", true));

        Headers validHeaders = new Headers();
        validHeaders.set("Origin", "https://127.0.0.1:8443");
        validHeaders.set("Sec-Fetch-Site", "same-origin");
        InstitutionalServer.enforceCookieOrigin(mockExchange(validHeaders), "https://127.0.0.1:8443", true);

        // Cross-port loopback without same-origin attestation or with same-site must be rejected
        Headers crossPortSameSite = new Headers();
        crossPortSameSite.set("Origin", "http://127.0.0.1:9999");
        crossPortSameSite.set("Sec-Fetch-Site", "same-site");
        assertThrows(KeycloakVerifier.AuthException.class,
                () -> InstitutionalServer.enforceCookieOrigin(mockExchange(crossPortSameSite), "http://127.0.0.1:8080", true));

        Headers crossPortNoFetch = new Headers();
        crossPortNoFetch.set("Origin", "http://127.0.0.1:9999");
        assertThrows(KeycloakVerifier.AuthException.class,
                () -> InstitutionalServer.enforceCookieOrigin(mockExchange(crossPortNoFetch), "http://127.0.0.1:8080", true));

        Headers desktopProxySameOrigin = new Headers();
        desktopProxySameOrigin.set("Origin", "http://127.0.0.1:4181");
        desktopProxySameOrigin.set("Sec-Fetch-Site", "same-origin");
        InstitutionalServer.enforceCookieOrigin(mockExchange(desktopProxySameOrigin), "http://127.0.0.1:8080", true);

        Headers gwOriginHeaders = new Headers();
        gwOriginHeaders.set("Origin", "https://127.0.0.1:8443");
        gwOriginHeaders.set("X-Forwarded-Proto", "https");
        gwOriginHeaders.set("X-Forwarded-Host", "127.0.0.1:8443");
        HttpExchange gwEx = mockExchange(gwOriginHeaders);
        assertEquals("https://127.0.0.1:8443", InstitutionalServer.effectiveCallbackOrigin(gwEx, "http://127.0.0.1:8080"));
        InstitutionalServer.enforceCookieOrigin(gwEx, "http://127.0.0.1:8080", true);
    }

    @Test
    void serverHardenedEndpointsAndFailClosedFencingAnd0600Keys() throws Exception {
        Path tmp = Files.createTempDirectory("qantara-sec-test");
        Path privFile = tmp.resolve("secret.key");
        Files.write(privFile, "old".getBytes(StandardCharsets.UTF_8));
        Files.setPosixFilePermissions(privFile, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
        CloseSigner.writePrivateFile0600(privFile, "top-secret".getBytes(StandardCharsets.UTF_8));
        Set<PosixFilePermission> perms = Files.getPosixFilePermissions(privFile);
        assertEquals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), perms);

        Path halfKeyDir = tmp.resolve("half-keys");
        Files.createDirectories(halfKeyDir);
        Files.write(halfKeyDir.resolve("close-signer.pub.der"), new byte[] { 1, 2, 3 });
        assertThrows(java.io.IOException.class, () -> CloseSigner.loadOrCreate(halfKeyDir));

        Path freshKeyDir = tmp.resolve("fresh-keys");
        CloseSigner created = CloseSigner.loadOrCreate(freshKeyDir);
        assertEquals(
                Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                Files.getPosixFilePermissions(freshKeyDir.resolve("close-signer.pkcs8")));
        assertEquals(
                Set.of(
                        PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE,
                        PosixFilePermission.GROUP_READ,
                        PosixFilePermission.OTHERS_READ),
                Files.getPosixFilePermissions(freshKeyDir.resolve("close-signer.pub.der")));
        assertNotNull(CloseSigner.loadOrCreate(freshKeyDir));
        assertEquals(created.keyId(), CloseSigner.loadOrCreate(freshKeyDir).keyId());

        // Verify exclusive lease blocks concurrent stealing and in-tx check rejects stale tokens
        WriterFenceService fenceSvc = new WriterFenceService(stubActiveLeaseDataSource("writer-1", 3L));
        assertThrows(WriterFenceService.WriterFencedException.class,
                () -> fenceSvc.acquireExclusive(UUID.randomUUID(), "writer-2", Duration.ofSeconds(30), "rogue-start"));
        try (Connection tx = stubActiveLeaseDataSource("writer-2", 4L).getConnection()) {
            assertThrows(WriterFenceService.WriterFencedException.class,
                    () -> fenceSvc.assertActiveWriterInTx(tx, UUID.randomUUID(), "writer-1", 3L));
        }

        DataSource stubDs = stubEmptyDataSource();
        InstitutionalServer failFenced = new InstitutionalServer(
                stubDs, "http://127.0.0.1:58080/realms/bank-sim", null, null, "127.0.0.1",
                "SIM-TEST", "test", null, true, 30L, tmp.resolve("keys-bad"), Map.of(), null, null, 0);
        try {
            assertThrows(IllegalStateException.class, failFenced::start);
        } finally {
            failFenced.close();
        }

        try (InstitutionalServer srv = new InstitutionalServer(
                stubDs, "http://127.0.0.1:58080/realms/bank-sim", tmp.resolve("keys"), Map.of(), null, null, 0)) {
            srv.start();
            HttpClient client = HttpClient.newHttpClient();

            HttpResponse<String> portalRes = client.send(
                    HttpRequest.newBuilder(URI.create(srv.origin() + "/")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, portalRes.statusCode());
            assertTrue(portalRes.body().contains("<script src=\"/portal.js\"></script>"));
            assertTrue(portalRes.body().contains("portal-sim-banner"));
            assertTrue(portalRes.headers().firstValue("Content-Security-Policy").orElse("").contains("script-src 'self'"));

            HttpResponse<String> portalJsRes = client.send(
                    HttpRequest.newBuilder(URI.create(srv.origin() + "/portal.js")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, portalJsRes.statusCode());
            assertEquals("application/javascript; charset=utf-8", portalJsRes.headers().firstValue("Content-Type").orElse(""));

            HttpResponse<String> testFault1 = client.send(
                    HttpRequest.newBuilder(URI.create(srv.origin() + "/api/v1/test/fault"))
                            .POST(HttpRequest.BodyPublishers.ofString("{}")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(404, testFault1.statusCode());

            HttpResponse<String> testFault2 = client.send(
                    HttpRequest.newBuilder(URI.create(srv.origin() + "/v1/test/fault"))
                            .POST(HttpRequest.BodyPublishers.ofString("{}")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(404, testFault2.statusCode());

            HttpResponse<String> csrfLogout = client.send(
                    HttpRequest.newBuilder(URI.create(srv.origin() + "/api/v1/auth/logout"))
                            .header("Cookie", "bank_session=dummy-token")
                            .POST(HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(401, csrfLogout.statusCode());

            for (int i = 0; i < 10; i++) {
                HttpResponse<String> failLogin = client.send(
                        HttpRequest.newBuilder(URI.create(srv.origin() + "/api/v1/auth/login"))
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString("{\"persona\":\"attacker-test\"}"))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(401, failLogin.statusCode());
            }
            HttpResponse<String> throttledLogin = client.send(
                    HttpRequest.newBuilder(URI.create(srv.origin() + "/api/v1/auth/login"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"persona\":\"attacker-test\"}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(429, throttledLogin.statusCode());
            assertEquals("60", throttledLogin.headers().firstValue("Retry-After").orElse(""));

            // Case-variation bypass check: ATTACKER-TEST must share the same lowercase throttle bucket
            HttpResponse<String> upperCaseLogin = client.send(
                    HttpRequest.newBuilder(URI.create(srv.origin() + "/api/v1/auth/login"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"persona\":\"ATTACKER-TEST\"}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(429, upperCaseLogin.statusCode());

            // Another persona on loopback must not be locked out by attacker-test's bucket
            HttpResponse<String> otherPersona = client.send(
                    HttpRequest.newBuilder(URI.create(srv.origin() + "/api/v1/auth/login"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"persona\":\"other-persona\"}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(401, otherPersona.statusCode());

            HttpClient noRedirectClient = HttpClient.newBuilder()
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
            HttpResponse<String> badOidcClient = noRedirectClient.send(
                    HttpRequest.newBuilder(URI.create(srv.origin() + "/auth/login?client=invalid-client")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(400, badOidcClient.statusCode());

            HttpResponse<String> oidcStart = noRedirectClient.send(
                    HttpRequest.newBuilder(URI.create(srv.origin() + "/auth/login?client=bank-web")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(302, oidcStart.statusCode());
            String bindCookieHeader = oidcStart.headers().allValues("Set-Cookie").stream()
                    .filter(c -> c.startsWith("qantara_oidc_bind="))
                    .findFirst()
                    .orElse("");
            assertFalse(bindCookieHeader.isBlank());
            String bindCookie = bindCookieHeader.split(";", 2)[0];
            String location = oidcStart.headers().firstValue("Location").orElse("");
            String state = location.replaceAll(".*state=([^&]+).*", "$1");

            // Login CSRF probe: valid state + code submitted without qantara_oidc_bind cookie must be rejected
            // AND must NOT consume the victim's pending OIDC state.
            HttpResponse<String> csrfCallback = noRedirectClient.send(
                    HttpRequest.newBuilder(URI.create(srv.origin() + "/auth/callback?state=" + state + "&code=abc"))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(400, csrfCallback.statusCode());
            assertTrue(csrfCallback.body().contains("INVALID_OIDC_STATE"));

            // Victim presenting valid qantara_oidc_bind cookie still succeeds past state/nonce validation.
            HttpResponse<String> validBindCallback = noRedirectClient.send(
                    HttpRequest.newBuilder(URI.create(srv.origin() + "/auth/callback?state=" + state + "&code=abc"))
                            .header("Cookie", bindCookie)
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertNotEquals(400, validBindCallback.statusCode());
            assertFalse(validBindCallback.body().contains("INVALID_OIDC_STATE"));
        }
    }

    private static String signJwt(
            String alg,
            String kid,
            String iss,
            String sub,
            String azp,
            String typ,
            long expEpoch,
            PrivateKey key) throws Exception {
        return signJwtWithAud(alg, kid, iss, sub, azp, typ, "bank-api", expEpoch, key);
    }

    private static String signJwtWithAud(
            String alg,
            String kid,
            String iss,
            String sub,
            String azp,
            String typ,
            String aud,
            long expEpoch,
            PrivateKey key) throws Exception {
        String headerJson = MAPPER.writeValueAsString(Map.of("alg", alg, "typ", "JWT", "kid", kid));
        ObjectNode claims = MAPPER.createObjectNode()
                .put("iss", iss)
                .put("sub", sub)
                .put("azp", azp)
                .put("typ", typ)
                .put("iat", Instant.now().getEpochSecond())
                .put("nbf", Instant.now().minusSeconds(10).getEpochSecond())
                .put("exp", expEpoch)
                .put("preferred_username", sub);
        if (aud != null) {
            claims.put("aud", aud);
        }
        String signingInput = B64U.encodeToString(headerJson.getBytes(StandardCharsets.UTF_8))
                + "." + B64U.encodeToString(MAPPER.writeValueAsBytes(claims));

        byte[] rawSig;
        if ("EdDSA".equals(alg)) {
            Signature s = Signature.getInstance("Ed25519");
            s.initSign(key);
            s.update(signingInput.getBytes(StandardCharsets.US_ASCII));
            rawSig = s.sign();
        } else if ("ES256".equals(alg)) {
            Signature s = Signature.getInstance("SHA256withECDSA");
            s.initSign(key);
            s.update(signingInput.getBytes(StandardCharsets.US_ASCII));
            rawSig = derToP1363(s.sign(), 32);
        } else {
            Signature s = Signature.getInstance("SHA256withRSA");
            s.initSign(key);
            s.update(signingInput.getBytes(StandardCharsets.US_ASCII));
            rawSig = s.sign();
        }
        return signingInput + "." + B64U.encodeToString(rawSig);
    }

    private static byte[] derToP1363(byte[] der, int coordSize) {
        int idx = 2;
        if ((der[1] & 0x80) != 0) idx += (der[1] & 0x7f);
        int rLen = der[idx + 1] & 0xff;
        byte[] rBytes = Arrays.copyOfRange(der, idx + 2, idx + 2 + rLen);
        idx = idx + 2 + rLen;
        int sLen = der[idx + 1] & 0xff;
        byte[] sBytes = Arrays.copyOfRange(der, idx + 2, idx + 2 + sLen);
        byte[] out = new byte[coordSize * 2];
        copyUnsigned(rBytes, out, 0, coordSize);
        copyUnsigned(sBytes, out, coordSize, coordSize);
        return out;
    }

    private static void copyUnsigned(byte[] src, byte[] dst, int dstOffset, int targetLen) {
        int srcStart = (src.length > targetLen && src[0] == 0) ? 1 : 0;
        int len = Math.min(targetLen, src.length - srcStart);
        System.arraycopy(src, src.length - len, dst, dstOffset + (targetLen - len), len);
    }

    private static byte[] unsignedBytes(BigInteger bi) {
        byte[] raw = bi.toByteArray();
        return (raw.length > 1 && raw[0] == 0) ? Arrays.copyOfRange(raw, 1, raw.length) : raw;
    }

    private static byte[] unsignedFixed(BigInteger bi, int len) {
        byte[] raw = unsignedBytes(bi);
        byte[] out = new byte[len];
        int copy = Math.min(len, raw.length);
        System.arraycopy(raw, raw.length - copy, out, len - copy, copy);
        return out;
    }

    private static HttpExchange mockExchange(Headers reqHeaders) {
        return mockExchange(reqHeaders, "127.0.0.1");
    }

    private static HttpExchange mockExchange(Headers reqHeaders, String remoteIp) {
        return new HttpExchange() {
            @Override public Headers getRequestHeaders() { return reqHeaders; }
            @Override public Headers getResponseHeaders() { return new Headers(); }
            @Override public URI getRequestURI() { return URI.create("/"); }
            @Override public String getRequestMethod() { return "POST"; }
            @Override public com.sun.net.httpserver.HttpContext getHttpContext() { return null; }
            @Override public void close() {}
            @Override public InputStream getRequestBody() { return new ByteArrayInputStream(new byte[0]); }
            @Override public ByteArrayOutputStream getResponseBody() { return new ByteArrayOutputStream(); }
            @Override public void sendResponseHeaders(int rCode, long responseLength) {}
            @Override public InetSocketAddress getRemoteAddress() { return new InetSocketAddress(remoteIp, 0); }
            @Override public int getResponseCode() { return 200; }
            @Override public InetSocketAddress getLocalAddress() { return new InetSocketAddress("127.0.0.1", 0); }
            @Override public String getProtocol() { return "HTTP/1.1"; }
            @Override public Object getAttribute(String name) { return null; }
            @Override public void setAttribute(String name, Object value) {}
            @Override public void setStreams(InputStream i, java.io.OutputStream o) {}
            @Override public com.sun.net.httpserver.HttpPrincipal getPrincipal() { return null; }
        };
    }

    private static DataSource stubEmptyDataSource() {
        ResultSet emptyRs = (ResultSet) Proxy.newProxyInstance(
                ResultSet.class.getClassLoader(),
                new Class<?>[] { ResultSet.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "next", "isClosed", "isWrapperFor" -> false;
                    case "getInt", "getLong", "getShort", "getByte" -> 0;
                    default -> null;
                });
        PreparedStatement ps = (PreparedStatement) Proxy.newProxyInstance(
                PreparedStatement.class.getClassLoader(),
                new Class<?>[] { PreparedStatement.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "executeQuery" -> emptyRs;
                    case "executeUpdate", "getUpdateCount" -> 0;
                    case "execute", "isClosed", "isWrapperFor" -> false;
                    default -> null;
                });
        Connection conn = (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[] { Connection.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "prepareStatement", "createStatement" -> ps;
                    case "getAutoCommit" -> true;
                    case "isValid" -> true;
                    case "isClosed", "isReadOnly", "isWrapperFor" -> false;
                    case "getTransactionIsolation" -> Connection.TRANSACTION_READ_COMMITTED;
                    default -> null;
                });
        return (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(),
                new Class<?>[] { DataSource.class },
                (proxy, method, args) -> "getConnection".equals(method.getName()) ? conn : null);
    }

    private static DataSource stubActiveLeaseDataSource(String writerId, long token) {
        Instant future = Instant.now().plusSeconds(60);
        Timestamp nowTs = Timestamp.from(Instant.now());
        Timestamp expTs = Timestamp.from(future);
        ResultSet activeRs = (ResultSet) Proxy.newProxyInstance(
                ResultSet.class.getClassLoader(),
                new Class<?>[] { ResultSet.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "next" -> true;
                    case "getBoolean" -> true;
                    case "getString" -> {
                        int col = (int) args[0];
                        yield col == 1 ? writerId : "ACTIVE";
                    }
                    case "getLong" -> token;
                    case "getTimestamp" -> expTs;
                    case "isClosed", "isWrapperFor" -> false;
                    default -> null;
                });
        PreparedStatement ps = (PreparedStatement) Proxy.newProxyInstance(
                PreparedStatement.class.getClassLoader(),
                new Class<?>[] { PreparedStatement.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "executeQuery" -> activeRs;
                    case "executeUpdate", "getUpdateCount" -> 1;
                    case "execute", "isClosed", "isWrapperFor" -> false;
                    default -> null;
                });
        Connection conn = (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[] { Connection.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "prepareStatement", "createStatement" -> ps;
                    case "getAutoCommit" -> true;
                    case "isValid" -> true;
                    case "isClosed", "isReadOnly", "isWrapperFor" -> false;
                    case "getTransactionIsolation" -> Connection.TRANSACTION_READ_COMMITTED;
                    default -> null;
                });
        return (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(),
                new Class<?>[] { DataSource.class },
                (proxy, method, args) -> "getConnection".equals(method.getName()) ? conn : null);
    }
}
