package bank.worker.proof;

import bank.worker.v1.RunCommand;
import bank.worker.v1.RunStatus;
import bank.worker.v1.WorkerControlGrpc;
import com.google.protobuf.InvalidProtocolBufferException;
import io.grpc.ManagedChannel;
import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.ServiceDescriptor;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Independent Java proof harness for contracts/worker.proto.
 * Modes:
 *   emit   <vectors.json> <buildDir>
 *   verify <vectors.json> <buildDir>
 */
public final class WorkerProof {
    private static final HexFormat HEX = HexFormat.of();

    public static void main(String[] args) throws Exception {
        if (args.length != 3) {
            throw new IllegalArgumentException("Usage: WorkerProof <emit|verify> <vectors.json> <buildDir>");
        }
        String mode = args[0];
        Path vectorsPath = Path.of(args[1]);
        Path buildDir = Path.of(args[2]);
        Map<String, Object> spec = asMap(SimpleJson.parse(Files.readString(vectorsPath, StandardCharsets.UTF_8)));

        verifyServiceContract(spec);
        verifyEnumTable(spec);
        verifyInvalidWire(spec);

        if ("emit".equals(mode)) {
            verifyInProcessGrpc();
            emitVectors(spec, buildDir.resolve("wire/java-out"));
            System.out.println("java: emitted protobuf wire vectors and passed in-process WorkerControl gRPC checks");
        } else if ("verify".equals(mode)) {
            Map<String, String> wireHex = verifyRoundTrip(spec, buildDir);
            writeSummary(spec, wireHex, buildDir.resolve("java-summary.json"));
            System.out.println("java: verified cross-language protobuf round-trip and wrote java-summary.json");
        } else {
            throw new IllegalArgumentException("Unknown mode: " + mode);
        }
    }

    private static void verifyServiceContract(Map<String, Object> spec) {
        Map<String, Object> svc = asMap(spec.get("service"));
        String expectedService = asString(svc.get("name"));
        require(expectedService.equals(WorkerControlGrpc.SERVICE_NAME),
                "SERVICE_NAME mismatch: " + WorkerControlGrpc.SERVICE_NAME);

        ServiceDescriptor descriptor = WorkerControlGrpc.getServiceDescriptor();
        require(expectedService.equals(descriptor.getName()),
                "ServiceDescriptor name mismatch: " + descriptor.getName());

        List<Object> expectedMethods = asList(svc.get("methods"));
        require(descriptor.getMethods().size() == expectedMethods.size(),
                "Method count mismatch: " + descriptor.getMethods().size());

        Map<String, MethodDescriptor<?, ?>> actualMethods = new HashMap<>();
        for (MethodDescriptor<?, ?> m : descriptor.getMethods()) {
            actualMethods.put(m.getFullMethodName(), m);
        }

        for (Object item : expectedMethods) {
            Map<String, Object> m = asMap(item);
            String fullName = asString(m.get("fullName"));
            MethodDescriptor<?, ?> actual = actualMethods.get(fullName);
            require(actual != null, "Missing gRPC method: " + fullName);
            require(actual.getType() == MethodDescriptor.MethodType.UNARY,
                    "Expected UNARY method for " + fullName);
        }

        // Explicitly bind every generated method descriptor to confirm compile-time type signatures.
        MethodDescriptor<RunCommand, RunStatus> start = WorkerControlGrpc.getStartRunMethod();
        MethodDescriptor<RunCommand, RunStatus> pause = WorkerControlGrpc.getPauseRunMethod();
        MethodDescriptor<RunCommand, RunStatus> resume = WorkerControlGrpc.getResumeRunMethod();
        MethodDescriptor<RunCommand, RunStatus> status = WorkerControlGrpc.getGetRunStatusMethod();
        require(start.getFullMethodName().equals("bank.worker.v1.WorkerControl/StartRun"), "StartRun descriptor");
        require(pause.getFullMethodName().equals("bank.worker.v1.WorkerControl/PauseRun"), "PauseRun descriptor");
        require(resume.getFullMethodName().equals("bank.worker.v1.WorkerControl/ResumeRun"), "ResumeRun descriptor");
        require(status.getFullMethodName().equals("bank.worker.v1.WorkerControl/GetRunStatus"), "GetRunStatus descriptor");
    }

    private static void verifyEnumTable(Map<String, Object> spec) {
        List<Object> expected = asList(spec.get("states"));
        List<RunStatus.State> actual = Arrays.stream(RunStatus.State.values())
                .filter(s -> s != RunStatus.State.UNRECOGNIZED)
                .sorted(Comparator.comparingInt(RunStatus.State::getNumber))
                .toList();
        require(actual.size() == expected.size(), "Enum count mismatch: " + actual.size());
        for (int i = 0; i < expected.size(); i++) {
            Map<String, Object> e = asMap(expected.get(i));
            RunStatus.State a = actual.get(i);
            require(a.name().equals(asString(e.get("name"))), "Enum name mismatch: " + a.name());
            require(a.getNumber() == asInt(e.get("number")), "Enum number mismatch: " + a.getNumber());
            require(RunStatus.State.forNumber(a.getNumber()) == a, "forNumber round-trip failed for " + a);
        }
    }

    private static void verifyInvalidWire(Map<String, Object> spec) {
        for (Object item : asList(spec.get("invalid_wire"))) {
            Map<String, Object> bad = asMap(item);
            String id = asString(bad.get("id"));
            String target = asString(bad.get("target"));
            byte[] raw = HEX.parseHex(asString(bad.get("hex")));
            boolean failed = false;
            try {
                if ("RunCommand".equals(target)) {
                    RunCommand.parseFrom(raw);
                } else if ("RunStatus".equals(target)) {
                    RunStatus.parseFrom(raw);
                } else {
                    throw new IllegalStateException("Unexpected target: " + target);
                }
            } catch (InvalidProtocolBufferException expected) {
                failed = true;
            }
            require(failed, "Expected invalid wire vector to fail in Java: " + id);
        }
    }

    private static void verifyInProcessGrpc() throws Exception {
        String serverName = "worker-control-f0-proof";
        InMemoryWorkerControl service = new InMemoryWorkerControl();
        Server server = InProcessServerBuilder.forName(serverName)
                .directExecutor()
                .addService(service)
                .build()
                .start();
        ManagedChannel channel = InProcessChannelBuilder.forName(serverName)
                .directExecutor()
                .build();
        try {
            // Confirm all three generated client stub factories compile against the channel.
            WorkerControlGrpc.WorkerControlBlockingStub blocking = WorkerControlGrpc.newBlockingStub(channel);
            WorkerControlGrpc.WorkerControlStub async = WorkerControlGrpc.newStub(channel);
            WorkerControlGrpc.WorkerControlFutureStub future = WorkerControlGrpc.newFutureStub(channel);
            require(async != null && future != null, "Expected async and future stubs");

            RunCommand startCmd = RunCommand.newBuilder()
                    .setRunId("run-7")
                    .setCommandId("cmd-start-001")
                    .setExpectedRunVersion(0L)
                    .build();
            RunStatus started = blocking.startRun(startCmd);
            require(started.getState() == RunStatus.State.RUNNING, "StartRun state");
            require(started.getVersion() == 1L, "StartRun version");

            // Idempotency check: repeat command_id with stale expected_run_version returns prior result.
            RunStatus replayed = blocking.startRun(RunCommand.newBuilder()
                    .setRunId("run-7")
                    .setCommandId("cmd-start-001")
                    .setExpectedRunVersion(999L)
                    .build());
            require(replayed.equals(started), "Idempotent StartRun replay must return prior RunStatus");

            long highBit = Long.parseUnsignedLong("9223372036854775808");
            long maxU64 = Long.parseUnsignedLong("18446744073709551615");

            RunStatus paused = blocking.pauseRun(RunCommand.newBuilder()
                    .setRunId("run-7")
                    .setCommandId("cmd-pause-002")
                    .setExpectedRunVersion(1L)
                    .build());
            require(paused.getState() == RunStatus.State.PAUSED, "PauseRun state");
            require(paused.getVersion() == highBit, "PauseRun high-bit uint64 version");

            RunStatus resumed = blocking.resumeRun(RunCommand.newBuilder()
                    .setRunId("run-7")
                    .setCommandId("cmd-resume-003")
                    .setExpectedRunVersion(highBit)
                    .build());
            require(resumed.getState() == RunStatus.State.RUNNING, "ResumeRun state");
            require(resumed.getVersion() == maxU64, "ResumeRun max uint64 version");
            require(resumed.getCommittedOrdinal() == maxU64, "ResumeRun max uint64 ordinal");

            RunStatus polled = blocking.getRunStatus(RunCommand.newBuilder()
                    .setRunId("run-7")
                    .setCommandId("cmd-status-004")
                    .setExpectedRunVersion(maxU64)
                    .build());
            require(polled.equals(resumed), "GetRunStatus must match latest RunStatus");
        } finally {
            channel.shutdownNow();
            channel.awaitTermination(5, TimeUnit.SECONDS);
            server.shutdownNow();
            server.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    private static void emitVectors(Map<String, Object> spec, Path outDir) throws IOException {
        Files.createDirectories(outDir);
        for (Object item : asList(spec.get("commands"))) {
            Map<String, Object> c = asMap(item);
            RunCommand msg = buildCommand(c);
            byte[] bytes = msg.toByteArray();
            if ("cmd_zero".equals(asString(c.get("id")))) {
                require(bytes.length == 0, "Expected 0-byte proto3 encoding for cmd_zero");
            }
            Files.write(outDir.resolve(asString(c.get("id")) + ".bin"), bytes);
        }
        for (Object item : asList(spec.get("statuses"))) {
            Map<String, Object> s = asMap(item);
            RunStatus msg = buildStatus(s);
            byte[] bytes = msg.toByteArray();
            if ("status_zero".equals(asString(s.get("id")))) {
                require(bytes.length == 0, "Expected 0-byte proto3 encoding for status_zero");
            }
            Files.write(outDir.resolve(asString(s.get("id")) + ".bin"), bytes);
        }
    }

    private static Map<String, String> verifyRoundTrip(Map<String, Object> spec, Path buildDir) throws IOException {
        Path javaOut = buildDir.resolve("wire/java-out");
        Path goRoundTrip = buildDir.resolve("wire/go-roundtrip");
        Path goOut = buildDir.resolve("wire/go-out");
        Path javaRoundTrip = buildDir.resolve("wire/java-roundtrip");
        Files.createDirectories(javaRoundTrip);

        Map<String, String> wireHex = new LinkedHashMap<>();

        for (Object item : asList(spec.get("commands"))) {
            Map<String, Object> c = asMap(item);
            String id = asString(c.get("id"));
            byte[] jBytes = Files.readAllBytes(javaOut.resolve(id + ".bin"));
            byte[] gRtBytes = Files.readAllBytes(goRoundTrip.resolve(id + ".bin"));
            byte[] gOutBytes = Files.readAllBytes(goOut.resolve(id + ".bin"));

            RunCommand fromGoRt = RunCommand.parseFrom(gRtBytes);
            assertCommandMatches(id + " (java->go->java)", c, fromGoRt);

            RunCommand fromGoOut = RunCommand.parseFrom(gOutBytes);
            assertCommandMatches(id + " (go->java)", c, fromGoOut);

            byte[] jRtBytes = fromGoOut.toByteArray();
            Files.write(javaRoundTrip.resolve(id + ".bin"), jRtBytes);

            require(Arrays.equals(jBytes, gRtBytes), "Wire mismatch java-out vs go-roundtrip for " + id);
            require(Arrays.equals(jBytes, gOutBytes), "Wire mismatch java-out vs go-out for " + id);
            require(Arrays.equals(jBytes, jRtBytes), "Wire mismatch java-out vs java-roundtrip for " + id);
            wireHex.put(id, HEX.formatHex(jRtBytes));
        }

        for (Object item : asList(spec.get("statuses"))) {
            Map<String, Object> s = asMap(item);
            String id = asString(s.get("id"));
            byte[] jBytes = Files.readAllBytes(javaOut.resolve(id + ".bin"));
            byte[] gRtBytes = Files.readAllBytes(goRoundTrip.resolve(id + ".bin"));
            byte[] gOutBytes = Files.readAllBytes(goOut.resolve(id + ".bin"));

            RunStatus fromGoRt = RunStatus.parseFrom(gRtBytes);
            assertStatusMatches(id + " (java->go->java)", s, fromGoRt);

            RunStatus fromGoOut = RunStatus.parseFrom(gOutBytes);
            assertStatusMatches(id + " (go->java)", s, fromGoOut);

            byte[] jRtBytes = fromGoOut.toByteArray();
            Files.write(javaRoundTrip.resolve(id + ".bin"), jRtBytes);

            require(Arrays.equals(jBytes, gRtBytes), "Wire mismatch java-out vs go-roundtrip for " + id);
            require(Arrays.equals(jBytes, gOutBytes), "Wire mismatch java-out vs go-out for " + id);
            require(Arrays.equals(jBytes, jRtBytes), "Wire mismatch java-out vs java-roundtrip for " + id);
            wireHex.put(id, HEX.formatHex(jRtBytes));
        }
        return wireHex;
    }

    private static RunCommand buildCommand(Map<String, Object> c) {
        return RunCommand.newBuilder()
                .setRunId(asString(c.get("run_id")))
                .setCommandId(asString(c.get("command_id")))
                .setExpectedRunVersion(Long.parseUnsignedLong(asString(c.get("expected_run_version"))))
                .build();
    }

    private static RunStatus buildStatus(Map<String, Object> s) {
        return RunStatus.newBuilder()
                .setRunId(asString(s.get("run_id")))
                .setVersion(Long.parseUnsignedLong(asString(s.get("version"))))
                .setState(RunStatus.State.valueOf(asString(s.get("state"))))
                .setCommittedOrdinal(Long.parseUnsignedLong(asString(s.get("committed_ordinal"))))
                .setCheckpointRef(asString(s.get("checkpoint_ref")))
                .build();
    }

    private static void assertCommandMatches(String label, Map<String, Object> expected, RunCommand actual) {
        require(actual.getRunId().equals(asString(expected.get("run_id"))), label + ": run_id");
        require(actual.getCommandId().equals(asString(expected.get("command_id"))), label + ": command_id");
        require(Long.toUnsignedString(actual.getExpectedRunVersion()).equals(asString(expected.get("expected_run_version"))),
                label + ": expected_run_version");
    }

    private static void assertStatusMatches(String label, Map<String, Object> expected, RunStatus actual) {
        require(actual.getRunId().equals(asString(expected.get("run_id"))), label + ": run_id");
        require(Long.toUnsignedString(actual.getVersion()).equals(asString(expected.get("version"))),
                label + ": version");
        require(actual.getState().name().equals(asString(expected.get("state"))), label + ": state name");
        require(actual.getStateValue() == asInt(expected.get("state_number")), label + ": state number");
        require(Long.toUnsignedString(actual.getCommittedOrdinal()).equals(asString(expected.get("committed_ordinal"))),
                label + ": committed_ordinal");
        require(actual.getCheckpointRef().equals(asString(expected.get("checkpoint_ref"))),
                label + ": checkpoint_ref");
    }

    private static void writeSummary(Map<String, Object> spec, Map<String, String> wireHex, Path out) throws IOException {
        List<String> methodFullNames = WorkerControlGrpc.getServiceDescriptor().getMethods().stream()
                .map(MethodDescriptor::getFullMethodName)
                .sorted()
                .toList();
        List<String> states = Arrays.stream(RunStatus.State.values())
                .filter(s -> s != RunStatus.State.UNRECOGNIZED)
                .sorted(Comparator.comparingInt(RunStatus.State::getNumber))
                .map(s -> s.getNumber() + ":" + s.name())
                .toList();

        StringBuilder sb = new StringBuilder();
        sb.append("{\n");
        sb.append("  \"service\": ").append(jsonString(WorkerControlGrpc.SERVICE_NAME)).append(",\n");
        sb.append("  \"methods\": [");
        for (int i = 0; i < methodFullNames.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(jsonString(methodFullNames.get(i)));
        }
        sb.append("],\n");
        sb.append("  \"states\": [");
        for (int i = 0; i < states.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(jsonString(states.get(i)));
        }
        sb.append("],\n");
        sb.append("  \"wireHex\": {\n");
        List<String> keys = new ArrayList<>(wireHex.keySet());
        for (int i = 0; i < keys.size(); i++) {
            String k = keys.get(i);
            sb.append("    ").append(jsonString(k)).append(": ").append(jsonString(wireHex.get(k)));
            if (i + 1 < keys.size()) sb.append(",");
            sb.append("\n");
        }
        sb.append("  }\n");
        sb.append("}\n");
        Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
    }

    private static String jsonString(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '\\' || ch == '"') {
                sb.append('\\').append(ch);
            } else {
                sb.append(ch);
            }
        }
        return sb.append('"').toString();
    }

    private static void require(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        return (Map<String, Object>) o;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> asList(Object o) {
        return (List<Object>) o;
    }

    private static String asString(Object o) {
        return (String) o;
    }

    private static int asInt(Object o) {
        return ((Number) o).intValue();
    }

    private static final class InMemoryWorkerControl extends WorkerControlGrpc.WorkerControlImplBase {
        private final Map<String, RunStatus> priorCommands = new HashMap<>();
        private RunStatus current = RunStatus.getDefaultInstance();

        private void apply(RunCommand req, RunStatus.State nextState, long nextVersion, long nextOrdinal,
                           String checkpoint, StreamObserver<RunStatus> out) {
            RunStatus prior = priorCommands.get(req.getCommandId());
            if (prior != null) {
                out.onNext(prior);
                out.onCompleted();
                return;
            }
            if (req.getExpectedRunVersion() != current.getVersion()) {
                out.onError(Status.FAILED_PRECONDITION
                        .withDescription("version mismatch")
                        .asRuntimeException());
                return;
            }
            current = RunStatus.newBuilder()
                    .setRunId(req.getRunId())
                    .setVersion(nextVersion)
                    .setState(nextState)
                    .setCommittedOrdinal(nextOrdinal)
                    .setCheckpointRef(checkpoint)
                    .build();
            priorCommands.put(req.getCommandId(), current);
            out.onNext(current);
            out.onCompleted();
        }

        @Override
        public void startRun(RunCommand req, StreamObserver<RunStatus> out) {
            apply(req, RunStatus.State.RUNNING, 1L, 10L, "chk-start", out);
        }

        @Override
        public void pauseRun(RunCommand req, StreamObserver<RunStatus> out) {
            long highBit = Long.parseUnsignedLong("9223372036854775808");
            apply(req, RunStatus.State.PAUSED, highBit, highBit, "chk-pause", out);
        }

        @Override
        public void resumeRun(RunCommand req, StreamObserver<RunStatus> out) {
            long maxU64 = Long.parseUnsignedLong("18446744073709551615");
            apply(req, RunStatus.State.RUNNING, maxU64, maxU64, "chk-resume", out);
        }

        @Override
        public void getRunStatus(RunCommand req, StreamObserver<RunStatus> out) {
            out.onNext(current);
            out.onCompleted();
        }
    }

    /** Minimal dependency-free JSON parser for vectors.json (objects, arrays, strings, integers). */
    private static final class SimpleJson {
        private final String s;
        private int i;

        private SimpleJson(String s) {
            this.s = s;
        }

        static Object parse(String s) {
            SimpleJson p = new SimpleJson(s);
            Object val = p.value();
            p.ws();
            if (p.i != p.s.length()) {
                throw new IllegalArgumentException("Trailing JSON content at " + p.i);
            }
            return val;
        }

        private void ws() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
        }

        private Object value() {
            ws();
            char ch = s.charAt(i);
            return switch (ch) {
                case '{' -> object();
                case '[' -> array();
                case '"' -> string();
                default -> integer();
            };
        }

        private Map<String, Object> object() {
            expect('{');
            Map<String, Object> map = new LinkedHashMap<>();
            ws();
            if (peek('}')) {
                i++;
                return map;
            }
            while (true) {
                ws();
                String key = string();
                ws();
                expect(':');
                map.put(key, value());
                ws();
                if (peek('}')) {
                    i++;
                    return map;
                }
                expect(',');
            }
        }

        private List<Object> array() {
            expect('[');
            List<Object> list = new ArrayList<>();
            ws();
            if (peek(']')) {
                i++;
                return list;
            }
            while (true) {
                list.add(value());
                ws();
                if (peek(']')) {
                    i++;
                    return list;
                }
                expect(',');
            }
        }

        private String string() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (i < s.length()) {
                char ch = s.charAt(i++);
                if (ch == '"') return sb.toString();
                if (ch == '\\') {
                    char esc = s.charAt(i++);
                    switch (esc) {
                        case '"', '\\', '/' -> sb.append(esc);
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                            i += 4;
                        }
                        default -> throw new IllegalArgumentException("Unsupported escape \\" + esc);
                    }
                } else {
                    sb.append(ch);
                }
            }
            throw new IllegalArgumentException("Unterminated JSON string");
        }

        private Long integer() {
            int start = i;
            if (s.charAt(i) == '-') i++;
            while (i < s.length() && Character.isDigit(s.charAt(i))) i++;
            return Long.parseLong(s.substring(start, i));
        }

        private boolean peek(char ch) {
            return i < s.length() && s.charAt(i) == ch;
        }

        private void expect(char ch) {
            if (!peek(ch)) {
                throw new IllegalArgumentException("Expected '" + ch + "' at " + i);
            }
            i++;
        }
    }
}
