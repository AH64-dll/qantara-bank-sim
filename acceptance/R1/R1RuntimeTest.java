package bank.r1;

import static org.junit.jupiter.api.Assertions.*;

import bank.access.AccessService;
import bank.bootstrap.InstitutionalSeeder;
import bank.bootstrap.ScalePopulationSeeder;
import bank.integration.PooledDataSource;
import bank.integration.WriterFenceService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

public class R1RuntimeTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void pooledDataSourceEnforcesBoundsTimeoutsAndRollbackHygiene() throws Exception {
        AtomicInteger created = new AtomicInteger();
        AtomicInteger rollbacks = new AtomicInteger();

        javax.sql.DataSource fakeDelegate = (javax.sql.DataSource) Proxy.newProxyInstance(
                javax.sql.DataSource.class.getClassLoader(),
                new Class<?>[] { javax.sql.DataSource.class },
                (p, m, a) -> {
                    if ("getConnection".equals(m.getName())) {
                        created.incrementAndGet();
                        AtomicBoolean autoCommit = new AtomicBoolean(true);
                        AtomicBoolean closed = new AtomicBoolean(false);
                        Statement mockStmt = (Statement) Proxy.newProxyInstance(
                                Statement.class.getClassLoader(),
                                new Class<?>[] { Statement.class },
                                (sp, sm, sa) -> "execute".equals(sm.getName()) ? Boolean.TRUE : null);
                        return Proxy.newProxyInstance(
                                Connection.class.getClassLoader(),
                                new Class<?>[] { Connection.class },
                                (cp, cm, ca) -> switch (cm.getName()) {
                                    case "createStatement" -> mockStmt;
                                    case "setAutoCommit" -> { autoCommit.set((Boolean) ca[0]); yield null; }
                                    case "getAutoCommit" -> autoCommit.get();
                                    case "rollback" -> { rollbacks.incrementAndGet(); yield null; }
                                    case "isClosed" -> closed.get();
                                    case "close" -> { closed.set(true); yield null; }
                                    case "isValid" -> true;
                                    case "getTransactionIsolation" -> Connection.TRANSACTION_READ_COMMITTED;
                                    case "setTransactionIsolation" -> null;
                                    case "isReadOnly" -> false;
                                    case "setReadOnly" -> null;
                                    default -> null;
                                });
                    }
                    return null;
                });

        try (PooledDataSource pool = new PooledDataSource(fakeDelegate, 2, 1, 80L, 5000)) {
            Connection c1 = pool.getConnection();
            c1.setAutoCommit(false); // simulate caller leaving tx uncommitted before close
            Connection c2 = pool.getConnection();
            assertEquals(2, pool.metrics().active());

            SQLException exhausted = assertThrows(SQLException.class, pool::getConnection);
            assertTrue(exhausted.getMessage().contains("exhausted"));
            assertEquals(1L, pool.metrics().borrowTimeouts());

            c1.close();
            assertEquals(1, rollbacks.get(), "Returning dirty connection must auto-rollback");
            c2.close();
            assertEquals(0, pool.metrics().active());
            assertEquals(2, pool.metrics().idle());

            var exec = Executors.newFixedThreadPool(8);
            try {
                List<Callable<Boolean>> tasks = new ArrayList<>();
                for (int i = 0; i < 32; i++) {
                    tasks.add(() -> {
                        try (Connection c = pool.getConnection()) {
                            Thread.sleep(5);
                            return !c.isClosed();
                        }
                    });
                }
                for (Future<Boolean> f : exec.invokeAll(tasks)) {
                    assertTrue(f.get());
                }
            } finally {
                exec.shutdownNow();
            }
            assertTrue(created.get() <= 2, "Pool must reuse physical connections within bound");
        }
    }

    @Test
    void writerFencingAndScalePopulationSeederWorkEndToEndAndIdempotently() throws Exception {
        String dbUrl = System.getenv("BANK_DB_URL");
        String dbUser = System.getenv("BANK_DB_USER");
        String dbPassword = System.getenv("BANK_DB_PASSWORD");
        assertNotNull(dbUrl, "BANK_DB_URL is required");

        try (PooledDataSource ds = PooledDataSource.forPostgres(dbUrl, dbUser, dbPassword, 16, 2, 5000, 30000)) {
            Path tmpDir = Files.createTempDirectory("r1-junit-seed-");
            Path usersPath = tmpDir.resolve("users.json");
            Path seedPath = tmpDir.resolve("seed.json");
            Path scaleUsersPath = tmpDir.resolve("scale-users.json");
            Path scaleOutPath = tmpDir.resolve("scale-manifest.json");

            ObjectNode users = MAPPER.createObjectNode();
            for (String key : List.of(
                    "tellerA", "tellerB", "branchMgrB", "staffOps", "corpPrep", "corpSign",
                    "hh01", "hh02", "merch01", "treasuryDealer", "treasuryReviewer",
                    "riskAnalyst", "headOfRisk", "complianceOfficer", "amlOfficer", "privacyOfficer",
                    "financeMaker", "financeController", "internalAuditor", "extAud1", "extAud2",
                    "shareholder1", "ceoExec", "supervisor", "simController", "techOps", "nedChair")) {
                users.putObject(key).put("subject", "r1test-" + key + "-" + UUID.randomUUID());
            }
            MAPPER.writeValue(usersPath.toFile(), users);

            InstitutionalSeeder.seedRun(
                    (PGSimpleDataSource) ds.unwrap(PGSimpleDataSource.class),
                    usersPath, seedPath,
                    InstitutionalSeeder.CONV_CAPITAL_PIASTRES,
                    InstitutionalSeeder.ISL_CAPITAL_PIASTRES);

            JsonNode seedJson = MAPPER.readTree(seedPath.toFile());
            UUID runId = UUID.fromString(seedJson.get("runId").asText());

            // 1. WriterFenceService lifecycle, stale rejection, and immutable audit enforcement
            WriterFenceService fence = new WriterFenceService(ds);
            WriterFenceService.Lease l1 = fence.acquireOrPromote(runId, "writer-1", Duration.ofSeconds(30), "test-init");
            assertEquals(1L, l1.fencingToken());
            fence.assertActiveWriter(runId, "writer-1", 1L);

            WriterFenceService.Lease l2 = fence.acquireOrPromote(runId, "writer-2", Duration.ofSeconds(30), "failover");
            assertEquals(2L, l2.fencingToken());
            assertThrows(WriterFenceService.WriterFencedException.class,
                    () -> fence.assertActiveWriter(runId, "writer-1", 1L));
            assertThrows(WriterFenceService.WriterFencedException.class,
                    () -> fence.assertActiveWriter(runId, null, 0L));

            ObjectNode opSnap = fence.captureSnapshotManifest(runId, "r1-junit-manifest-1");
            assertEquals(2L, opSnap.get("fencingToken").asLong());
            assertFalse(opSnap.get("walLsn").asText().isBlank());

            try (Connection c = ds.getConnection()) {
                SQLException immut = assertThrows(SQLException.class, () -> {
                    try (PreparedStatement ps = c.prepareStatement(
                            "DELETE FROM integration.writer_lease_audit WHERE run = ?")) {
                        ps.setObject(1, runId);
                        ps.executeUpdate();
                    }
                });
                assertEquals("55000", immut.getSQLState());
            }

            // 2. Restartable idempotency of ScalePopulationSeeder (2 branches, 40 customers, 5 employees)
            ObjectNode su = MAPPER.createObjectNode();
            var sc = su.putArray("customers");
            for (int i = 0; i < 4; i++) {
                sc.addObject()
                        .put("index", i)
                        .put("username", "r1j-c-" + i)
                        .put("subject", "r1j-sub-c-" + i + "-" + UUID.randomUUID())
                        .put("password", "synthetic-only");
            }
            var st = su.putArray("tellers");
            st.addObject()
                    .put("index", 0)
                    .put("username", "r1j-t-0")
                    .put("subject", "r1j-sub-t-0-" + UUID.randomUUID())
                    .put("password", "synthetic-only");
            MAPPER.writeValue(scaleUsersPath.toFile(), su);

            ObjectNode first = ScalePopulationSeeder.seedPopulation(
                    ds, seedPath, scaleUsersPath, scaleOutPath, 2, 40, 5, 1_000_000L);
            ObjectNode second = ScalePopulationSeeder.seedPopulation(
                    ds, seedPath, scaleUsersPath, scaleOutPath, 2, 40, 5, 1_000_000L);

            assertEquals("500000000000", first.get("gl3010CapitalPiastres").asText());
            assertEquals(first.get("dbAccounts").asLong(), second.get("dbAccounts").asLong(),
                    "Re-seeding must be strictly idempotent");
            assertEquals(0, second.get("unbalancedBuckets").asInt());

            try (Connection c = ds.getConnection();
                 PreparedStatement ps = c.prepareStatement(
                         "SELECT COUNT(*) FROM integration.writer_lease_audit WHERE run = ? AND action = 'REJECT_STALE'")) {
                ps.setObject(1, runId);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertTrue(rs.getInt(1) >= 2);
                }
            }

            // Release lease on test run cleanly
            fence.fence(runId, "junit-complete");
        }
    }
}
