package eu.siacs.conversations.persistance;

import static org.junit.Assert.*;

import android.database.sqlite.SQLiteDatabase;
import eu.siacs.conversations.entities.Message;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

@RunWith(RobolectricTestRunner.class)
public class MamIndependentOriginalSqlTest {
    private static SQLiteDatabase database() {
        final var db = SQLiteDatabase.create(null);
        db.execSQL("CREATE TABLE " + Message.TABLENAME + " (" + Message.CONVERSATION + " TEXT,"
                + Message.SERVER_MSG_ID + " TEXT," + Message.ROOM_STANZA_ID + " TEXT,"
                + Message.REMOTE_MSG_ID + " TEXT," + Message.STATUS + " INTEGER,"
                + Message.UUID + " TEXT," + Message.COUNTERPART + " TEXT,"
                + Message.OCCUPANT_ID + " TEXT," + Message.TYPE + " INTEGER,"
                + Message.MUC_MAM_ARCHIVE_UID + " TEXT," + Message.DEFERRED_ARCHIVE_UID + " TEXT)");
        return db;
    }

    @Test public void anIndependentArchiveEventIgnoresWeakIdsAndStillChecksArchiveAndRoomOwners() {
        try (final var db = database()) {
            db.execSQL("INSERT INTO messages VALUES ('room','uid-a',NULL,'client',0,"
                    + "'local-a','room/nick','occupant',0,NULL,NULL)");
            assertTrue(conflict(db, "room", "uid-b", "", false));
            assertFalse(conflict(db, "room", "uid-b", "", true));
            assertFalse(conflict(db, "room", "uid-b", "distinct-sid", true));
            assertTrue(conflict(db, "room", "uid-a", "", true));
            assertFalse(conflict(db, "other-room", "uid-a", "", true));

            db.execSQL("INSERT INTO messages VALUES ('room','other','uid-b','other-client',0,"
                    + "'local-b','room/nick','occupant',0,NULL,NULL)");
            assertTrue(conflict(db, "room", "uid-b", "", true));
            assertTrue(conflict(db, "room", "uid-c", "uid-b", true));
        }
    }

    @Test public void aVerifiedUidRemainsSeparateFromLegacyAliasesAndDeferredOwnership() {
        try (final var db = database()) {
            db.execSQL("INSERT INTO messages VALUES ('room','legacy-value','room-sid','client',0,"
                    + "'verified','room/nick','occupant',0,'typed-uid',NULL)");
            db.execSQL("INSERT INTO messages VALUES ('room',NULL,'resolved-sid','client',0,"
                    + "'deferred','room/nick','occupant',0,NULL,'deferred-uid')");
            assertEquals("verified", candidate(db, "typed-uid", ""));
            assertEquals("verified", candidate(db, "new-uid", "room-sid"));
            assertNull(candidate(db, "legacy-value", ""));
            assertNull(candidate(db, "deferred-uid", ""));
            assertTrue(conflict(db, "room", "typed-uid", "", true));
            assertFalse(conflict(db, "room", "legacy-value", "", true));
        }
    }

    @Test public void upgradeLeavesLegacyIdsUntypedAndEnforcesUidOnlyWithinTheRoom() {
        try (final var db = SQLiteDatabase.create(null)) {
            db.execSQL("CREATE TABLE messages (conversationUuid TEXT, serverMsgId TEXT, uuid TEXT)");
            db.execSQL("INSERT INTO messages VALUES ('room','legacy','old')");
            for (final String statement : DatabaseBackendImpl.mucMamArchiveMigrationStatements()) db.execSQL(statement);
            try (final var row = db.rawQuery("SELECT serverMsgId,mucMamArchiveUid FROM messages WHERE uuid='old'", null)) {
                assertTrue(row.moveToFirst());
                assertEquals("legacy", row.getString(0));
                assertTrue(row.isNull(1));
            }
            db.execSQL("INSERT INTO messages VALUES ('room','uid','first','uid')");
            assertThrows(android.database.sqlite.SQLiteConstraintException.class,
                    () -> db.execSQL("INSERT INTO messages VALUES ('room','uid','second','uid')"));
            db.execSQL("INSERT INTO messages VALUES ('other-room','uid','third','uid')");
        }
    }

    private static String candidate(SQLiteDatabase db, String uid, String sid) {
        try (final var cursor = db.rawQuery("SELECT uuid FROM messages WHERE "
                + DatabaseBackendImpl.historicalMamCandidatesSelection(), new String[]{"room", uid, sid})) {
            return cursor.moveToFirst() ? cursor.getString(0) : null;
        }
    }

    private static boolean conflict(SQLiteDatabase db, String room, String uid, String sid, boolean independent) {
        try (final var cursor = db.rawQuery(DatabaseBackendImpl.distinctHistoricalConflictSql(),
                new String[]{room, "client", "", "room/nick", "occupant", sid, uid, independent ? "1" : "0"})) {
            return cursor.moveToFirst();
        }
    }
}
