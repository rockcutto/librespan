package eu.siacs.conversations.persistance;

import eu.siacs.conversations.entities.Message;

import static org.junit.Assert.*;

import android.content.Context;
import android.content.ContextWrapper;
import android.database.Cursor;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.core.app.ApplicationProvider;
import eu.siacs.conversations.entities.Conversation;
import eu.siacs.conversations.storage.secure.SecureMessagePayloadReference;
import java.io.File;
import java.util.UUID;
import net.zetetic.database.sqlcipher.SQLiteDatabase;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/** Exercises only the DB half. The fixture supplies an already-verified candidate. */
@RunWith(AndroidJUnit4.class)
public class SecureEditAcceptanceTest {
    private final FirstArchivedEdit edit = new FirstArchivedEdit(
            "room", "origin", "r@example/nick", "peer@example", "wire", "archive");
    private final SecureMessagePayloadReference candidate =
            new SecureMessagePayloadReference("a", "m", "new", "secure-message-payload");
    private DatabaseBackendImpl backend;
    private SQLiteDatabase db;
    private Context isolated;
    private File file;

    @Before public void setUp() {
        System.loadLibrary("sqlcipher");
        // Use the target app's private directory with a unique isolated database name.
        Context testApk = ApplicationProvider.getApplicationContext();
        file = testApk.getDatabasePath("edit-" + UUID.randomUUID());
        isolated = new ContextWrapper(testApk) {
            @Override public File getDatabasePath(String name) { return file; }
            @Override public Context getApplicationContext() { return this; }
        };
        open();
        db.execSQL("INSERT INTO accounts(uuid,username,server,keys) VALUES('a','a','example.org','{}')");
        db.execSQL("INSERT INTO conversations(uuid,accountUuid,mode) VALUES('room','a',?)",
                new Object[] {Conversation.MODE_MULTI});
        db.execSQL("INSERT INTO messages(uuid,conversationUuid,status,type,body,encryption,remoteMsgId,"
                + "counterpart,trueCounterpart,edited,read,reactions) VALUES"
                + "('m','room',0,0,'',0,'origin','r@example/nick','peer@example','[]',1,'[]')");
        db.execSQL("INSERT INTO secure_message_payload_mode(account_uuid,message_uuid,mode,updated_at)"
                + " VALUES('a','m','protected',1)");
        db.execSQL("INSERT INTO secure_message_payload_reference(account_uuid,message_uuid,content_id,"
                + "created_at,updated_at,edit_basis) VALUES('a','m','old',1,1,'original')");
        db.execSQL("INSERT INTO secure_message_payload_publication(publication_id,account_uuid,message_uuid,"
                + "content_id,previous_content_id,namespace,phase,created_at,updated_at,edit_intent)"
                + " VALUES('p','a','m','new','old','secure-message-payload','STORE_COMMITTED',1,1,?)",
                new Object[] {edit.encode()});
    }

    private void open() {
        backend = new DatabaseBackendImpl(isolated, "isolated-edit-test", true);
        db = backend.getWritableDatabase();
        assertEquals(file.getAbsolutePath(), db.getPath());
    }

    @After public void close() {
        if (backend != null) backend.close();
        if (file != null) android.database.sqlite.SQLiteDatabase.deleteDatabase(file);
    }

    private boolean accept() {
        return SecureEditAcceptance.accept(db, "p", candidate);
    }

    private String scalar(String sql) {
        try (Cursor c = db.rawQuery(sql, null)) {
            assertTrue(c.moveToFirst());
            return c.getString(0);
        }
    }

    private void assertOld() {
        assertEquals("old", scalar("SELECT content_id FROM secure_message_payload_reference"));
        assertEquals("[]", scalar("SELECT edited FROM messages"));
        assertEquals("0", scalar("SELECT COUNT(*) FROM secure_message_edit_receipt"));
        assertEquals("STORE_COMMITTED", scalar("SELECT phase FROM secure_message_payload_publication"));
    }

    @Test public void acceptsOnceAndRecognizesExactLinkedResultAcrossReopen() throws Exception {
        assertTrue(accept());
        backend.close();
        open();
        assertEquals("new", scalar("SELECT content_id FROM secure_message_payload_reference"));
        assertEquals("edit", scalar("SELECT edit_basis FROM secure_message_payload_reference"));
        assertEquals(edit.editedColumn(), scalar("SELECT edited FROM messages"));
        assertEquals("MESSAGE_LINKED", scalar("SELECT phase FROM secure_message_payload_publication"));
        assertEquals("1", scalar("SELECT COUNT(*) FROM secure_message_edit_receipt"));
        db.execSQL("UPDATE messages SET read=0,reactions='updated' WHERE uuid='m'");
        assertTrue(accept());
        assertEquals("0", scalar("SELECT read FROM messages"));
        assertEquals("updated", scalar("SELECT reactions FROM messages"));
        db.execSQL("UPDATE secure_message_edit_receipt SET author_id='other'");
        assertFalse(accept());
    }

    @Test public void helperUpgrades64WithoutClassifyingExistingRows() throws Exception {
        upgradeLargeHistory(64);
    }

    @Test public void helperUpgrades65WithoutClassifyingExistingRows() throws Exception {
        upgradeLargeHistory(65);
    }

    private void upgradeLargeHistory(int previousVersion) throws Exception {
        final int currentVersion = db.getVersion();
        final String checkpoint = new org.json.JSONObject()
                .put("muc_recovery_anchor", new org.json.JSONObject()
                        .put("account", "a").put("room", "r@example").put("time", 1).put("id", "anchor")
                        .put("progress", new org.json.JSONObject().put("after", "checkpoint").put("floor", 0)
                                .put("namespace", "urn:xmpp:mam:2").put("pages", 5)).toString())
                .toString();
        db.execSQL("UPDATE conversations SET attributes=? WHERE uuid='room'", new Object[]{checkpoint});
        db.execSQL("WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM seq WHERE n<100000)"
                + " INSERT INTO messages(uuid,conversationUuid,status,type,body,encryption,remoteMsgId,"
                + "serverMsgId,counterpart,edited,read,reactions)"
                + " SELECT 'legacy-'||n,'room',0,0,'legacy body',0,'client','legacy-server',"
                + "'r@example/nick','[]',1,'[]' FROM seq");

        if (previousVersion < 65) {
            db.execSQL("DROP TABLE secure_message_edit_receipt");
            db.execSQL("ALTER TABLE secure_message_payload_reference DROP COLUMN edit_basis");
            db.execSQL("ALTER TABLE secure_message_payload_publication DROP COLUMN edit_intent");
        }
        // Schema v70 added the correction-payload trigger plus its obligations table. Drop both
        // before removing the columns they depend on: otherwise DROP COLUMN mucDeferredArchivePeer
        // fails on the trigger body, and the v70 migration would re-create the obligations table.
        db.execSQL("DROP TRIGGER IF EXISTS hide_mam_correction_payload");
        db.execSQL("DROP TABLE IF EXISTS mam_correction_obligations");
        db.execSQL("DROP INDEX muc_deferred_archive_uid");
        db.execSQL("ALTER TABLE messages DROP COLUMN mucDeferredArchiveUid");
        db.execSQL("ALTER TABLE messages DROP COLUMN mucDeferredArchivePeer");
        db.execSQL("DROP INDEX muc_own_reflection_sm_slot");
        db.execSQL("ALTER TABLE messages DROP COLUMN mucOwnReflectionSmSlot");
        db.execSQL("DROP INDEX muc_observed_room_id");
        db.execSQL("ALTER TABLE messages DROP COLUMN mucIdentityUnresolved");
        db.execSQL("ALTER TABLE messages DROP COLUMN mucObservedRoomId");
        db.execSQL("DROP INDEX IF EXISTS muc_mam_archive_uid");
        db.execSQL("ALTER TABLE messages DROP COLUMN mucMamArchiveUid");
        db.setVersion(previousVersion);

        // Roll back the migration at the same transaction boundary used by SQLiteOpenHelper.
        db.beginTransaction();
        try {
            backend.onUpgrade(db, previousVersion, currentVersion);
            assertEquals("1", scalar("SELECT COUNT(*) FROM pragma_table_info('messages')"
                    + " WHERE name='mucOwnReflectionSmSlot'"));
        } finally {
            db.endTransaction();
        }
        assertEquals(previousVersion, db.getVersion());
        assertEquals("0", scalar("SELECT COUNT(*) FROM pragma_table_info('messages')"
                + " WHERE name='mucOwnReflectionSmSlot'"));

        backend.close();
        final long started = android.os.SystemClock.elapsedRealtime();
        open();
        android.util.Log.i("LibreSpanMigrationTest", "renew history from schema " + previousVersion
                + " with 100001 rows, elapsed_ms=" + (android.os.SystemClock.elapsedRealtime() - started));
        assertEquals(currentVersion, db.getVersion());
        assertEquals("100001", scalar("SELECT COUNT(*) FROM messages"));
        assertEquals("100000", scalar("SELECT COUNT(*) FROM messages WHERE serverMsgId='legacy-server'"
                + " AND body='legacy body' AND mucIdentityUnresolved=0 AND mucObservedRoomId IS NULL"
                + " AND mucOwnReflectionSmSlot IS NULL AND mucDeferredArchiveUid IS NULL AND mucDeferredArchivePeer IS NULL"));
        assertEquals(checkpoint, scalar("SELECT attributes FROM conversations WHERE uuid='room'"));
        assertEquals("[]", scalar("SELECT edited FROM messages WHERE uuid='m'"));
        assertEquals("0", scalar("SELECT COUNT(*) FROM secure_message_edit_receipt"));
        assertEquals(previousVersion >= 65, backend.getSecureMessagePayloadPublications().get(0).getHasEditIntent());
        assertEquals("old", scalar("SELECT content_id FROM secure_message_payload_reference WHERE message_uuid='m'"));
        assertEquals("protected", scalar("SELECT mode FROM secure_message_payload_mode WHERE message_uuid='m'"));
        assertEquals("STORE_COMMITTED", scalar("SELECT phase FROM secure_message_payload_publication WHERE message_uuid='m'"));
        assertEquals(previousVersion < 65 ? null : "original",
                scalar("SELECT edit_basis FROM secure_message_payload_reference WHERE message_uuid='m'"));
        assertEquals(previousVersion < 65 ? null : edit.encode(),
                scalar("SELECT edit_intent FROM secure_message_payload_publication WHERE message_uuid='m'"));
        assertEquals("3", scalar("SELECT COUNT(*) FROM sqlite_master WHERE type='index'"
                + " AND name IN ('muc_own_reflection_sm_slot','muc_observed_room_id','muc_deferred_archive_uid')"));
        db.execSQL("UPDATE messages SET mucOwnReflectionSmSlot='slot' WHERE uuid='legacy-1'");
        try {
            db.execSQL("UPDATE messages SET mucOwnReflectionSmSlot='slot' WHERE uuid='legacy-2'");
            fail("Two rows in the same room must not own one slot");
        } catch (android.database.sqlite.SQLiteConstraintException expected) {
            assertEquals("1", scalar("SELECT COUNT(*) FROM messages WHERE mucOwnReflectionSmSlot='slot'"));
        }
        backend.close();
        open();
        assertEquals(currentVersion, db.getVersion());
        assertEquals("100001", scalar("SELECT COUNT(*) FROM messages"));
        assertEquals(checkpoint, scalar("SELECT attributes FROM conversations WHERE uuid='room'"));
    }

    @Test public void typedIntentRemainsVisibleToReadAndRepairExclusion() {
        assertTrue(backend.getSecureMessagePayloadPublications().get(0).getHasEditIntent());
    }

    @Test public void historicalEmptyEditedDoesNotEstablishOriginal() {
        db.execSQL("UPDATE secure_message_payload_reference SET edit_basis=NULL");
        assertFalse(accept());
        assertOld();
    }

    @Test public void rollbackIncludesReferenceMetadataReceiptAndPhase() {
        db.execSQL("CREATE TRIGGER stop_phase BEFORE UPDATE OF phase ON secure_message_payload_publication"
                + " BEGIN SELECT RAISE(ABORT,'injected test failure'); END");
        assertThrows(RuntimeException.class, this::accept);
        backend.close();
        open();
        assertOld();
    }

    @Test public void mismatchedOwnerUnknownIntentOrAnotherPendingWriterCannotPublish() {
        assertFalse(SecureEditAcceptance.accept(db, "p",
                new SecureMessagePayloadReference("b", "m", "new", candidate.getNamespace())));
        db.execSQL("UPDATE secure_message_payload_publication SET edit_intent='{}'");
        assertFalse(accept());
        assertOld();
        db.execSQL("UPDATE secure_message_payload_publication SET edit_intent=?", new Object[] {edit.encode()});
        db.execSQL("INSERT INTO secure_message_payload_publication(publication_id,account_uuid,message_uuid,"
                + "content_id,previous_content_id,namespace,phase,created_at,updated_at) VALUES"
                + "('q','a','m','another','old','secure-message-payload','PREPARED',2,2)");
        assertFalse(accept());
        assertEquals("old", scalar("SELECT content_id FROM secure_message_payload_reference"));
    }

    @Test public void zeroRowMessageUpdateRollsBackReference() {
        db.execSQL("UPDATE messages SET edited='[{}]'");
        assertFalse(accept());
        assertEquals("old", scalar("SELECT content_id FROM secure_message_payload_reference"));
        assertEquals("[{}]", scalar("SELECT edited FROM messages"));
        assertEquals("0", scalar("SELECT COUNT(*) FROM secure_message_edit_receipt"));
    }

    @Test public void staleFullRowCannotUndoReceiptOrIndependentActions() throws Exception {
        eu.siacs.conversations.entities.Message stale =
                backend.getMessageWithRemoteMsgId(roomEntity(), "origin");
        assertNotNull(stale);
        assertTrue(accept());
        assertTrue(SecureEditAcceptance.updateRead(db, "a", "room", "m", false));
        assertFalse(SecureEditAcceptance.updateRead(db, "wrong", "room", "m", true));
        var reaction = new eu.siacs.conversations.entities.Reaction(
                "+1", true, eu.siacs.conversations.xmpp.Jid.of("r@example/nick"), null, null);
        assertTrue(SecureEditAcceptance.updateReactions(db, "a", "room", "m", java.util.List.of(reaction)));
        assertFalse(backend.updateMessage(stale, false));
        assertFalse(backend.updateMessage(stale, "m"));
        assertEquals(edit.editedColumn(), scalar("SELECT edited FROM messages"));
        assertEquals("0", scalar("SELECT read FROM messages"));
        assertTrue(scalar("SELECT reactions FROM messages").contains("+1"));
        assertTrue(accept());
    }

    @Test public void independentDeliveryStatusUsesExpectedStateAndKeepsReadAndReactions() {
        db.execSQL("UPDATE messages SET status=2 WHERE uuid='m'");
        assertFalse(SecureEditAcceptance.updateSentStatus(db, "a", "room", "m", 1, 7));
        assertTrue(SecureEditAcceptance.updateSentStatus(db, "a", "room", "m", 2, 7));
        assertEquals("7", scalar("SELECT status FROM messages"));
        assertEquals("1", scalar("SELECT read FROM messages"));
        assertEquals("[]", scalar("SELECT reactions FROM messages"));
    }

    @Test public void releaseBackendPreservesOrdinaryUpdateAndRefusesTypedAcceptance() {
        db.execSQL("UPDATE secure_message_payload_reference SET edit_basis=NULL");
        db.execSQL("DELETE FROM secure_message_payload_publication");
        backend.close();
        backend = new DatabaseBackendImpl(isolated, "isolated-edit-test");
        db = backend.getWritableDatabase();
        var row = backend.getMessageWithRemoteMsgId(roomEntity(), "origin");
        row.setTime(123L);
        assertTrue(backend.updateMessage(row, false));
        assertEquals("123", scalar("SELECT timeSent FROM messages"));
        assertFalse(backend.acceptCommittedEdit("p", candidate));
        assertEquals("old", scalar("SELECT content_id FROM secure_message_payload_reference"));
    }

    private Conversation roomEntity() {
        eu.siacs.conversations.entities.Account account;
        try (Cursor c = db.rawQuery("SELECT * FROM accounts WHERE uuid='a'", null)) {
            assertTrue(c.moveToFirst());
            account = eu.siacs.conversations.entities.Account.fromCursor(c);
        }
        var room = new Conversation("room", "test", null, "a",
                eu.siacs.conversations.xmpp.Jid.of("r@example"), 1L, 0, Conversation.MODE_MULTI, "{}", null);
        room.setAccount(account);
        return room;
    }

    @Test public void typedStoreCommitUsesTheAtomicDatabaseBoundary() {
        SecureEditStoreFixture.run(isolated, backend, db, edit, false);
    }

    @Test public void committedStoreObjectSurvivesImplicitRecoveryAndCanFinishExplicitly() {
        SecureEditStoreFixture.run(isolated, backend, db, edit, true);
    }

    @Test public void localOriginalEditEchoAndRestartUseOnePredecessorAndOneWireIdentity() {
        LocalRevisionFixture.exercise(isolated, roomEntity(), backend, db, () -> {
            backend.close();
            open();
            return backend;
        });
    }

    @Test public void localAcceptanceRechecksCapturedPredecessorAtTheLastTransaction() {
        db.execSQL("DELETE FROM secure_message_payload_publication");
        db.execSQL("UPDATE conversations SET contactJid='r@example' WHERE uuid='room'");
        db.execSQL("UPDATE messages SET status=" + Message.STATUS_SEND_RECEIVED
                + ", carbon=0, counterpart='r@example', remoteMsgId=NULL, roomStanzaId='original-room-id',"
                + " deleted=0 WHERE uuid='m'");
        String basis = "UPDATE secure_message_payload_reference SET edit_basis=";
        db.execSQL(basis + "NULL");
        var p = new eu.siacs.conversations.storage.secure.SecureMessagePayloadPublicationRecord(
                "wire", "a", "m", "new", candidate.getNamespace(),
                eu.siacs.conversations.storage.secure.SecureMessagePayloadPublicationPhase.PREPARED,
                1, 1, "old", true);
        assertFalse(backend.prepareLocalRevision(p, "room", "r@example", "a@example.org", null));
        db.execSQL(basis + "?", new Object[] {"local-text-v1:" + new org.json.JSONArray()
                .put("room").put("r@example").put("a@example.org").put(true)});
        assertTrue(backend.prepareLocalRevision(p, "room", "r@example", "a@example.org", null));
        db.execSQL("UPDATE secure_message_payload_reference SET content_id='winner'");
        assertFalse(backend.acceptCommittedEdit("wire", candidate));
        assertEquals("winner", scalar("SELECT content_id FROM secure_message_payload_reference"));
        assertEquals("[]", scalar("SELECT edited FROM messages"));
        assertEquals("0", scalar("SELECT COUNT(*) FROM secure_message_edit_receipt"));
    }

    @Test public void revocationAfterSqlMutationsRollsBackBeforeAdmission() {
        var checks = new java.util.concurrent.atomic.AtomicInteger();
        assertFalse(backend.acceptCommittedEdit("p", candidate, () -> checks.getAndIncrement() == 0));
        assertEquals(2, checks.get());
        assertOld();
    }

    @Test public void deletionFencePreventsPreparedCandidateFromLinking() {
        backend.cancelUnlinkedEditPublication("a", "m");
        assertFalse(backend.acceptCommittedEdit("p", candidate));
        assertEquals("FAILED", scalar("SELECT phase FROM secure_message_payload_publication"));
        assertEquals("old", scalar("SELECT content_id FROM secure_message_payload_reference"));
        assertEquals("0", scalar("SELECT COUNT(*) FROM secure_message_edit_receipt"));
    }

    @Test public void onlyAnExactUnmanagedProtectedRowAllowsHistoricWriter() {
        db.execSQL("UPDATE messages SET status=2, carbon=0 WHERE uuid='m'");
        db.execSQL("UPDATE secure_message_payload_reference SET edit_basis=NULL");
        assertTrue(backend.isManagedEditTarget("a", "room", "m")); // typed reservation is still present
        assertFalse(backend.allowsHistoricEdit("a", "room", "m"));
        db.execSQL("DELETE FROM secure_message_payload_publication");
        assertFalse(backend.isManagedEditTarget("a", "room", "m"));
        assertTrue(backend.allowsHistoricEdit("a", "room", "m"));
        assertFalse(backend.allowsHistoricEdit("a", "other", "m"));
        assertFalse(backend.allowsHistoricEdit("other", "room", "m"));
        db.execSQL("DELETE FROM secure_message_payload_reference");
        assertFalse(backend.allowsHistoricEdit("a", "room", "m"));
    }

    @Test public void deletionOfAccountCascadesThroughTheRealSchema() {
        assertTrue(accept());
        db.execSQL("DELETE FROM accounts WHERE uuid='a'");
        assertEquals("0", scalar("SELECT COUNT(*) FROM secure_message_edit_receipt"));
    }
}
