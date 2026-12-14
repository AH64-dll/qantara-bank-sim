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
import java.util.Set;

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
        ids(request.clientInstructionId(), request.debitAccountId());
        require(!request.items().isEmpty());
        var seen = new HashSet<String>();
        long total = 0;
        for (var item : request.items()) {
            require(item != null && seen.add(item.itemId()));
            ids(item.itemId(), item.creditAccountId());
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
        ids(event.eventId(), event.aggregateId(), event.correlationId(), event.simulationId(), event.postingId());
        require(event.businessDate().matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"));
        LocalDate.parse(event.businessDate());
        Instant.parse(event.occurredAt());
        return event;
    }

    private static void ids(String... values) {
        for (var id : values) require(id != null && id.matches("[A-Za-z0-9._:-]{1,128}"));
    }

    private static PayrollResponse response(JsonNode data) throws IOException {
        var value = exact(data, PayrollResponse.class);
        ids(value.instructionId());
        require(value.revision() > 0 && value.revision() <= Integer.MAX_VALUE);
        require(Set.of("PENDING_APPROVAL", "REJECTED", "POSTED", "CANCELLED", "PARTIAL").contains(value.state()));
        return value;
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
        SnapshotProof.check(JSON);
        var results = JSON.createArrayNode();
        for (var test : JSON.readTree(Path.of("build/vectors.json").toFile())) {
            var data = test.required("data");
            try {
                Object decoded = switch (test.required("kind").asText()) {
                    case "payroll" -> payroll(data);
                    case "event" -> event(data);
                    case "response" -> response(data);
                    case "identity-scope" -> {
                        var scope = exact(data, IdentityScope.class);
                        ids(scope.simulationId(), scope.actorId(), scope.principalId());
                        yield scope;
                    }
                    case "error" -> {
                        var error = exact(data, ApiError.class);
                        ids(error.code(), error.correlationId());
                        for (var field : error.fields())
                            require(field != null && field.matches("[A-Za-z0-9._:\\[\\]-]{1,128}"));
                        yield error;
                    }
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
