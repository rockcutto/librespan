package eu.siacs.conversations.persistance

import android.content.Context
import eu.siacs.conversations.entities.Conversation
import eu.siacs.conversations.entities.Message
import eu.siacs.conversations.entities.ServiceDiscoveryResult
import eu.siacs.conversations.services.MamPersistenceBarrier
import eu.siacs.conversations.storage.secure.*
import eu.siacs.conversations.xml.Namespace
import eu.siacs.conversations.xmpp.Jid
import im.conversations.android.xmpp.model.correction.Replace
import im.conversations.android.xmpp.model.occupant.OccupantId
import im.conversations.android.xmpp.model.stanza.Iq
import im.conversations.android.xmpp.model.stanza.Message as Packet
import im.conversations.android.xmpp.model.unique.OriginId
import im.conversations.android.xmpp.model.unique.StanzaId
import net.zetetic.database.sqlcipher.SQLiteDatabase
import org.junit.Assert.*

internal object LocalRevisionFixture {
    @JvmStatic
    fun exercise(context: Context, room: Conversation, initial: DatabaseBackend, db: SQLiteDatabase,
                 reopen: java.util.function.Supplier<DatabaseBackend>) {
        db.execSQL("UPDATE conversations SET contactJid='r@example/nick' WHERE uuid='room'")
        val registry = SecureContentAccountRegistry().also { it.replaceRegisteredAccountUuids(listOf("a")) }
        val first = DatabaseSecureMessagePayloadCoordinator(RuntimeSecureContentStore(context, registry), initial)
        val abandoned = first.beginOwnOriginal(room)
        val abandonedId = abandoned.context.messageUuid
        first.recoverInterruptedEditPublications()
        assertTrue(initial.secureMessagePayloadPublications.any { it.messageUuid == abandonedId })
        abandoned.abort()
        first.recoverInterruptedEditPublications()
        assertFalse(initial.secureMessagePayloadPublications.any { it.messageUuid == abandonedId })
        assertEquals(SecureMessagePayloadMode.UNAVAILABLE, initial.getSecureMessagePayloadMode("a", abandonedId))

        val deletedWriter = first.beginOwnOriginal(room)
        val deletedId = deletedWriter.context.messageUuid
        deletedWriter.openPlaintextOutputStream().use { it.write("delete me".toByteArray()) }
        val deletedAttempt = initial.secureMessagePayloadPublications.single { it.messageUuid == deletedId }
        first.retire("a", deletedId)
        db.execSQL("DELETE FROM messages WHERE uuid=?", arrayOf(deletedId))
        first.recoverInterruptedEditPublications()
        assertTrue(initial.secureMessagePayloadPublications.any { it.publicationId == deletedAttempt.publicationId })
        assertThrows(IllegalStateException::class.java) { deletedWriter.commitAndPublish() }
        first.recoverInterruptedEditPublications()
        assertFalse(initial.hasMessageForAccount("a", deletedId))
        assertFalse(initial.secureMessagePayloadPublications.any { it.publicationId == deletedAttempt.publicationId })

        val newMessage = Message(room, "original", Message.ENCRYPTION_NONE)
        val m = newMessage.uuid
        val original = first.publishOwnOriginal(newMessage)
        assertEquals(m, original.messageUuid)
        assertEquals(m, newMessage.wireUuid)
        assertFalse(initial.linkSecureMessagePayloadReference(SecureMessagePayloadReference("a", m, "alien")))
        assertTrue(initial.updateManagedOriginalDelivery("a", "room", m, Message.STATUS_SEND, null, null))
        assertTrue(initial.isManagedEditTarget("a", "room", m))
        assertFalse(initial.allowsHistoricEdit("a", "room", m))
        assertFalse(initial.isManagedEditTarget("foreign", "room", m))
        assertEquals(SecureMessagePayloadMode.PROTECTED, initial.getSecureMessagePayloadMode("a", m))
        val row = db.rawQuery("SELECT * FROM messages WHERE uuid=?", arrayOf(m)).use {
            assertTrue(it.moveToFirst())
            Message.fromCursor(it, room)
        }
        row.secureMessagePayloadMode = SecureMessagePayloadMode.PROTECTED
        val ordinary = SecureMessageTextRepository(first, initial)
        assertTrue(ordinary.hydrate(row))
        assertNull(row.openOwnEdit())
        val repo = SecureMessageTextRepository(first, initial, 8, true)
        assertTrue(repo.hydrate(row))
        val opened = requireNotNull(row.openOwnEdit())
        assertEquals("original", opened.text())
        assertEquals(original, opened.base().previous())
        assertThrows(java.io.IOException::class.java) { first.beginOwnRevision(opened.base()) }
        assertTrue(initial.updateManagedOriginalDelivery(
            "a", "room", m, Message.STATUS_SEND_RECEIVED, "initial", "room-initial"))
        assertFalse(initial.updateManagedOriginalDelivery("a", "room", m, Message.STATUS_UNSEND, null, null))
        assertFalse(initial.updateManagedOriginalDelivery(
            "a", "room", m, Message.STATUS_SEND_RECEIVED, "conflicting", "conflicting"))
        row.body = "unsaved"
        assertNull(row.openOwnEdit())
        assertTrue(repo.hydrate(row)) // Cache hit must couple the original content ID to its text.
        assertEquals(original, requireNotNull(row.openOwnEdit()).base().previous())
        assertEquals("original", requireNotNull(row.openOwnEdit()).text())
        val privacy = eu.siacs.conversations.security.cryptolock.SecureContentCryptoSessionRuntimeV1
        val revokedWriter = first.beginOwnRevision(opened.base())
        val stream = revokedWriter.openPlaintextOutputStream()
        stream.write("part".toByteArray())
        privacy.invalidatePresentationForPrivacy()
        try {
            assertNull(row.openOwnEdit())
            assertThrows(java.io.IOException::class.java) { stream.write("late".toByteArray()) }
            assertThrows(java.io.IOException::class.java) { revokedWriter.commitAndPublish() }
        } finally {
            privacy.onPublicationPrivacyRestored()
            first.recoverInterruptedEditPublications()
        }
        assertThrows(java.io.IOException::class.java) { first.beginOwnRevision(opened.base()) }
        assertEquals(original, initial.findSecureMessagePayloadReference("a", m))
        assertTrue(repo.hydrate(row))
        val writer = first.beginOwnRevision(requireNotNull(row.openOwnEdit()).base())
        writer.openPlaintextOutputStream().use { it.write("edit one".toByteArray()) }
        db.execSQL("CREATE TRIGGER fail_receipt BEFORE INSERT ON secure_message_edit_receipt" +
            " BEGIN SELECT RAISE(ABORT,'injected'); END")
        assertThrows(RuntimeException::class.java) { writer.commitAndPublish() }
        assertEquals(original, initial.findSecureMessagePayloadReference("a", m))
        val pending = initial.secureMessagePayloadPublications.single { it.messageUuid == m }
        db.execSQL("DROP TRIGGER fail_receipt")
        val e1Intent = db.rawQuery(
            "SELECT edit_intent FROM secure_message_payload_publication WHERE publication_id=?",
            arrayOf(pending.publicationId),
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            cursor.getString(0)
        }

        db.execSQL("UPDATE secure_message_payload_publication SET phase='STORE_COMMITTED' WHERE publication_id=?",
            arrayOf(pending.publicationId))
        val restartedBackend = reopen.get()
        val store = RuntimeSecureContentStore(context, registry)
        val restarted = DatabaseSecureMessagePayloadCoordinator(store, restartedBackend)
        restarted.recoverInterruptedPublications()
        assertEquals(original, restartedBackend.findSecureMessagePayloadReference("a", m))
        restarted.recoverInterruptedEditPublications()
        restarted.recoverInterruptedEditPublications()
        assertTrue(restartedBackend.secureMessagePayloadPublications.isEmpty())
        assertNull(store.find("a", pending.contentId))
        assertEquals(original, restartedBackend.findSecureMessagePayloadReference("a", m))
        val retryRepo = SecureMessageTextRepository(restarted, restartedBackend, 8, true)
        assertTrue(retryRepo.hydrate(row))
        val e1 = restarted.publishOwnRevision(requireNotNull(row.openOwnEdit()).base(), "edit one")
        assertNotEquals(original, e1)
        val wire = restartedBackend.currentLocalWireId(e1, "room", "r@example", "a@example.org")
        assertNotNull(wire)
        assertNotEquals(pending.publicationId, wire)
        assertNull(restartedBackend.currentLocalWireId(original, "room", "r@example", "a@example.org"))
        assertNull(restartedBackend.currentLocalWireId(e1, "other", "r@example", "a@example.org"))
        assertThrows(java.io.IOException::class.java) { restarted.beginOwnRevision(opened.base()) }

        val options = room.mucOptions
        val iq = Iq(Iq.Type.RESULT)
        val query = iq.addChild("query", Namespace.DISCO_INFO)
        for (feature in listOf(Namespace.STANZA_IDS, Namespace.OCCUPANT_ID))
            query.addChild("feature").setAttribute("var", feature)
        options.updateConfiguration(ServiceDiscoveryResult(iq))
        options.setOnline()
        options.self.occupantId = "own-occupant"
        val echo = Packet(Packet.Type.GROUPCHAT)
        echo.to = room.jid.asBareJid()
        echo.from = room.account.jid
        echo.id = m // What an object reconstructed without transient wireUuid would generate.
        echo.addExtension(OriginId(m))
        echo.addExtension(Replace(m))
        echo.setBody("edit one")
        val generation = privacy.presentationGeneration()
        var sends = 0
        assertFalse(restarted.submitOwnTransmission(room, original, echo, generation) { sends++; true })
        assertEquals(0, sends)
        assertTrue(restarted.submitOwnTransmission(room, e1, echo, generation) {
            assertEquals(e1, restartedBackend.findSecureMessagePayloadReference("a", m))
            sends++
            true
        })
        assertEquals(1, sends)
        assertEquals(wire, echo.id)
        assertEquals(wire, echo.getOnlyExtension(OriginId::class.java).id)
        echo.from = options.self.fullJid
        val occupant = echo.addExtension(OccupantId())
        occupant.setAttribute("id", "foreign")
        val sid = echo.addExtension(StanzaId())
        sid.setAttribute("by", room.jid.asBareJid())
        sid.setAttribute("id", "archive-one")
        assertEquals(LocalRevisionReplay.INELIGIBLE, restarted.bindOwnReflection(room.account, room, echo))
        occupant.setAttribute("id", "own-occupant")
        echo.getOnlyExtension(im.conversations.android.xmpp.model.jabber.Body::class.java).setContent("different")
        assertEquals(LocalRevisionReplay.CONFLICT, restarted.bindOwnReflection(room.account, room, echo))
        echo.getOnlyExtension(im.conversations.android.xmpp.model.jabber.Body::class.java).setContent("edit one")
        echo.from = Jid.of("other@example/nick")
        assertEquals(LocalRevisionReplay.INELIGIBLE, restarted.bindOwnReflection(room.account, room, echo))
        echo.from = options.self.fullJid
        assertEquals(LocalRevisionReplay.BOUND, restarted.bindOwnReflection(room.account, room, echo))
        assertTrue(restartedBackend.getPendingLocalEdits("a", "room", "").isEmpty())
        assertEquals(LocalRevisionReplay.DUPLICATE, restarted.bindOwnReflection(room.account, room, echo)) // Identical resumed delivery.
        sid.setAttribute("id", "conflicting-archive-id")
        assertEquals(LocalRevisionReplay.CONFLICT, restarted.bindOwnReflection(room.account, room, echo))
        sid.setAttribute("id", "archive-one")

        val updatedRepo = SecureMessageTextRepository(restarted, restartedBackend, 8, true)
        assertTrue(updatedRepo.hydrate(row))
        val updated = requireNotNull(row.openOwnEdit())
        assertEquals(e1, updated.base().previous())
        val second = restarted.beginOwnRevision(updated.base())
        second.openPlaintextOutputStream().use { it.write("edit two".toByteArray()) }
        val e2 = second.commitAndPublish()
        assertNotEquals(wire, restartedBackend.currentLocalWireId(e2, "room", "r@example", "a@example.org"))
        val e2Wire = requireNotNull(restartedBackend.currentLocalWireId(e2, "room", "r@example", "a@example.org"))
        val e2Inspection = restartedBackend.inspectLocalEcho("a", "room", "r@example", "a@example.org",
            m, e2Wire, "archive-two", null, true) { true }
        assertEquals(LocalRevisionReplay.VERIFY, e2Inspection.outcome())
        assertEquals(e2, e2Inspection.reference())
        val unreflected = Packet(Packet.Type.GROUPCHAT)
        unreflected.to = room.jid.asBareJid()
        unreflected.from = room.account.jid
        unreflected.addExtension(Replace(m))
        unreflected.setBody("edit two")
        assertTrue(restarted.submitOwnTransmission(room, e2, unreflected, generation) { true })
        assertEquals(e2Wire, unreflected.id)
        unreflected.from = options.self.fullJid
        unreflected.addExtension(OccupantId()).setAttribute("id", "own-occupant")
        assertTrue(updatedRepo.hydrate(row))
        val third = restarted.beginOwnRevision(requireNotNull(row.openOwnEdit()).base())
        third.openPlaintextOutputStream().use { it.write("edit three".toByteArray()) }
        val liveDb = (restartedBackend as DatabaseBackendImpl).writableDatabase
        liveDb.execSQL("CREATE TRIGGER fail_finalize BEFORE UPDATE OF phase ON secure_message_payload_publication" +
            " WHEN NEW.phase='FINALIZED' BEGIN SELECT RAISE(ABORT,'injected'); END")
        assertThrows(DatabaseSecureMessagePayloadCoordinator.AcceptedEditNeedsFinalization::class.java) {
            third.commitAndPublish()
        }
        val linked = restartedBackend.secureMessagePayloadPublications.single { it.messageUuid == m }
        assertEquals(SecureMessagePayloadPublicationPhase.MESSAGE_LINKED, linked.phase)
        liveDb.execSQL("DROP TRIGGER fail_finalize")
        // A crash can also happen after FINALIZED and before evidence deletion.
        liveDb.execSQL("UPDATE secure_message_payload_publication SET phase='FINALIZED' WHERE publication_id=?",
            arrayOf(linked.publicationId))
        restarted.recoverInterruptedEditPublications()
        assertTrue(restartedBackend.secureMessagePayloadPublications.isEmpty())
        val e3 = requireNotNull(restartedBackend.findSecureMessagePayloadReference("a", m))
        for (old in listOf(original, e1, e2)) {
            val retry = SecureMessagePayloadPublicationRecord("reuse-" + old.contentId, "a", m,
                old.contentId, old.namespace, SecureMessagePayloadPublicationPhase.PREPARED, 1, 1,
                e3.contentId, true)
            assertFalse(restartedBackend.prepareLocalRevision(retry, "room", "r@example", "a@example.org", null))
        }
        assertEquals(LocalRevisionReplay.STALE, restartedBackend.inspectLocalEcho(
            "a", "room", "r@example", "a@example.org", m, e2Wire, "archive-two", e2, true) { true }.outcome())
        assertEquals(LocalRevisionReplay.STALE, restarted.bindOwnReflection(room.account, room, echo))
        assertEquals(LocalRevisionReplay.STALE_CONFIRMED,
            restarted.bindOwnReflection(room.account, room, echo, "archive-one"))
        assertEquals(e3, restartedBackend.findSecureMessagePayloadReference("a", m))
        sid.setAttribute("id", "other")
        assertEquals(LocalRevisionReplay.CONFLICT, restarted.bindOwnReflection(room.account, room, echo))
        echo.getOnlyExtension(OriginId::class.java).setAttribute("id", "unknown-wire")
        assertEquals(LocalRevisionReplay.UNKNOWN, restarted.bindOwnReflection(room.account, room, echo))
        assertThrows(IllegalStateException::class.java) { restarted.finishCommittedEdit(pending) }
        // A late committed candidate based on the original must not replace E3.
        val orphanId = java.util.UUID.randomUUID().toString()
        val orphan = store.allocate(SecureContentMetadata(accountUuid = "a", contentId = orphanId,
            namespace = e3.namespace, messageUuid = m))
        val orphanWriter = store.beginWrite(orphan)
        orphanWriter.openPlaintextOutputStream().use { it.write("obsolete".toByteArray()) }
        orphanWriter.finishAndBeginCommit().commit()
        liveDb.execSQL("INSERT INTO secure_message_payload_publication (" +
            "publication_id,account_uuid,message_uuid,content_id,previous_content_id,namespace,phase," +
            "created_at,updated_at,edit_intent) VALUES(?,?,?,?,?,?,'STORE_COMMITTED',1,1,?)",
            arrayOf("stale-recovery", "a", m, orphanId, original.contentId, e3.namespace, e1Intent))
        restarted.recoverInterruptedEditPublications()
        restarted.recoverInterruptedEditPublications()
        assertNull(store.find("a", orphanId))
        assertEquals(e3, restartedBackend.findSecureMessagePayloadReference("a", m))
        val finalBackend = reopen.get()
        val finalCoordinator = DatabaseSecureMessagePayloadCoordinator(
            RuntimeSecureContentStore(context, registry), finalBackend)
        assertEquals(e3, finalBackend.findSecureMessagePayloadReference("a", m))
        val finalRepo = SecureMessageTextRepository(finalCoordinator, finalBackend, 8, true)
        assertTrue(finalRepo.hydrate(row))
        assertEquals("edit three", row.body)
        val e3Wire = requireNotNull(finalBackend.currentLocalWireId(e3, "room", "r@example", "a@example.org"))
        assertNotEquals(e2Wire, e3Wire)
        assertNull(store.find("a", e2.contentId))
        assertEquals(LocalRevisionReplay.UNAVAILABLE,
            finalCoordinator.bindOwnReflection(room.account, room, unreflected, "archive-two") { false })
        var admissionChecks = 0
        assertEquals(LocalRevisionReplay.UNAVAILABLE,
            finalBackend.inspectLocalEcho("a", "room", "r@example", "a@example.org",
                m, e2Wire, "discarded-archive", e3, true) { admissionChecks++ == 0 }.outcome())
        assertEquals(2, admissionChecks)
        assertEquals(LocalRevisionReplay.VERIFY_STALE,
            finalBackend.inspectLocalEcho("a", "room", "r@example", "a@example.org",
                m, e2Wire, "archive-two", null, true) { true }.outcome())
        val barrier = MamPersistenceBarrier()
        repeat(2) {
            requireNotNull(barrier.beginResult()).use { result ->
                val replay = finalCoordinator.bindOwnReflection(room.account, room, unreflected, "archive-two")
                assertEquals(LocalRevisionReplay.STALE_CONFIRMED, replay)
                result.complete(replay == LocalRevisionReplay.STALE_CONFIRMED)
            }
        }
        assertTrue(barrier.finishPage())
        assertEquals(e3, finalBackend.findSecureMessagePayloadReference("a", m))
        assertEquals(LocalRevisionReplay.CONFLICT,
            finalCoordinator.bindOwnReflection(room.account, room, unreflected, "other-archive"))
        assertEquals(LocalRevisionReplay.CONFLICT,
            finalBackend.inspectLocalEcho("a", "room", "r@example", "a@example.org",
                m, e3Wire, "archive-two", null, true) { true }.outcome())
        assertEquals(listOf(e3), finalBackend.getPendingLocalEdits("a", "room", ""))
        assertTrue(finalBackend.getPendingLocalEdits("wrong", "room", "").isEmpty())
        assertTrue(finalBackend.getPendingLocalEdits("a", "room", m).isEmpty())
        assertNull(finalCoordinator.readPendingOwnRevision(room, e2, generation))
        val currentText = requireNotNull(finalCoordinator.readPendingOwnRevision(room, e3, generation))
        assertEquals("edit three", currentText)
        val persistedEdit = finalBackend.getMessagesByLocalUuids(room, listOf(m)).single()
        assertEquals("initial", persistedEdit.serverMsgId)
        assertEquals("room-initial", persistedEdit.roomStanzaId)
        assertTrue(row.adoptManagedEditPresentation(persistedEdit, currentText, e3, generation))
        assertTrue(row.edited())
        assertEquals(e3, requireNotNull(row.openOwnEdit()).base().previous())
        privacy.invalidatePresentationForPrivacy()
        try {
            assertEquals("", row.body)
            assertThrows(java.io.IOException::class.java) {
                finalCoordinator.readPendingOwnRevision(room, e3, generation)
            }
            assertFalse(row.adoptManagedEditPresentation(persistedEdit, currentText, e3, generation))
        } finally {
            privacy.onPublicationPrivacyRestored()
        }
        val rebuiltGeneration = privacy.presentationGeneration()
        val rebuilt = Packet(Packet.Type.GROUPCHAT)
        rebuilt.to = room.jid.asBareJid()
        rebuilt.from = room.account.jid
        rebuilt.id = "ephemeral"
        rebuilt.addExtension(Replace(m))
        rebuilt.setBody(requireNotNull(finalCoordinator.readPendingOwnRevision(room, e3, rebuiltGeneration)))
        assertTrue(finalCoordinator.prepareOwnTransmission(room, e3, rebuilt))
        assertEquals(e3Wire, rebuilt.id)
        assertEquals(e3, finalBackend.findSecureMessagePayloadReference("a", m))
        echo.getOnlyExtension(OriginId::class.java).setAttribute("id", e3Wire)
        echo.getOnlyExtension(im.conversations.android.xmpp.model.jabber.Body::class.java).setContent("edit three")
        assertEquals(LocalRevisionReplay.INELIGIBLE,
            finalCoordinator.bindOwnReflection(room.account, room, echo, "archive-three"))
        echo.getChildren().remove(sid)
        assertEquals(LocalRevisionReplay.BOUND,
            finalCoordinator.bindOwnReflection(room.account, room, echo, "archive-three"))
        assertTrue(finalBackend.getPendingLocalEdits("a", "room", "").isEmpty())
        assertEquals("edit three", finalCoordinator.readCurrentOwnRevision(room, e3, rebuiltGeneration))
        echo.addExtension(sid)
        sid.setAttribute("id", "archive-three")
        val reopenedCoordinator = DatabaseSecureMessagePayloadCoordinator(
            RuntimeSecureContentStore(context, registry), reopen.get())
        assertEquals(LocalRevisionReplay.DUPLICATE, reopenedCoordinator.bindOwnReflection(room.account, room, echo))
        row.clearVerifiedProtectedBody()
        assertNull(row.openOwnEdit())
        store.delete("a", e3.contentId)
    }
}
