package bank.samples;

import bank.contracts.CloseSnapshot;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.*;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/** Verify a generated record against an independently supplied close context. */
final class SnapshotProof {
    private static final ObjectMapper CANONICAL = JsonMapper.builder()
            .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY).build();

    private static boolean accepts(ObjectMapper decoder, JsonNode input, JsonNode context, PublicKey key)
            throws IOException, GeneralSecurityException {
        CloseSnapshot record;
        byte[] signature;
        try {
            record = decoder.treeToValue(input, CloseSnapshot.class);
            if (record == null || !decoder.valueToTree(record).equals(input)) return false;
            signature = Base64.getUrlDecoder().decode(record.signature());
        } catch (com.fasterxml.jackson.core.JsonProcessingException | IllegalArgumentException invalid) {
            return false;
        }
        if (signature.length != 64 || !Base64.getUrlEncoder().withoutPadding()
                .encodeToString(signature).equals(record.signature())) return false;
        ObjectNode payload = CANONICAL.valueToTree(record);
        payload.remove("signature");
        var header = payload.deepCopy();
        header.remove("totals");
        var books = context.required("books");
        if (!header.equals(context.required("header")) || books.isEmpty()
                || record.totals().size() != books.size()) return false;
        for (int i = 0; i < books.size(); i++) {
            var row = record.totals().get(i);
            if (row == null || !books.get(i).asText().equals(row.book()) || !"EGP".equals(row.currency())
                    || !row.grossDebitsPiastres().matches("0|[1-9][0-9]*")
                    || !row.grossDebitsPiastres().equals(row.grossCreditsPiastres())) return false;
        }
        var verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(key);
        verifier.update(CANONICAL.writeValueAsBytes(payload));
        try {
            return verifier.verify(signature);
        } catch (SignatureException malformed) {
            return false;
        }
    }

    static void check(ObjectMapper decoder) throws IOException {
        try {
            var key = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(
                    Files.readAllBytes(Path.of("build/close-public.der"))));
            var results = decoder.createArrayNode();
            for (var test : decoder.readTree(Path.of("build/close-vectors.json").toFile())) {
                results.add(accepts(decoder, test.required("data"), test.required("context"), key));
            }
            decoder.writeValue(Path.of("build/close-java.json").toFile(), results);
        } catch (GeneralSecurityException ex) {
            throw new IOException("Snapshot proof failed", ex);
        }
    }
}
