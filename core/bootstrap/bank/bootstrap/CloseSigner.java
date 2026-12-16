package bank.bootstrap;

import bank.contracts.BookTotals;
import bank.contracts.CloseSnapshot;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.SignatureException;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

/**
 * Deterministic Ed25519 signer and verifier for CloseSnapshot documents following the F0/API v1.1.0 contract.
 * Keys live only in local private runtime directories (mode 0600 for private key), never in evidence or API responses.
 */
public final class CloseSigner {
    public static final String DEFAULT_SIGNER_ID = "sim-close-signer-01";
    public static final String DEFAULT_KEY_ID = "ed25519-day-v1";

    private static final ObjectMapper CANONICAL = JsonMapper.builder()
            .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
            .build();

    private final String signerId;
    private final String keyId;
    private final PrivateKey privateKey;
    private final PublicKey publicKey;

    public CloseSigner(String signerId, String keyId, PrivateKey privateKey, PublicKey publicKey) {
        this.signerId = Objects.requireNonNull(signerId, "signerId");
        this.keyId = Objects.requireNonNull(keyId, "keyId");
        this.privateKey = Objects.requireNonNull(privateKey, "privateKey");
        this.publicKey = Objects.requireNonNull(publicKey, "publicKey");
    }

    public static CloseSigner loadOrCreate(Path keyDir) throws IOException, GeneralSecurityException {
        Files.createDirectories(keyDir);
        Path privPath = keyDir.resolve("close-signer.pkcs8");
        Path pubPath = keyDir.resolve("close-signer.pub.der");
        KeyFactory kf = KeyFactory.getInstance("Ed25519");
        if (Files.exists(privPath) && Files.exists(pubPath)) {
            PrivateKey priv = kf.generatePrivate(new PKCS8EncodedKeySpec(Files.readAllBytes(privPath)));
            PublicKey pub = kf.generatePublic(new X509EncodedKeySpec(Files.readAllBytes(pubPath)));
            return new CloseSigner(DEFAULT_SIGNER_ID, DEFAULT_KEY_ID, priv, pub);
        }
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("Ed25519");
        KeyPair kp = kpg.generateKeyPair();
        Files.write(privPath, kp.getPrivate().getEncoded());
        try {
            Files.setPosixFilePermissions(privPath, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException ignored) {}
        Files.write(pubPath, kp.getPublic().getEncoded());
        return new CloseSigner(DEFAULT_SIGNER_ID, DEFAULT_KEY_ID, kp.getPrivate(), kp.getPublic());
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2 || !"init".equals(args[0])) {
            System.err.println("Usage: CloseSigner init <keyDir>");
            System.exit(2);
        }
        CloseSigner signer = loadOrCreate(Path.of(args[1]));
        System.out.println("CLOSE_SIGNER_READY signerId=" + signer.signerId() + " keyId=" + signer.keyId());
    }

    public String signerId() { return signerId; }
    public String keyId() { return keyId; }
    public PublicKey publicKey() { return publicKey; }
    public byte[] publicKeyDer() { return publicKey.getEncoded(); }

    public CloseSnapshot sign(
            String simulationId,
            String periodId,
            String businessDate,
            long revision,
            String cutoff,
            String policy,
            String sourceDigest,
            List<BookTotals> orderedTotals) throws IOException, GeneralSecurityException {
        CloseSnapshot unsigned = new CloseSnapshot(
                simulationId, periodId, businessDate, revision, cutoff, policy,
                sourceDigest, List.copyOf(orderedTotals), signerId, keyId, "placeholder");
        byte[] canonicalPayload = canonicalUnsignedBytes(unsigned);
        Signature sig = Signature.getInstance("Ed25519");
        sig.initSign(privateKey);
        sig.update(canonicalPayload);
        String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(sig.sign());
        return new CloseSnapshot(
                simulationId, periodId, businessDate, revision, cutoff, policy,
                sourceDigest, List.copyOf(orderedTotals), signerId, keyId, encoded);
    }

    public static byte[] canonicalUnsignedBytes(CloseSnapshot snapshot) throws IOException {
        ObjectNode payload = CANONICAL.valueToTree(snapshot);
        payload.remove("signature");
        return CANONICAL.writeValueAsBytes(payload);
    }

    public static String snapshotDigestHex(CloseSnapshot snapshot) throws IOException {
        try {
            byte[] bytes = CANONICAL.writeValueAsBytes(CANONICAL.valueToTree(snapshot));
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException(ex);
        }
    }

    public static boolean verify(
            CloseSnapshot candidate,
            PublicKey trustedKey,
            String expectedRunId,
            String expectedPeriodId,
            String expectedDate,
            long expectedRevision,
            String expectedCutoff,
            String expectedPolicy,
            String expectedSourceDigest,
            String expectedSignerId,
            String expectedKeyId,
            List<String> expectedBooks) throws IOException, GeneralSecurityException {
        if (candidate == null || candidate.signature() == null
                || !candidate.signature().matches("^[A-Za-z0-9_-]{85}[AQgw]$")) {
            return false;
        }
        byte[] sigBytes;
        try {
            sigBytes = Base64.getUrlDecoder().decode(candidate.signature());
        } catch (IllegalArgumentException bad) {
            return false;
        }
        if (sigBytes.length != 64 || !Base64.getUrlEncoder().withoutPadding()
                .encodeToString(sigBytes).equals(candidate.signature())) {
            return false;
        }
        if (!Objects.equals(expectedRunId, candidate.simulationId())
                || !Objects.equals(expectedPeriodId, candidate.periodId())
                || !Objects.equals(expectedDate, candidate.businessDate())
                || expectedRevision != candidate.revision()
                || !Objects.equals(expectedCutoff, candidate.cutoff())
                || !Objects.equals(expectedPolicy, candidate.policy())
                || !Objects.equals(expectedSourceDigest, candidate.sourceDigest())
                || !Objects.equals(expectedSignerId, candidate.signerId())
                || !Objects.equals(expectedKeyId, candidate.keyId())) {
            return false;
        }
        if (candidate.totals() == null || candidate.totals().size() != expectedBooks.size() || expectedBooks.isEmpty()) {
            return false;
        }
        for (int i = 0; i < expectedBooks.size(); i++) {
            BookTotals row = candidate.totals().get(i);
            if (row == null || !expectedBooks.get(i).equals(row.book()) || !"EGP".equals(row.currency())
                    || row.grossDebitsPiastres() == null
                    || !row.grossDebitsPiastres().matches("0|[1-9][0-9]*")
                    || !row.grossDebitsPiastres().equals(row.grossCreditsPiastres())) {
                return false;
            }
        }
        Signature verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(trustedKey);
        verifier.update(canonicalUnsignedBytes(candidate));
        try {
            return verifier.verify(sigBytes);
        } catch (SignatureException malformed) {
            return false;
        }
    }
}
