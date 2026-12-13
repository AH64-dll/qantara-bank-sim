package bank.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

final class CommandStoreTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void twoClientsRetryWithFreshAuthorization() throws Exception {
        var database = new PGSimpleDataSource();
        database.setUrl(System.getenv("BANK_DB_URL"));
        database.setUser(System.getenv("BANK_DB_USER"));
        database.setPassword(System.getenv("BANK_DB_PASSWORD"));
        var store = new CommandStore(database);
        var run = UUID.randomUUID();
        try (var tx = database.getConnection();
             var insert = tx.prepareStatement("""
                  INSERT INTO integration.run(id,entity,calendar,policy,fixture_digest)
                  VALUES (?,'demo','Africa/Cairo','ORG-1',repeat('a',64))
                  """)) {
            insert.setObject(1,run);
            insert.executeUpdate();
        }
        var key = new CommandStore.Key(run, UUID.randomUUID(), "payroll", "retry-42");
        var approvals = new AtomicInteger();
        CommandStore.Authorization authorize = tx -> approvals.incrementAndGet();
        var starts = new CyclicBarrier(2);
        var expected = new CommandStore.Result(201,json.createObjectNode().put("instructionId", "pay-42"));
        var executions = new AtomicInteger();
        CommandStore.Operation execute = tx -> {
            executions.incrementAndGet();
            try (var insert = tx.prepareStatement("""
                    INSERT INTO integration.outbox(run,id,aggregate,kind,aggregate_version,payload,occurred)
                    VALUES (?,gen_random_uuid(),gen_random_uuid(),'test.v1',1,'{}',now())
                    """)) {
                insert.setObject(1,run);
                insert.executeUpdate();
            }
            return expected;
        };
        var body = json.createObjectNode().put("revision",1).put("amount","300000");
        var reordered = json.createObjectNode().put("amount","300000").put("revision",1);
        assertEquals(CommandStore.digest(body), CommandStore.digest(reordered));
        assertThrows(IllegalArgumentException.class, () -> CommandStore.digest(json.createObjectNode().put("money",1.5)));
        assertThrows(SQLException.class, () -> store.run(key,body,authorize,tx -> {
            execute.execute(tx);
            throw new SQLException("injected pre-commit failure");
        }));
        executions.set(0);
        Callable<CommandStore.Result> call = () -> {
            starts.await(10,TimeUnit.SECONDS);
            return store.run(key,body,authorize,execute);
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(call);
            var second = pool.submit(call);
            assertEquals(expected,first.get(10,TimeUnit.SECONDS));
            assertEquals(expected,second.get(10,TimeUnit.SECONDS));
        }
        assertEquals(expected,store.run(key,reordered,authorize,execute));
        assertThrows(CommandStore.KeyReused.class, () -> store.run(key,body.deepCopy().put("revision",2),authorize,execute));
        assertThrows(SecurityException.class, () -> store.run(key,body,tx -> {throw new SecurityException();},execute));
        assertEquals(5, approvals.get());
        assertEquals(1, executions.get());
        try (var tx = database.getConnection();
             var query = tx.prepareStatement("SELECT count(*) FROM integration.outbox WHERE run=?")) {
            query.setObject(1, run);
            try (var row = query.executeQuery()) {
                assertTrue(row.next());
                assertEquals(1,row.getInt(1));
            }
        }
    }
}
