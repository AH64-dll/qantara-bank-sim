package bank.samples;

import bank.contracts.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.HashSet;

/** Decode synthetic v1 payloads without Jackson's permissive wire coercions. */
public final class Decode {
    private static final ObjectMapper JSON = JsonMapper.builder()
        .enable(DeserializationFeature.USE_LONG_FOR_INTS)
        .enable(DeserializationFeature.FAIL_ON_NULL_CREATOR_PROPERTIES)
        .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
        .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
        .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
        .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS).build();

    public static PayrollRequest payroll(JsonNode input) throws IOException {
        var request = exact(input, PayrollRequest.class);
        require(!request.items().isEmpty());
        var seen = new HashSet<String>();
        long total = 0;
        for (var item : request.items()) {
            require(item != null && seen.add(item.itemId()));
            var amount = item.amount();
            require(amount.currency().equals("EGP") && amount.piastres().matches("[1-9][0-9]{0,18}"));
            total = Math.addExact(total, Long.parseLong(amount.piastres()));
        }
        return request;
    }

    public static PaymentPosted event(JsonNode input) throws IOException {
        var event = exact(input, PaymentPosted.class);
        require(event.type().equals("payment.posted.v1") && event.version() > 0
                && event.version() <= Integer.MAX_VALUE && event.occurredAt().endsWith("Z"));
        LocalDate.parse(event.businessDate());
        Instant.parse(event.occurredAt());
        return event;
    }

    private static <T> T exact(JsonNode input, Class<T> type) throws IOException {
        var value = JSON.treeToValue(input, type);
        require(value != null && JSON.valueToTree(value).equals(input));
        return value;
    }

    private static void require(boolean condition) {
        if (!condition) throw new IllegalArgumentException("Invalid v1 payload");
    }

    public static void main(String[] args) throws IOException {
        var results = JSON.createArrayNode();
        for (var test : JSON.readTree(Path.of("build/vectors.json").toFile())) {
            var data = test.required("data");
            try {
                Object decoded = switch (test.required("kind").asText()) {
                    case "payroll" -> payroll(data);
                    case "event" -> event(data);
                    case "response" -> exact(data, PayrollResponse.class);
                    default -> throw new IllegalStateException("Unrecognized fixture");
                };
                results.addPOJO(decoded);
            } catch (IOException | IllegalArgumentException | DateTimeParseException | ArithmeticException ex) {
                results.addNull();
            }
        }
        Files.write(Path.of("build/java.json"), JSON.writeValueAsBytes(results));
    }
}
