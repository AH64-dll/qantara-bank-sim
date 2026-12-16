package bank.integration;

import java.io.PrintWriter;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.Objects;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * Bounded, dependency-free JDBC connection pool with borrow timeouts, connection health
 * validation, statement timeout enforcement, automatic rollback-on-close hygiene, and
 * lock-free telemetry counters for production-parity R1 workloads.
 */
public final class PooledDataSource implements DataSource, AutoCloseable {
    public record PoolMetrics(
            int active,
            int idle,
            int maxSize,
            long borrowTotal,
            long borrowTimeouts,
            long borrowWaitMicrosTotal) {}

    private static final long VALIDATION_IDLE_THRESHOLD_MS = 30_000L;

    private record PooledEntry(Connection physical, long lastUsedMs) {}

    private final DataSource delegate;
    private final int maxPoolSize;
    private final int minIdle;
    private final long borrowTimeoutMs;
    private final int statementTimeoutMs;
    private final Semaphore permits;
    private final ConcurrentLinkedDeque<PooledEntry> idle = new ConcurrentLinkedDeque<>();
    private final AtomicInteger activeCount = new AtomicInteger();
    private final AtomicInteger idleCount = new AtomicInteger();
    private final AtomicLong borrowTotal = new AtomicLong();
    private final AtomicLong borrowTimeouts = new AtomicLong();
    private final AtomicLong borrowWaitMicrosTotal = new AtomicLong();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public PooledDataSource(
            DataSource delegate,
            int maxPoolSize,
            int minIdle,
            long borrowTimeoutMs,
            int statementTimeoutMs) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        if (maxPoolSize < 1) throw new IllegalArgumentException("maxPoolSize must be >= 1");
        if (minIdle < 0 || minIdle > maxPoolSize) throw new IllegalArgumentException("minIdle out of range");
        if (borrowTimeoutMs < 1) throw new IllegalArgumentException("borrowTimeoutMs must be >= 1");
        if (statementTimeoutMs < 0) throw new IllegalArgumentException("statementTimeoutMs must be >= 0");
        this.maxPoolSize = maxPoolSize;
        this.minIdle = minIdle;
        this.borrowTimeoutMs = borrowTimeoutMs;
        this.statementTimeoutMs = statementTimeoutMs;
        this.permits = new Semaphore(maxPoolSize);
    }

    public static PooledDataSource forPostgres(
            String dbUrl,
            String dbUser,
            String dbPassword,
            int maxPoolSize,
            int minIdle,
            long borrowTimeoutMs,
            int statementTimeoutMs) {
        PGSimpleDataSource pg = new PGSimpleDataSource();
        pg.setURL(Objects.requireNonNull(dbUrl, "dbUrl"));
        pg.setUser(Objects.requireNonNull(dbUser, "dbUser"));
        pg.setPassword(Objects.requireNonNull(dbPassword, "dbPassword"));
        pg.setReWriteBatchedInserts(true);
        pg.setConnectTimeout(5);
        pg.setSocketTimeout(Math.max(10, (statementTimeoutMs / 1000) + 15));
        return new PooledDataSource(pg, maxPoolSize, minIdle, borrowTimeoutMs, statementTimeoutMs);
    }

    /** Pre-warms up to {@code minIdle} connections once PostgreSQL is reachable. */
    public void warmUp() throws SQLException {
        while (!closed.get() && idleCount.get() < minIdle) {
            if (!permits.tryAcquire()) break;
            boolean added = false;
            Connection raw = null;
            try {
                if (closed.get() || idleCount.get() >= minIdle) {
                    break;
                }
                raw = openConfiguredConnection();
                idle.offerFirst(new PooledEntry(raw, System.currentTimeMillis()));
                idleCount.incrementAndGet();
                added = true;
            } finally {
                if (!added) {
                    closeQuietly(raw);
                }
                permits.release();
            }
        }
    }

    public PoolMetrics metrics() {
        return new PoolMetrics(
                Math.max(0, activeCount.get()),
                Math.max(0, idleCount.get()),
                maxPoolSize,
                borrowTotal.get(),
                borrowTimeouts.get(),
                borrowWaitMicrosTotal.get());
    }

    @Override
    public Connection getConnection() throws SQLException {
        if (closed.get()) {
            throw new SQLException("Connection pool is closed", "08003");
        }
        long startNs = System.nanoTime();
        boolean acquired;
        try {
            acquired = permits.tryAcquire(borrowTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new SQLException("Interrupted while waiting for DB connection", "08006", ie);
        }
        long waitUs = Math.max(0L, (System.nanoTime() - startNs) / 1_000L);
        borrowWaitMicrosTotal.addAndGet(waitUs);
        if (!acquired) {
            borrowTimeouts.incrementAndGet();
            throw new SQLException("DB connection pool exhausted after " + borrowTimeoutMs + "ms", "08006");
        }
        borrowTotal.incrementAndGet();

        Connection raw = null;
        boolean activeIncremented = false;
        boolean handoff = false;
        try {
            while (true) {
                PooledEntry entry = idle.pollFirst();
                if (entry == null) {
                    raw = openConfiguredConnection();
                    break;
                }
                idleCount.decrementAndGet();
                long ageMs = System.currentTimeMillis() - entry.lastUsedMs();
                boolean healthy = false;
                try {
                    healthy = !entry.physical().isClosed()
                            && (ageMs <= VALIDATION_IDLE_THRESHOLD_MS || entry.physical().isValid(2));
                } catch (SQLException ignored) {
                    healthy = false;
                }
                if (healthy) {
                    raw = entry.physical();
                    break;
                }
                closeQuietly(entry.physical());
            }
            if (!raw.getAutoCommit()) {
                raw.setAutoCommit(true);
            }
            if (raw.getTransactionIsolation() != Connection.TRANSACTION_READ_COMMITTED) {
                raw.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            }
            if (raw.isReadOnly()) {
                raw.setReadOnly(false);
            }
            activeCount.incrementAndGet();
            activeIncremented = true;
            Connection proxy = wrap(raw);
            handoff = true;
            return proxy;
        } finally {
            if (!handoff) {
                if (activeIncremented) {
                    activeCount.decrementAndGet();
                }
                closeQuietly(raw);
                permits.release();
            }
        }
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        return getConnection();
    }

    private Connection openConfiguredConnection() throws SQLException {
        Connection raw = delegate.getConnection();
        try {
            if (statementTimeoutMs > 0) {
                try (Statement st = raw.createStatement()) {
                    st.execute("SET statement_timeout = " + statementTimeoutMs);
                }
            }
            if (!raw.getAutoCommit()) {
                raw.setAutoCommit(true);
            }
            return raw;
        } catch (SQLException ex) {
            closeQuietly(raw);
            throw ex;
        }
    }

    private Connection wrap(Connection raw) {
        AtomicBoolean returned = new AtomicBoolean(false);
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[] { Connection.class },
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("close".equals(name) && method.getParameterCount() == 0) {
                        if (returned.compareAndSet(false, true)) {
                            releaseConnection(raw);
                        }
                        return null;
                    }
                    if ("isClosed".equals(name) && method.getParameterCount() == 0) {
                        return returned.get() || raw.isClosed();
                    }
                    if ("unwrap".equals(name) && method.getParameterCount() == 1) {
                        Class<?> iface = (Class<?>) args[0];
                        if (iface.isInstance(proxy)) return proxy;
                        return raw.unwrap(iface);
                    }
                    if ("isWrapperFor".equals(name) && method.getParameterCount() == 1) {
                        Class<?> iface = (Class<?>) args[0];
                        return iface.isInstance(proxy) || raw.isWrapperFor(iface);
                    }
                    if (returned.get()) {
                        throw new SQLException("Connection has already been returned to pool", "08003");
                    }
                    try {
                        return method.invoke(raw, args);
                    } catch (InvocationTargetException ite) {
                        throw ite.getCause() != null ? ite.getCause() : ite;
                    }
                });
    }

    private void releaseConnection(Connection raw) {
        try {
            boolean keep = !closed.get();
            if (keep) {
                try {
                    if (raw.isClosed()) {
                        keep = false;
                    } else {
                        if (!raw.getAutoCommit()) {
                            try {
                                raw.rollback();
                            } catch (SQLException ex) {
                                keep = false;
                            }
                            if (keep) {
                                raw.setAutoCommit(true);
                            }
                        }
                        if (keep && raw.getTransactionIsolation() != Connection.TRANSACTION_READ_COMMITTED) {
                            raw.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                        }
                        if (keep && raw.isReadOnly()) {
                            raw.setReadOnly(false);
                        }
                    }
                } catch (SQLException ex) {
                    keep = false;
                }
            }
            if (keep) {
                idle.offerFirst(new PooledEntry(raw, System.currentTimeMillis()));
                idleCount.incrementAndGet();
            } else {
                closeQuietly(raw);
            }
        } finally {
            activeCount.decrementAndGet();
            permits.release();
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        PooledEntry entry;
        while ((entry = idle.pollFirst()) != null) {
            idleCount.decrementAndGet();
            closeQuietly(entry.physical());
        }
    }

    private static void closeQuietly(Connection c) {
        if (c == null) return;
        try { c.close(); } catch (SQLException ignored) {}
    }

    @Override public PrintWriter getLogWriter() throws SQLException { return delegate.getLogWriter(); }
    @Override public void setLogWriter(PrintWriter out) throws SQLException { delegate.setLogWriter(out); }
    @Override public void setLoginTimeout(int seconds) throws SQLException { delegate.setLoginTimeout(seconds); }
    @Override public int getLoginTimeout() throws SQLException { return delegate.getLoginTimeout(); }
    @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException { return delegate.getParentLogger(); }

    @Override
    public <T> T unwrap(Class<T> iface) throws SQLException {
        if (iface.isInstance(this)) return iface.cast(this);
        return delegate.unwrap(iface);
    }

    @Override
    public boolean isWrapperFor(Class<?> iface) throws SQLException {
        return iface.isInstance(this) || delegate.isWrapperFor(iface);
    }
}
