package com.feijimiao.xianyuassistant.service.delivery;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.sqlite.SQLiteConfig;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class InventoryTransactionTest {
    @TempDir Path directory;
    private DriverManagerDataSource ds;
    private JdbcTemplate jdbc;
    private InventoryTransaction inventory;

    @BeforeEach void setup() {
        ds = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("inventory.db"));
        var config = new SQLiteConfig(); config.setJournalMode(SQLiteConfig.JournalMode.WAL); config.setBusyTimeout(50);
        ds.setConnectionProperties(config.toProperties());
        jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE stock (id INTEGER PRIMARY KEY, used INTEGER DEFAULT 0)");
        jdbc.update("INSERT INTO stock(id) VALUES (1), (2), (3)");
        inventory = new InventoryTransaction(new DataSourceTransactionManager(ds));
    }

    @Test void retriesWithFreshSnapshotAfterAnotherConnectionWrites() {
        var attempts = new AtomicInteger();
        inventory.execute(() -> {
            jdbc.queryForObject("SELECT COUNT(*) FROM stock WHERE used=0", Integer.class);
            if (attempts.incrementAndGet() == 1) {
                try (Connection other = ds.getConnection(); var statement = other.createStatement()) {
                    statement.executeUpdate("UPDATE stock SET used=1 WHERE id=3");
                } catch (Exception e) { throw new RuntimeException(e); }
            }
            // First attempt raises SQLITE_BUSY_SNAPSHOT when upgrading its stale read snapshot.
            jdbc.update("UPDATE stock SET used=1 WHERE id=1");
            return null;
        });
        assertEquals(2, attempts.get());
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM stock WHERE used=1", Integer.class));
    }

    @Test void competingReservationsStaySerializedThroughCommit() throws Exception {
        var executor = Executors.newFixedThreadPool(2);
        try {
            Callable<Integer> reserve = () -> inventory.execute(() -> {
                int id = jdbc.queryForObject("SELECT id FROM stock WHERE used=0 ORDER BY id LIMIT 1", Integer.class);
                jdbc.update("UPDATE stock SET used=1 WHERE id=?", id);
                return id;
            });
            var first = executor.submit(reserve); var second = executor.submit(reserve);
            assertNotEquals(first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS));
            assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM stock WHERE used=1", Integer.class));
        } finally { executor.shutdownNow(); }
    }

    @Test void permanentWriterLockHasBoundedRetriesAndConsumesNothing() throws Exception {
        try (Connection other = ds.getConnection()) {
            other.setAutoCommit(false);
            try (var statement = other.createStatement()) { statement.executeUpdate("UPDATE stock SET used=1 WHERE id=3"); }
            var attempts = new AtomicInteger();
            assertThrows(RuntimeException.class, () -> inventory.execute(() -> {
                attempts.incrementAndGet();
                jdbc.update("UPDATE stock SET used=1 WHERE id=1"); return null;
            }));
            assertEquals(4, attempts.get());
            other.rollback();
        }
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM stock WHERE used=1", Integer.class));
    }

    @Test void businessFailureRollsBackWithoutRetry() {
        var attempts = new AtomicInteger();
        assertThrows(IllegalStateException.class, () -> inventory.execute(() -> {
            attempts.incrementAndGet(); jdbc.update("UPDATE stock SET used=1 WHERE id=1");
            throw new IllegalStateException("库存不足");
        }));
        assertEquals(1, attempts.get());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM stock WHERE used=1", Integer.class));
    }

    @Test void uncertainCommitIsNeverReplayed() {
        var manager = new DataSourceTransactionManager(ds) {
            @Override protected void doCommit(DefaultTransactionStatus status) {
                super.doCommit(status);
                throw new TransactionSystemException("commit outcome unknown", new java.sql.SQLException("busy", null, 5));
            }
        };
        var attempts = new AtomicInteger();
        assertThrows(TransactionSystemException.class, () -> new InventoryTransaction(manager).execute(() -> {
            attempts.incrementAndGet(); jdbc.update("UPDATE stock SET used=1 WHERE id=1"); return null;
        }));
        assertEquals(1, attempts.get());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM stock WHERE used=1", Integer.class));
    }
}
