package ru.raskolnpc.core.database;

import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DatabaseManagerTest {

    @TempDir
    Path temporaryDirectory;

    @Test
    void closeIsIdempotentAndRejectsNewOperations() {
        JavaPlugin plugin = mock(JavaPlugin.class);
        when(plugin.getDataFolder()).thenReturn(new File(temporaryDirectory.toFile(), "plugin-data"));
        DatabaseManager manager = new DatabaseManager(plugin, "test.db", 1);

        assertDoesNotThrow(manager::close);
        assertDoesNotThrow(manager::close);
        CompletionException failure = assertThrows(CompletionException.class,
                () -> manager.initialize().join());
        assertTrue(failure.getCause().getMessage().contains("closed"));
    }

    @Test
    void closeWaitsForAcceptedDatabaseOperationsToDrain() throws Exception {
        JavaPlugin plugin = mock(JavaPlugin.class);
        when(plugin.getDataFolder()).thenReturn(
                new File(temporaryDirectory.toFile(), "drain-data"));
        DatabaseManager manager = new DatabaseManager(plugin, "drain.db", 1);
        manager.initialize().join();

        CountDownLatch operationStarted = new CountDownLatch(1);
        CountDownLatch releaseOperation = new CountDownLatch(1);
        CompletableFuture<Void> accepted = manager.execute(connection -> {
            operationStarted.countDown();
            try {
                if (!releaseOperation.await(1, TimeUnit.SECONDS)) {
                    throw new SQLException("Test operation timed out.");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new SQLException("Test operation was interrupted.", interrupted);
            }
        });

        assertTrue(operationStarted.await(1, TimeUnit.SECONDS));
        CompletableFuture<Void> closing = CompletableFuture.runAsync(manager::close);
        releaseOperation.countDown();

        closing.get(2, TimeUnit.SECONDS);
        assertDoesNotThrow(accepted::join);
        assertDoesNotThrow(manager::close);
    }

    @Test
    void transactionRollsBackAndForeignKeysAreEnabledOnEveryConnection() {
        JavaPlugin plugin = mock(JavaPlugin.class);
        when(plugin.getDataFolder()).thenReturn(
                new File(temporaryDirectory.toFile(), "transaction-data"));
        when(plugin.getLogger()).thenReturn(Logger.getLogger("DatabaseManagerTest"));
        DatabaseManager manager = new DatabaseManager(plugin, "transaction.db", 2);

        try {
            manager.initialize().join();
            manager.execute(connection -> {
                try (var statement = connection.createStatement()) {
                    statement.execute("CREATE TABLE parents (id INTEGER PRIMARY KEY)");
                    statement.execute("""
                            CREATE TABLE children (
                                id INTEGER PRIMARY KEY,
                                parent_id INTEGER NOT NULL REFERENCES parents(id)
                            )
                            """);
                }
            }).join();

            CompletionException transactionFailure = assertThrows(CompletionException.class,
                    () -> manager.transaction(connection -> {
                        try (var statement = connection.createStatement()) {
                            statement.executeUpdate("INSERT INTO parents(id) VALUES (1)");
                            statement.executeUpdate(
                                    "INSERT INTO children(id, parent_id) VALUES (1, 1)");
                        }
                        throw new SQLException("Force rollback for test.");
                    }).join());
            assertNotNull(transactionFailure.getCause());

            assertEquals(0, manager.query(connection -> {
                try (var statement = connection.createStatement();
                     var result = statement.executeQuery("SELECT COUNT(*) FROM parents")) {
                    result.next();
                    return result.getInt(1);
                }
            }).join());
            assertEquals(0, manager.query(connection -> {
                try (var statement = connection.createStatement();
                     var result = statement.executeQuery("SELECT COUNT(*) FROM children")) {
                    result.next();
                    return result.getInt(1);
                }
            }).join());

            CompletionException foreignKeyFailure = assertThrows(CompletionException.class,
                    () -> manager.execute(connection -> {
                        try (var statement = connection.createStatement()) {
                            statement.executeUpdate(
                                    "INSERT INTO children(id, parent_id) VALUES (2, 999)");
                        }
                    }).join());
            assertNotNull(foreignKeyFailure.getCause());
        } finally {
            manager.close();
        }
    }
}
