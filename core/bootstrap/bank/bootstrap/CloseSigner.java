package bank.bootstrap;

import bank.contracts.BookTotals;
import bank.contracts.CloseSnapshot;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;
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
        Path privPath = keyDir.resolve("close-signer.pkcs8");
        Path pubPath = keyDir.resolve("close-signer.pub.der");
        boolean hasPriv = Files.exists(privPath);
        boolean hasPub = Files.exists(pubPath);
        if (hasPriv != hasPub) {
            throw new IOException("Incomplete CloseSigner keypair in " + keyDir + "; refusing silent rotation");
        }
        KeyFactory kf = KeyFactory.getInstance("Ed25519");
        if (hasPriv && hasPub) {
            PrivateKey priv = kf.generatePrivate(new PKCS8EncodedKeySpec(Files.readAllBytes(privPath)));
            PublicKey pub = kf.generatePublic(new X509EncodedKeySpec(Files.readAllBytes(pubPath)));
            return new CloseSigner(DEFAULT_SIGNER_ID, DEFAULT_KEY_ID, priv, pub);
        }
        ensurePrivateDir0700(keyDir);
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("Ed25519");
        KeyPair kp = kpg.generateKeyPair();
        writePrivateFile0600(privPath, kp.getPrivate().getEncoded());
        writePublicFile0644Atomic(pubPath, kp.getPublic().getEncoded());
        return new CloseSigner(DEFAULT_SIGNER_ID, DEFAULT_KEY_ID, kp.getPrivate(), kp.getPublic());
    }

    private static void ensurePrivateDir0700(Path dir) throws IOException {
        try {
            var dirPerms = PosixFilePermissions.fromString("rwx------");
            if (!Files.exists(dir)) {
                Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(dirPerms));
            }
            Files.setPosixFilePermissions(dir, dirPerms);
        } catch (UnsupportedOperationException nonPosix) {
            throw new IOException("POSIX 0700 permissions required for private key directory", nonPosix);
        }
    }

    /** Atomically creates or replaces a file via temp+0600+fsync+rename, failing closed if non-POSIX. */
    public static void writePrivateFile0600(Path path, byte[] bytes) throws IOException {
        writeFileAtomicWithPerms(path, bytes, "rw-------", true);
    }

    private static void writePublicFile0644Atomic(Path path, byte[] bytes) throws IOException {
        writeFileAtomicWithPerms(path, bytes, "rw-r--r--", false);
    }

    private static void writeFileAtomicWithPerms(Path path, byte[] bytes, String posixMode, boolean privateDir)
            throws IOException {
        Path absPath = path.toAbsolutePath();
        Path parent = absPath.getParent();
        if (parent != null) {
            if (privateDir) ensurePrivateDir0700(parent);
            else Files.createDirectories(parent);
        }
        try {
            var perms = PosixFilePermissions.fromString(posixMode);
            var attr = PosixFilePermissions.asFileAttribute(perms);
            Path dir = parent != null ? parent : Path.of(".");
            Path tmp = Files.createTempFile(dir, "." + absPath.getFileName() + ".tmp-", ".key", attr);
            boolean moved = false;
            try {
                try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                    ByteBuffer buf = ByteBuffer.wrap(bytes);
                    while (buf.hasRemaining()) {
                        ch.write(buf);
                    }
                    ch.force(true);
                }
                Files.setPosixFilePermissions(tmp, perms);
                try {
                    Files.move(tmp, absPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException fallbackMove) {
                    Files.move(tmp, absPath, StandardCopyOption.REPLACE_EXISTING);
                }
                moved = true;
            } finally {
                if (!moved) {
                    Files.deleteIfExists(tmp);
                }
            }
        } catch (UnsupportedOperationException nonPosix) {
            throw new IOException("POSIX " + posixMode + " permissions required for key storage", nonPosix);
        }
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
