package eu.siacs.conversations.persistance;

import static org.junit.Assert.*;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

@RunWith(RobolectricTestRunner.class)
public class SecureEditSchemaTest {
    @Test public void v64OriginsAndPendingPublicationStayUnknown() {
        try (SQLiteDatabase db = SQLiteDatabase.create(null)) {
            db.execSQL("PRAGMA foreign_keys=ON");
            db.execSQL("CREATE TABLE conversations(uuid TEXT PRIMARY KEY)");
            db.execSQL("CREATE TABLE messages(uuid TEXT PRIMARY KEY, edited TEXT)");
            db.execSQL("CREATE TABLE secure_message_payload_reference(account_uuid TEXT,"
                    + "message_uuid TEXT REFERENCES messages(uuid) ON DELETE CASCADE, content_id TEXT,"
                    + "PRIMARY KEY(account_uuid,message_uuid))");
            db.execSQL("CREATE TABLE secure_message_payload_publication(publication_id TEXT,phase TEXT)");
            db.execSQL("INSERT INTO conversations VALUES('room')");
            db.execSQL("INSERT INTO messages VALUES('m','[]')");
            db.execSQL("INSERT INTO secure_message_payload_reference VALUES('a','m','current')");
            db.execSQL("INSERT INTO secure_message_payload_publication VALUES('p','STORE_COMMITTED')");
            for (String sql : SecureEditSchema.migrationStatements()) db.execSQL(sql);

            try (Cursor c = db.rawQuery("SELECT edit_basis, edit_intent, phase, edited"
                    + " FROM secure_message_payload_reference,secure_message_payload_publication,messages", null)) {
                assertTrue(c.moveToFirst());
                assertTrue(c.isNull(0));
                assertTrue(c.isNull(1));
                assertEquals("STORE_COMMITTED", c.getString(2));
                assertEquals("[]", c.getString(3));
            }
            assertReceiptCount(db, 0);
            db.execSQL("INSERT INTO secure_message_edit_receipt(account_uuid,conversation_uuid,message_uuid,"
                    + "previous_content_id,content_id,target_id,counterpart,author_kind,author_id,archive_id)"
                    + " VALUES('a','room','m','old','current','original','room/nick','jid','peer','event')");
            assertReceiptCount(db, 1);
            db.execSQL("DELETE FROM messages WHERE uuid='m'");
            assertReceiptCount(db, 0);
        }
    }

    private static void assertReceiptCount(SQLiteDatabase db, int expected) {
        try (Cursor c = db.rawQuery("SELECT COUNT(*) FROM secure_message_edit_receipt", null)) {
            assertTrue(c.moveToFirst());
            assertEquals(expected, c.getInt(0));
        }
    }
}
