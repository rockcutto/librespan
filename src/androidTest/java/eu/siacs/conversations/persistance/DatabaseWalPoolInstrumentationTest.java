package eu.siacs.conversations.persistance;

import static org.junit.Assert.*;

import android.content.Context;
import android.content.ContextWrapper;
import android.database.Cursor;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import eu.siacs.conversations.Config;
import java.io.File;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import android.database.sqlite.SQLiteConstraintException;
import net.zetetic.database.sqlcipher.SQLiteDatabase;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/** Real encrypted DB; a unique directory prevents touching the application's history. */
@RunWith(AndroidJUnit4.class)
public class DatabaseWalPoolInstrumentationTest {
    private static final String PASSWORD = "isolated-wal-test";
    private File directory;
    private Context isolatedContext;
    private DatabaseBackendImpl backend;
    private SQLiteDatabase db;

    @Before public void setUp() {
        final Context app = ApplicationProvider.getApplicationContext();
        directory = new File(app.getCacheDir(), "sqlcipher-wal-test-" + UUID.randomUUID());
        assertTrue(directory.mkdir());
        isolatedContext = new ContextWrapper(app) {
            @Override public File getDatabasePath(String name) {
                return new File(directory, name);
            }
        };
        assertNotEquals(app.getDatabasePath("history"), isolatedContext.getDatabasePath("history"));
        System.loadLibrary("sqlcipher");
        backend = new DatabaseBackendImpl(isolatedContext, PASSWORD);
        db = backend.getWritableDatabase();
        db.execSQL("CREATE TABLE wal_test_parent(id INTEGER PRIMARY KEY)");
        db.execSQL("CREATE TABLE wal_test_child(id INTEGER PRIMARY KEY, parent_id INTEGER NOT NULL REFERENCES wal_test_parent(id))");
        db.execSQL("INSERT INTO wal_test_parent(id) VALUES(1)");
    }

    @After public void tearDown() {
        if (backend != null) backend.close();
        if (directory != null) {
            final File[] files = directory.listFiles();
            if (files != null) for (File file : files) file.delete();
            directory.delete();
        }
    }

    private static long scalar(SQLiteDatabase database, String sql) {
        try (Cursor cursor = database.rawQuery(sql, null)) {
            assertTrue(cursor.moveToFirst());
            return cursor.getLong(0);
        }
    }

    private static String mode(SQLiteDatabase database) {
        try (Cursor cursor = database.rawQuery("PRAGMA journal_mode", null)) {
            assertTrue(cursor.moveToFirst());
            return cursor.getString(0);
        }
    }

    private static void assertConnectionProtection(SQLiteDatabase database) {
        // SELECT syntax is intentional: SQLCipher prepares bare PRAGMA statements with primary
        // affinity. These read-only table-valued PRAGMAs can run on a non-primary connection.
        assertEquals(1L, scalar(database, "SELECT * FROM pragma_foreign_keys"));
        assertEquals(1L, scalar(database, "SELECT * FROM pragma_secure_delete"));
    }

    @Test public void actualWalAllowsReadDuringUncommittedWriterAndProtectsBothConnections() throws Exception {
        assertTrue(Config.SQLCIPHER_WAL_CONNECTION_POOL);
        assertTrue(db.isWriteAheadLoggingEnabled());
        assertEquals("wal", mode(db));
        final var entered = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        final var workers = Executors.newFixedThreadPool(2);
        try {
            final var writer = workers.submit(() -> {
                db.beginTransactionNonExclusive();
                try {
                    assertConnectionProtection(db); // transaction pins the primary connection
                    db.execSQL("INSERT INTO wal_test_parent(id) VALUES(2)");
                    entered.countDown();
                    assertTrue(release.await(20, TimeUnit.SECONDS));
                    db.setTransactionSuccessful();
                    return true;
                } finally {
                    db.endTransaction();
                }
            });
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            final var reader = workers.submit(() -> {
                // Primary is still held by the writer; these queries must finish on a reader.
                assertConnectionProtection(db);
                return scalar(db, "SELECT count(*) FROM wal_test_parent");
            });
            assertEquals(1L, reader.get(10, TimeUnit.SECONDS).longValue());
            assertFalse(writer.isDone());
            release.countDown();
            assertTrue(writer.get(10, TimeUnit.SECONDS));
            assertEquals(2L, scalar(db, "SELECT count(*) FROM wal_test_parent"));
        } finally {
            release.countDown();
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(25, TimeUnit.SECONDS));
        }
    }

    @Test public void foreignKeysAndRollbackRemainEffectiveInWal() {
        assertTrue(db.isWriteAheadLoggingEnabled());
        db.beginTransactionNonExclusive();
        try {
            assertConnectionProtection(db);
            db.execSQL("INSERT INTO wal_test_parent(id) VALUES(2)");
            db.execSQL("INSERT INTO wal_test_child(id,parent_id) VALUES(1,2)");
            // Intentionally do not commit.
        } finally {
            db.endTransaction();
        }
        assertEquals(1L, scalar(db, "SELECT count(*) FROM wal_test_parent"));
        assertEquals(0L, scalar(db, "SELECT count(*) FROM wal_test_child"));
        try {
            db.execSQL("INSERT INTO wal_test_child(id,parent_id) VALUES(1,99)");
            fail("foreign key violation was accepted");
        } catch (SQLiteConstraintException expected) {
            assertEquals(0L, scalar(db, "SELECT count(*) FROM wal_test_child"));
        }
    }

    @Test public void committedRowsSurviveReopenAndSwitchingPoolConfiguration() {
        db.execSQL("INSERT INTO wal_test_parent(id) VALUES(2)");
        backend.close();
        backend = new DatabaseBackendImpl(isolatedContext, PASSWORD, false, false);
        db = backend.getWritableDatabase();
        assertFalse(db.isWriteAheadLoggingEnabled());
        assertEquals("delete", mode(db));
        assertConnectionProtection(db);
        assertEquals(2L, scalar(db, "SELECT count(*) FROM wal_test_parent"));
        db.execSQL("INSERT INTO wal_test_child(id,parent_id) VALUES(1,2)");
        backend.close();
        backend = new DatabaseBackendImpl(isolatedContext, PASSWORD, false, true);
        db = backend.getWritableDatabase();
        assertTrue(db.isWriteAheadLoggingEnabled());
        assertEquals("wal", mode(db));
        assertConnectionProtection(db);
        assertEquals(2L, scalar(db, "SELECT count(*) FROM wal_test_parent"));
        assertEquals(1L, scalar(db, "SELECT count(*) FROM wal_test_child"));
    }
}
