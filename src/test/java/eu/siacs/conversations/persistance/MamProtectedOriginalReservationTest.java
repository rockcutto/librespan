package eu.siacs.conversations.persistance;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.database.sqlite.SQLiteDatabase;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.SQLiteMode;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
public class MamProtectedOriginalReservationTest {
    @Test public void exactReplayCanResumeBothInitialFailureModesWithoutWritingBody() {
        for (String mode : new String[] {"pending", "unavailable"}) {
            try (var db = schema()) {
                db.execSQL("UPDATE secure_message_payload_mode SET mode=?", new Object[] {mode});
                assertEquals(1, reserve(db, "archive", "remote"));
                try (var result = db.rawQuery("SELECT body FROM messages WHERE uuid='target'", null)) {
                    assertTrue(result.moveToFirst());
                    assertEquals("", result.getString(0));
                }
            }
        }
    }

    @Test public void noReservationIfAnyPublicationEditRetirementOrIdentityConflictExists() {
        for (String mutation : new String[] {
                "UPDATE conversations SET accountUuid='other'",
                "UPDATE messages SET status=2", "UPDATE messages SET deleted=1",
                "UPDATE messages SET retracted=1", "UPDATE messages SET moderated=1",
                "UPDATE messages SET axolotl_fingerprint='different-key'",
                "UPDATE messages SET edited='[{}]'",
                "UPDATE secure_message_payload_mode SET mode='protected'",
                "INSERT INTO secure_message_payload_reference VALUES('account','target')",
                "INSERT INTO secure_message_payload_publication VALUES('account','target')",
                "INSERT INTO secure_message_payload_retirement VALUES('account','target')"}) {
            try (var db = schema()) {
                db.execSQL(mutation);
                assertEquals(mutation, 0, reserve(db, "archive", "remote"));
            }
        }
        try (var db = schema()) {
            assertEquals(0, reserve(db, "other-archive", "remote"));
            assertEquals(0, reserve(db, "archive", "other-remote"));
            assertEquals(1, reserve(db, "archive", "remote"));
        }
    }

    @Test public void absentClientIdRequiresAnExactUniqueArchiveIdentity() {
        for (String absent : new String[] {"NULL", "''"}) {
            try (var db = schema()) {
                db.execSQL("UPDATE messages SET remoteMsgId=" + absent);
                assertEquals(1, reserve(db, "archive", "remote"));
                assertEquals(0, reserve(db, "wrong-archive", ""));
                assertEquals(1, reserve(db, "archive", ""));
                db.execSQL("INSERT INTO messages SELECT 'collision',conversationUuid,serverMsgId,"
                        + "remoteMsgId,counterpart,encryption,axolotl_fingerprint,status,type,"
                        + "carbon,body,edited,deleted,retracted,moderated,roomStanzaId FROM messages WHERE uuid='target'");
                assertEquals(0, reserve(db, "archive", ""));
            }
        }
        try (var db = schema()) {
            assertEquals(1, reserve(db, "archive", ""));
        }
    }

    private static SQLiteDatabase schema() {
        final SQLiteDatabase db = SQLiteDatabase.create(null);
        db.execSQL("CREATE TABLE conversations(uuid TEXT, accountUuid TEXT, mode INTEGER)");
        db.execSQL("INSERT INTO conversations VALUES('room','account',1)");
        db.execSQL("CREATE TABLE messages(uuid TEXT, conversationUuid TEXT, serverMsgId TEXT, remoteMsgId TEXT,"
                + "counterpart TEXT, encryption INTEGER, axolotl_fingerprint TEXT, status INTEGER, type INTEGER,"
                + "carbon INTEGER, body TEXT, edited TEXT, deleted INTEGER, retracted INTEGER, moderated INTEGER,"
                + " roomStanzaId TEXT)");
        db.execSQL("INSERT INTO messages VALUES('target','room','archive','remote','room@example/nick',"
                + "0,NULL,0,0,0,'','[]',0,0,0,NULL)");
        db.execSQL("CREATE TABLE secure_message_payload_mode(account_uuid TEXT, message_uuid TEXT, mode TEXT, updated_at INTEGER)");
        db.execSQL("INSERT INTO secure_message_payload_mode VALUES('account','target','unavailable',0)");
        for (String suffix : new String[] {"reference", "publication", "retirement"}) {
            db.execSQL("CREATE TABLE secure_message_payload_" + suffix + "(account_uuid TEXT, message_uuid TEXT)");
        }
        return db;
    }

    @Test public void trustedRoomIdBridgesDistinctLiveAndArchiveIdsButCannotCrossASavedArchiveId() {
        try (var db = schema()) {
            db.execSQL("UPDATE messages SET serverMsgId='room-id', roomStanzaId='room-id'");
            var args = args("archive", "rewritten-remote", "room-id");
            assertEquals(1, reserve(db, args));
            db.execSQL("UPDATE messages SET serverMsgId='another-known-archive'");
            assertEquals(0, reserve(db, args));
            assertEquals("SCS_ROW_ARCHIVE_ID", failure(db, args));
        }
        try (var db = schema()) {
            var args = args("archive", "rewritten-remote", "");
            assertEquals(0, reserve(db, args));
            assertEquals("SCS_ROW_REMOTE_ID", failure(db, args));
            db.execSQL("UPDATE messages SET moderated=1");
            assertEquals("SCS_ROW_RETIRED", failure(db, args("archive", "remote", "")));
        }
    }

    private static String failure(SQLiteDatabase db, String[] args) {
        try (var row = db.rawQuery(DatabaseBackendImpl.mamOriginalReservationFailureQuery(), args)) {
            assertTrue(row.moveToFirst());
            return row.getString(0);
        }
    }

    private static String[] args(String archive, String remote, String room) {
        return new String[] {"account", "target", "room", archive, remote, "room@example/nick", "0", "", room};
    }

    private static int reserve(SQLiteDatabase db, String archive, String remote) {
        return reserve(db, args(archive, remote, ""));
    }

    private static int reserve(SQLiteDatabase db, String[] args) {
        try (final var statement = db.compileStatement(DatabaseBackendImpl.mamProtectedOriginalReservationSql())) {
            for (int index = 0; index < args.length; ++index) statement.bindString(index + 1, args[index]);
            statement.bindLong(10, 123);
            return statement.executeUpdateDelete();
        }
    }
}
