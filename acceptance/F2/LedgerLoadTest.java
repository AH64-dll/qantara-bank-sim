package bank.accounting;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

import static bank.accounting.AccountingTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/** EG06 regression for the period writer fence. Excludes connection setup and daily close. */
class LedgerLoadTest {
    private static final Path FILE = Path.of(System.getenv("EVIDENCE"), "ledger-load.json");
    private static final ObjectMapper JSON = new ObjectMapper();
    private record Lane(int id, Book book, UUID source, UUID recipient) {}
    private record Sample(List<Long> times, int replays, Map<String, UUID> ids, long finished) {}

    @Test
    void concurrentTransfersSurviveRestart() throws Exception {
        try (var db = openConnection()) {
            if ("verify".equals(System.getenv("BANK_RECOVERY_PHASE"))) {
                var rows = JSON.readTree(FILE.toFile());
                assertEquals(2, rows.size());
                for (var row : rows) {
                    var run = UUID.fromString(row.required("run").asText());
                    assertEquals(row.required("journalDigest").asText(), digest(journals(db, run)));
                    assertTrue(PositionService.verifyPositions(db, run).isClean());
                }
                return;
            }
            int workers = Integer.parseInt(System.getenv().getOrDefault("BANK_F2_WRITERS", "10"));
            int count = Integer.parseInt(System.getenv().getOrDefault("BANK_F2_TRANSFERS", "20"));
            assertTrue(workers >= 2 && workers <= 32 && workers % 2 == 0);
            assertTrue(count >= 1 && count <= 1000);
            var host = Map.of("postgres", db.getMetaData().getDatabaseProductVersion(),
                "java", Runtime.version().toString(), "logicalProcessors", Runtime.getRuntime().availableProcessors());
            JSON.writerWithDefaultPrettyPrinter().writeValue(FILE.resolveSibling("ledger-host.json").toFile(), host);
            JSON.writerWithDefaultPrettyPrinter().writeValue(FILE.toFile(), List.of(
                exercise(db, workers, count, false), exercise(db, workers, count, true)));
        }
    }

    private static Map<String, Object> exercise(Connection db, int workers, int count, boolean shared)
            throws Exception {
        var ctx = createRun(db);
        var lanes = new ArrayList<Lane>();
        var ids = new TreeMap<String, UUID>();
        int sendCount = count * (shared ? workers / 2 : 1);
        for (int i = 0; i < workers; i++) {
            Book book = i % 2 == 0 ? Book.CONV : Book.ISL;
            boolean newSource = !shared || i < 2;
            UUID source = newSource ? UUID.randomUUID() : lanes.get(i % 2).source();
            UUID recipient = UUID.randomUUID();
            lanes.add(new Lane(i, book, source, recipient));
            PositionService.createPosition(db, ctx.run(), recipient, book, 0L, null, ctx.actor(), ctx.correlation());
            if (newSource) {
                PositionService.createPosition(db, ctx.run(), source, book, 0L, null, ctx.actor(), ctx.correlation());
                String key = "fund-" + i;
                UUID cash = book == Book.CONV ? ctx.cashA() : ctx.cashB();
                long amount = 100L * sendCount;
                var result = LedgerService.post(db, request(ctx, key, List.of(
                    PostingLine.forCashUnit("1020", book, ctx.branchA(), cash, Side.D, amount),
                    PostingLine.forAccount("2010", book, ctx.branchA(), source, Side.C, amount))));
                ids.put(key, result.journalId());
            }
        }
        db.commit();
        var start = new AtomicLong();
        var ready = new CyclicBarrier(workers, () -> start.set(System.nanoTime()));
        List<Sample> samples = new ArrayList<>();
        try (var pool = Executors.newFixedThreadPool(workers)) {
            var tasks = lanes.stream().<Callable<Sample>>map(l -> () -> send(ctx, l, count, ready)).toList();
            for (var task : pool.invokeAll(tasks, 5, TimeUnit.MINUTES)) samples.add(task.get());
        }
        for (var sample : samples) ids.putAll(sample.ids());
        assertEquals(workers * count + (shared ? 2 : workers), ids.size());
        assertEquals(ids, journals(db, ctx.run()));
        for (var lane : lanes) {
            var src = PositionService.getPosition(db, ctx.run(), lane.source()).orElseThrow();
            var dst = PositionService.getPosition(db, ctx.run(), lane.recipient()).orElseThrow();
            assertEquals(0, src.booked());
            assertEquals(sendCount + 1, src.lastSeq());
            assertEquals(count * 100L, dst.booked());
            assertEquals(count, dst.lastSeq());
        }
        assertTrue(PositionService.verifyPositions(db, ctx.run()).isClean());
        PeriodService.rollDate(db, ctx.run(), ctx.period().id(), DEFAULT_DATE.plusDays(1),
            DEFAULT_INSTANT.plusSeconds(3600), ctx.actor(), UUID.randomUUID());
        db.commit();
        var close = PeriodService.closeAndSealPeriod(db, ctx.run(), ctx.period().id(),
            List.of(Book.CONV, Book.ISL), DEFAULT_INSTANT.plusSeconds(3660), ctx.actor(), UUID.randomUUID());
        db.commit();
        var books = new TreeMap<String, Object>();
        for (var tb : close.trialBalances()) {
            books.put(tb.book().name(), Map.of("funding", tb.byCode("2010").netNormalBalance().toString(),
                "grossDebits", tb.grossDebits().toString(), "grossCredits", tb.grossCredits().toString()));
        }
        return Map.of("mode", shared ? "shared" : "independent", "workers", workers, "perWorker", count,
            "run", ctx.run(), "journalDigest", digest(ids), "books", books,
            "elapsedNanos", samples.stream().mapToLong(s -> s.finished() - start.get()).max().orElseThrow(),
            "latencyNanos", samples.stream().flatMap(s -> s.times().stream()).toList(),
            "replays", samples.stream().mapToInt(Sample::replays).sum());
    }

    private static PostingRequest request(RunContext ctx, String key, List<PostingLine> lines) {
        return PostingRequest.ordinary(ctx.run(), key, "J02:v1", ctx.period().id(), DEFAULT_DATE,
            DEFAULT_INSTANT, key, ctx.actor(), UUID.randomUUID(), lines);
    }

    private static Sample send(RunContext ctx, Lane lane, int count, CyclicBarrier ready) throws Exception {
        var times = new ArrayList<Long>();
        var ids = new HashMap<String, UUID>();
        int replays = 0;
        try (var db = openConnection(); var settings = db.createStatement()) {
            settings.execute("SET lock_timeout = '10s'; SET statement_timeout = '30s'");
            db.commit();
            ready.await(30, TimeUnit.SECONDS);
            for (int i = 1; i <= count; i++) {
                if (Thread.interrupted()) throw new InterruptedException();
                String key = "send-" + lane.id() + "-" + i;
                var transfer = request(ctx, key, List.of(
                    PostingLine.forAccount("2010", lane.book(), ctx.branchA(), lane.source(), Side.D, 100),
                    PostingLine.forAccount("2010", lane.book(), ctx.branchA(), lane.recipient(), Side.C, 100)));
                long t = System.nanoTime();
                var posted = LedgerService.post(db, transfer);
                db.commit();
                times.add(System.nanoTime() - t);
                assertFalse(posted.idempotentReplay());
                ids.put(key, posted.journalId());
                if (i % 10 == 0) {
                    var retry = LedgerService.post(db, transfer);
                    db.commit();
                    assertTrue(retry.idempotentReplay());
                    assertEquals(posted.journalId(), retry.journalId());
                    replays++;
                }
            }
            return new Sample(times, replays, ids, System.nanoTime());
        }
    }

    private static SortedMap<String, UUID> journals(Connection db, UUID run) throws Exception {
        var ids = new TreeMap<String, UUID>();
        try (var ps = db.prepareStatement("SELECT effect,id FROM ledger.journal WHERE run=?")) {
            ps.setObject(1, run);
            try (var rows = ps.executeQuery()) {
                while (rows.next()) assertNull(ids.put(rows.getString(1), rows.getObject(2, UUID.class)));
            }
        }
        return ids;
    }

    private static String digest(SortedMap<String, UUID> ids) throws Exception {
        return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
            .digest(JSON.writeValueAsBytes(ids)));
    }
}
