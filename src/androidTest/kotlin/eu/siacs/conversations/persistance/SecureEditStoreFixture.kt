package eu.siacs.conversations.persistance

import android.content.Context
import eu.siacs.conversations.storage.secure.DatabaseSecureMessagePayloadCoordinator
import eu.siacs.conversations.storage.secure.RuntimeSecureContentStore
import eu.siacs.conversations.storage.secure.SecureContentAccountRegistry
import eu.siacs.conversations.storage.secure.SecureContentMetadata
import eu.siacs.conversations.storage.secure.SecureMessagePayloadContext
import eu.siacs.conversations.storage.secure.SecureMessagePayloadReference
import eu.siacs.conversations.storage.secure.SecureMessagePayloadPublicationPhase
import net.zetetic.database.sqlcipher.SQLiteDatabase
import java.util.UUID
import org.junit.Assert.*

internal object SecureEditStoreFixture {
    @JvmStatic
    fun run(context: Context, backend: DatabaseBackend, db: SQLiteDatabase, edit: FirstArchivedEdit, interrupt: Boolean) {
        val account = "a"
        val message = "m"
        val registry = SecureContentAccountRegistry().also {
            it.replaceRegisteredAccountUuids(listOf(account))
        }
        val store = RuntimeSecureContentStore(context, registry)
        val prev = SecureMessagePayloadReference(account, message, UUID.randomUUID().toString())
        val handle = store.allocate(SecureContentMetadata(
            accountUuid = account, messageUuid = message, contentId = prev.contentId,
            namespace = SecureMessagePayloadContext.NAMESPACE,
        ))
        val originalWriter = store.beginWrite(handle)
        originalWriter.openPlaintextOutputStream().use { it.write("before".toByteArray()) }
        originalWriter.finishAndBeginCommit().commit()
        db.execSQL("DELETE FROM secure_message_payload_publication WHERE publication_id='p'")
        db.execSQL("UPDATE secure_message_payload_reference SET content_id=? WHERE message_uuid='m'",
            arrayOf(prev.contentId))
        val coordinator = DatabaseSecureMessagePayloadCoordinator(store, backend)
        val writer = coordinator.beginFirstArchivedEdit(prev, edit)
        writer.openPlaintextOutputStream().use { it.write("after".toByteArray()) }
        var currentStore = store
        var reader = coordinator
        if (interrupt) {
            db.execSQL("CREATE TRIGGER stop_edit BEFORE INSERT ON secure_message_edit_receipt" +
                " BEGIN SELECT RAISE(ABORT,'test'); END")
            assertThrows(RuntimeException::class.java) { writer.commitAndPublish() }
            db.execSQL("DROP TRIGGER stop_edit")
            assertEquals(prev, backend.findSecureMessagePayloadReference(account, message))
            val pending = backend.secureMessagePayloadPublications.single()
            assertEquals(SecureMessagePayloadPublicationPhase.PREPARED, pending.phase)
            // The unadmitted candidate cannot resume with a new generation after restart.
            currentStore = RuntimeSecureContentStore(context, registry)
            val restarted = DatabaseSecureMessagePayloadCoordinator(currentStore, backend)
            reader = restarted
            restarted.recoverInterruptedPublications()
            assertEquals(pending, backend.secureMessagePayloadPublications.single())
            restarted.recoverInterruptedEditPublications()
            assertTrue(backend.secureMessagePayloadPublications.isEmpty())
            assertEquals(prev, backend.findSecureMessagePayloadReference(account, message))
            assertNull(currentStore.find(account, pending.contentId))
            val retry = restarted.beginFirstArchivedEdit(prev, edit)
            retry.openPlaintextOutputStream().use { it.write("after".toByteArray()) }
            retry.commitAndPublish()
        } else {
            writer.commitAndPublish()
        }
        assertTrue(backend.secureMessagePayloadPublications.isEmpty())
        assertNull(currentStore.find(account, prev.contentId))
        val current = requireNotNull(backend.findSecureMessagePayloadReference(account, message))
        try {
            reader.open(current).use { session ->
                val body = session.openPlaintextInputStream().use { it.readBytes() }
                session.verifyTerminal()
                assertEquals("after", body.toString(Charsets.UTF_8))
            }
            db.rawQuery("SELECT archive_id,content_id FROM secure_message_edit_receipt", null).use {
                assertTrue(it.moveToFirst())
                assertEquals(edit.archiveId(), it.getString(0))
                assertEquals(current.contentId, it.getString(1))
                assertFalse(it.moveToNext())
            }
        } finally {
            currentStore.delete(account, current.contentId)
        }
    }
}
