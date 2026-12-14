package bank.samples;

import bank.contracts.CloseSnapshot;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.*;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/** Independent wire proof using the generated record and the ephemeral test public key. */
final class SnapshotProof {
    static void check(ObjectMapper decoder) throws IOException {
        var record = decoder.readValue(Path.of("build/signed-close.json").toFile(), CloseSnapshot.class);
        var canonical = JsonMapper.builder().enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY).build();
        ObjectNode payload = canonical.valueToTree(record);
        payload.remove("signature");
        byte[] signature = Base64.getUrlDecoder().decode(record.signature());
        try {
            var key = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(
                    Files.readAllBytes(Path.of("build/close-public.der"))));
            var verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(key);
            verifier.update(canonical.writeValueAsBytes(payload));
            if (!verifier.verify(signature)) throw new IOException("Invalid close signature");
            payload.put("periodId", "altered");
            verifier.update(canonical.writeValueAsBytes(payload));
            if (verifier.verify(signature)) throw new IOException("Accepted altered close");
        } catch (GeneralSecurityException ex) {
            throw new IOException("Snapshot proof failed", ex);
        }
    }
}
