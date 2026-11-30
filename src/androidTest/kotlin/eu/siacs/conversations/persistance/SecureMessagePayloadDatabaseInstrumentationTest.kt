package eu.siacs.conversations.persistance

import android.content.ContentValues
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import eu.siacs.conversations.entities.Account
import eu.siacs.conversations.entities.Conversation
import eu.siacs.conversations.entities.Message
import eu.siacs.conversations.services.MamDiagnostics.Reason
import eu.siacs.conversations.storage.secure.DatabaseSecureMessagePayloadCoordinator
import eu.siacs.conversations.storage.secure.MessagePayloadClassification
import eu.siacs.conversations.storage.secure.RuntimeSecureContentStore
import eu.siacs.conversations.storage.secure.SecureContentAccountRegistry
import eu.siacs.conversations.storage.secure.SecureContentMetadata
import eu.siacs.conversations.storage.secure.SecureContentState
import eu.siacs.conversations.storage.secure.SecureMessagePayloadContext
import eu.siacs.conversations.storage.secure.SecureMessagePayloadMode
import eu.siacs.conversations.storage.secure.SecureMessagePayloadPublicationPhase
import eu.siacs.conversations.storage.secure.SecureMessagePayloadPublicationRecord
import eu.siacs.conversations.storage.secure.SecureMessagePayloadRetirementPhase
import eu.siacs.conversations.storage.secure.SecureMessagePayloadRetirementRecord
import eu.siacs.conversations.storage.secure.SecureOutgoingTextPayloadContext
import eu.siacs.conversations.storage.secure.SecureMessageTextRepository
import eu.siacs.conversations.xmpp.Jid
import java.io.IOException
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Real SQLCipher DB + RuntimeSecureContentStore coverage for protected message payloads. */
@RunWith(AndroidJUnit4::class)
class SecureMessagePayloadDatabaseInstrumentationTest {
    private lateinit var context: Context
    private lateinit var databaseBackend: DatabaseBackendImpl

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        System.loadLibrary("sqlcipher")
        context.deleteDatabase(DATABASE_NAME)
        databaseBackend = DatabaseBackendImpl(context, DATABASE_PASSWORD)
        databaseBackend.writableDatabase
    }

    @After
    fun tearDown() {
        databaseBackend.close()
        context.deleteDatabase(DATABASE_NAME)
    }

    @Test
    fun legacyBodyClassificationIsDerivedWithoutBackfill() {
        val fixture = insertOutgoingTextMessage()

        assertEquals(
            MessagePayloadClassification.LEGACY_PLAINTEXT,
            databaseBackend.getMessagePayloadClassification(
                fixture.accountUuid,
                fixture.messageUuid,
            ),
        )
        assertEquals(1L, databaseBackend.countLegacyPlaintextMessages(fixture.accountUuid))

        assertTrue(
            databaseBackend.claimSecureMessagePayloadMode(
                fixture.accountUuid,
                fixture.messageUuid,
                SecureMessagePayloadMode.PENDING,
            ),
        )
        assertEquals(
            MessagePayloadClassification.PENDING,
            databaseBackend.getMessagePayloadClassification(
                fixture.accountUuid,
                fixture.messageUuid,
            ),
        )
        assertEquals(0L, databaseBackend.countLegacyPlaintextMessages(fixture.accountUuid))

        // Classification alone does not scrub the historical body. Body retirement belongs to
        // the later migration checkpoint after a verified SCS commit.
        val cursor =
            databaseBackend.readableDatabase.query(
                Message.TABLENAME,
                arrayOf(Message.BODY),
                Message.UUID + "=?",
                arrayOf(fixture.messageUuid),
                null,
                null,
                null,
            )
        cursor.use {
            assertTrue(it.moveToFirst())
            assertEquals("legacy-body-sentinel", it.getString(0))
        }
    }

    @Test
    fun sqliteResidueCleanupRefusesWhileLegacyBodyRemains() {
        val fixture = insertOutgoingTextMessage()

        val result = databaseBackend.cleanupMigratedLegacyPlaintextResidue()

        assertFalse(result.eligible)
        assertEquals(1L, result.plaintextBodyRowsBefore)
        assertFalse(result.completed)
        assertEquals(
            MessagePayloadClassification.LEGACY_PLAINTEXT,
            databaseBackend.getMessagePayloadClassification(
                fixture.accountUuid,
                fixture.messageUuid,
            ),
        )
    }

    @Test
    fun sqliteResidueCleanupRebuildsFtsTruncatesWalAndVacuumsAfterBodyRetirement() {
        val db = databaseBackend.writableDatabase

        db.rawQuery("PRAGMA journal_mode=WAL", null).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("wal", cursor.getString(0).lowercase())
        }

        val fixture = insertOutgoingTextMessage()
        db.execSQL(
            "UPDATE " + Message.TABLENAME + " SET " + Message.BODY + "='' WHERE " +
                Message.UUID + "=?",
            arrayOf(fixture.messageUuid),
        )

        val result = databaseBackend.cleanupMigratedLegacyPlaintextResidue()

        val journalMode =
            databaseBackend.readableDatabase
                .rawQuery("PRAGMA journal_mode", null)
                .use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0)
                    else "unknown"
                }

        println(
            "SCS_SQLITE_CLEANUP " +
                "journalMode=$journalMode " +
                "checkpointBusy=${result.walCheckpointBusy} " +
                "walFrames=${result.walFramesRemaining} " +
                "freelist=${result.freelistPagesAfterVacuum} " +
                "completed=${result.completed}"
        )

        assertTrue(result.eligible)
        assertTrue(result.secureDeleteEnabled)
        assertTrue(result.ftsCanaryObservedBeforeRebuild)
        assertTrue(result.ftsCanaryAbsentAfterRebuild)
        assertTrue(result.ftsIntegrityVerified)
        assertEquals(0, result.walCheckpointBusy)
        assertEquals(0, result.walFramesRemaining)
        assertEquals(0L, result.freelistPagesAfterVacuum)
        assertEquals(0L, result.plaintextBodyRowsAfter)
        assertTrue(result.completed)
    }

    @Test
    fun outgoingTextPublishesReadsAndRetiresAcrossRealDatabaseBoundary() {
        val fixture = insertOutgoingTextMessage()
        val registry = registeredRegistry(fixture.accountUuid)
        val store = RuntimeSecureContentStore(context, registry)
        val coordinator = DatabaseSecureMessagePayloadCoordinator(store, databaseBackend)
        val outgoingContext = SecureOutgoingTextPayloadContext(
            accountUuid = fixture.accountUuid,
            messageUuid = fixture.messageUuid,
        )
        val payload = "protected outgoing text".toByteArray(Charsets.UTF_8)

        val writer = coordinator.beginOutgoingTextWrite(outgoingContext)
        assertEquals(
            SecureMessagePayloadMode.PENDING,
            coordinator.outgoingTextPayloadMode(outgoingContext),
        )
        writer.openPlaintextOutputStream().use { it.write(payload) }
        val reference = writer.commitAndPublish()

        assertEquals(
            SecureMessagePayloadMode.PROTECTED,
            coordinator.outgoingTextPayloadMode(outgoingContext),
        )
        assertEquals(
            reference,
            databaseBackend.findSecureMessagePayloadReference(
                fixture.accountUuid,
                fixture.messageUuid,
            ),
        )
        assertTrue(databaseBackend.secureMessagePayloadPublications.isEmpty())
        assertEquals(
            SecureContentState.COMMITTED,
            store.find(fixture.accountUuid, reference.contentId)?.state,
        )

        val session = coordinator.openOutgoingTextPayload(outgoingContext)
        try {
            val actual = session.openPlaintextInputStream().use { it.readBytes() }
            assertArrayEquals(payload, actual)
            assertEquals(SecureContentState.COMMITTED, session.verifyTerminal().state)
        } finally {
            session.close()
        }

        coordinator.retire(reference)
        assertNull(
            databaseBackend.findSecureMessagePayloadReference(
                fixture.accountUuid,
                fixture.messageUuid,
            ),
        )
        assertNull(store.find(fixture.accountUuid, reference.contentId))
        assertTrue(databaseBackend.secureMessagePayloadRetirements.isEmpty())
        expectIOException { coordinator.openOutgoingTextPayload(outgoingContext) }
    }

    @Test
    fun interruptedPublicationRecoversUsingRealDatabaseAndStoreFacts() {
        val fixture = insertOutgoingTextMessage()
        val registry = registeredRegistry(fixture.accountUuid)
        val store = RuntimeSecureContentStore(context, registry)
        val coordinator = DatabaseSecureMessagePayloadCoordinator(store, databaseBackend)
        val contentId = freshId("content")
        val payload = "recover publication".toByteArray(Charsets.UTF_8)

        publishStoreObject(
            store = store,
            accountUuid = fixture.accountUuid,
            messageUuid = fixture.messageUuid,
            contentId = contentId,
            payload = payload,
        )
        val now = System.currentTimeMillis()
        val publication = SecureMessagePayloadPublicationRecord(
            publicationId = freshId("publication"),
            accountUuid = fixture.accountUuid,
            messageUuid = fixture.messageUuid,
            contentId = contentId,
            namespace = SecureMessagePayloadContext.NAMESPACE,
            phase = SecureMessagePayloadPublicationPhase.STORE_COMMITTED,
            createdAt = now,
            updatedAt = now,
        )
        assertTrue(databaseBackend.createSecureMessagePayloadPublication(publication))

        coordinator.recoverInterruptedPublications()

        val reference = databaseBackend.findSecureMessagePayloadReference(
            fixture.accountUuid,
            fixture.messageUuid,
        )
        requireNotNull(reference)
        assertEquals(contentId, reference.contentId)
        assertTrue(databaseBackend.secureMessagePayloadPublications.isEmpty())

        val session = coordinator.open(reference)
        try {
            val actual = session.openPlaintextInputStream().use { it.readBytes() }
            assertArrayEquals(payload, actual)
            session.verifyTerminal()
        } finally {
            session.close()
        }

        coordinator.retire(reference)
    }

    @Test
    fun interruptedRetirementRecoversUsingRealDatabaseAndStoreFacts() {
        val fixture = insertOutgoingTextMessage()
        val registry = registeredRegistry(fixture.accountUuid)
        val store = RuntimeSecureContentStore(context, registry)
        val coordinator = DatabaseSecureMessagePayloadCoordinator(store, databaseBackend)
        val writer = coordinator.beginWrite(
            SecureMessagePayloadContext(
                accountUuid = fixture.accountUuid,
                messageUuid = fixture.messageUuid,
            ),
        )
        writer.openPlaintextOutputStream().use {
            it.write("retire after restart".toByteArray(Charsets.UTF_8))
        }
        val reference = writer.commitAndPublish()
        val now = System.currentTimeMillis()
        val retirement = SecureMessagePayloadRetirementRecord(
            retirementId = freshId("retirement"),
            accountUuid = reference.accountUuid,
            messageUuid = reference.messageUuid,
            contentId = reference.contentId,
            namespace = reference.namespace,
            phase = SecureMessagePayloadRetirementPhase.PREPARED,
            createdAt = now,
            updatedAt = now,
        )
        assertTrue(databaseBackend.createSecureMessagePayloadRetirement(retirement))

        coordinator.recoverInterruptedRetirements()

        assertNull(store.find(reference.accountUuid, reference.contentId))
        assertNull(
            databaseBackend.findSecureMessagePayloadReference(
                reference.accountUuid,
                reference.messageUuid,
            ),
        )
        assertFalse(
            databaseBackend.secureMessagePayloadRetirements.any {
                it.retirementId == retirement.retirementId
            },
        )
        expectIOException { coordinator.open(reference) }
    }

    @Test
    fun mamFinalizesTheSameCommittedObjectAfterInterruptedJournalRemoval() {
        for (mode in listOf(SecureMessagePayloadMode.PENDING, SecureMessagePayloadMode.UNAVAILABLE)) {
            val (room, row, journal) = mamOriginal(
                SecureMessagePayloadPublicationPhase.STORE_COMMITTED, mode,
            )
            val store = RuntimeSecureContentStore(context, registeredRegistry(room.account.uuid))
            publishStoreObject(store, room.account.uuid, row.uuid, journal.contentId, "historical".toByteArray())
            val repository = SecureMessageTextRepository(
                DatabaseSecureMessagePayloadCoordinator(store, databaseBackend), databaseBackend,
            )
            assertEquals(Reason.SCS_REPLAY_MISMATCH, repository.retryInitialFromMam(mamReplay(room, "wrong"), row.uuid))
            assertNull(databaseBackend.findSecureMessagePayloadReference(room.account.uuid, row.uuid))

            val db = databaseBackend.writableDatabase
            db.execSQL("CREATE TRIGGER interrupt_mam_finalization BEFORE DELETE ON secure_message_payload_publication" +
                " BEGIN SELECT RAISE(ABORT,'interrupted'); END")
            try {
                assertEquals(Reason.SCS_JOURNAL_FINALIZE, repository.retryInitialFromMam(mamReplay(room), row.uuid))
                assertEquals(journal.contentId,
                    databaseBackend.findSecureMessagePayloadReference(room.account.uuid, row.uuid)?.contentId)
            } finally {
                db.execSQL("DROP TRIGGER interrupt_mam_finalization")
            }

            val restarted = SecureMessageTextRepository(
                DatabaseSecureMessagePayloadCoordinator(store, databaseBackend), databaseBackend,
            )
            val retry = mamReplay(room)
            assertNull(restarted.retryInitialFromMam(retry, row.uuid))
            assertEquals(row.uuid, retry.uuid)
            assertEquals("historical", retry.body)
            assertEquals(journal.contentId,
                databaseBackend.findSecureMessagePayloadReference(room.account.uuid, row.uuid)?.contentId)
            assertEquals(1, store.findByMessage(room.account.uuid, row.uuid).size)
            assertTrue(databaseBackend.getSecureMessagePayloadPublications(room.account.uuid, row.uuid).isEmpty())
            assertEquals("", databaseBackend.getMessageWithServerMsgId(room, "archive").body)
        }
    }

    @Test
    fun mamReplacesAProvenAbortedAttemptOnlyForTheExactOriginal() {
        val (room, row, journal) = mamOriginal(
            SecureMessagePayloadPublicationPhase.FAILED, SecureMessagePayloadMode.PENDING,
        )
        val store = RuntimeSecureContentStore(context, registeredRegistry(room.account.uuid))
        val abandoned = store.allocate(SecureContentMetadata(
            accountUuid = room.account.uuid, contentId = journal.contentId,
            namespace = journal.namespace, messageUuid = row.uuid,
        ))
        val writer = store.beginWrite(abandoned)
        val repository = SecureMessageTextRepository(
            DatabaseSecureMessagePayloadCoordinator(store, databaseBackend), databaseBackend,
        )
        assertEquals(Reason.SCS_STORE_UNRESOLVED, repository.retryInitialFromMam(mamReplay(room), row.uuid))
        writer.abort()

        val wrongSender = mamReplay(room).also { it.counterpart = Jid.of("room@example/other") }
        assertEquals(Reason.SCS_JOURNAL_CONFLICT, repository.retryInitialFromMam(wrongSender, row.uuid))
        assertEquals(journal, databaseBackend.getSecureMessagePayloadPublications(room.account.uuid, row.uuid).single())
        assertNull(databaseBackend.findSecureMessagePayloadReference(room.account.uuid, row.uuid))
        val retry = mamReplay(room)
        assertNull(repository.retryInitialFromMam(retry, row.uuid))
        assertEquals(row.uuid, retry.uuid)
        assertEquals("historical", retry.body)
        assertNull(store.find(room.account.uuid, journal.contentId))
        assertTrue(databaseBackend.getSecureMessagePayloadPublications(room.account.uuid, row.uuid).isEmpty())
        assertEquals("", databaseBackend.getMessageWithServerMsgId(room, "archive").body)
    }

    @Test
    fun mucReadFlagSurvivesScsMetadataUpdatesAndDatabaseReload() {
        val (room, row, originalJournal) = mamOriginal(
            SecureMessagePayloadPublicationPhase.PREPARED, SecureMessagePayloadMode.PENDING,
        )
        val unread = mamReplay(room).also {
            it.serverMsgId = "unread-archive"
            it.markUnread()
        }
        assertTrue(databaseBackend.createProtectedTextMessage(unread, room.account.uuid))
        val journal = originalJournal.copy(publicationId = freshId("publication"), messageUuid = unread.uuid,
            contentId = freshId("content"), phase = SecureMessagePayloadPublicationPhase.STORE_COMMITTED)
        assertTrue(databaseBackend.createSecureMessagePayloadPublication(journal))
        val store = RuntimeSecureContentStore(context, registeredRegistry(room.account.uuid))
        publishStoreObject(store, room.account.uuid, unread.uuid, journal.contentId, "historical".toByteArray())
        val repository = SecureMessageTextRepository(
            DatabaseSecureMessagePayloadCoordinator(store, databaseBackend), databaseBackend,
        )
        val retry = mamReplay(room).also { it.serverMsgId = "unread-archive" }
        assertNull(repository.retryInitialFromMam(retry, unread.uuid))
        assertEquals(setOf(unread.uuid), databaseBackend.getMucUnreadRows(room).keys)
        assertFalse(databaseBackend.getMessageWithServerMsgId(room, "unread-archive").isRead)

        val staleCopy = databaseBackend.getMessageWithServerMsgId(room, "unread-archive")
        databaseBackend.markMucMessagesRead(room, listOf(unread.uuid, row.uuid))
        assertTrue(databaseBackend.updateMessage(staleCopy, false))
        assertTrue(databaseBackend.getMucUnreadRows(room).isEmpty())
        assertTrue(databaseBackend.getMessageWithServerMsgId(room, "unread-archive").isRead)
    }

    @Test
    fun historicalArchiveLinkPreservesProtectedRevisionAndUnreadState() {
        val (room, row, journal) = mamOriginal(
            SecureMessagePayloadPublicationPhase.STORE_COMMITTED, SecureMessagePayloadMode.PENDING,
        )
        val account = room.account.uuid
        val store = RuntimeSecureContentStore(context, registeredRegistry(room.account.uuid))
        publishStoreObject(store, account, row.uuid, journal.contentId, "current revision".toByteArray())
        val repository = SecureMessageTextRepository(
            DatabaseSecureMessagePayloadCoordinator(store, databaseBackend), databaseBackend,
        )
        assertNull(repository.retryInitialFromMam(mamReplay(room, "current revision"), row.uuid))
        val current = databaseBackend.findSecureMessagePayloadReference(account, row.uuid)
            ?: error("Missing protected reference")
        val db = databaseBackend.writableDatabase
        db.execSQL(
            "UPDATE messages SET serverMsgId=NULL, roomStanzaId=?, remoteMsgId=?, read=0, edited=? WHERE uuid=?",
            arrayOf("room-stanza", "client", """[{"edited_id":"edit","server_msg_id":"revision"}]""", row.uuid),
        )
        val historical = databaseBackend.getMessageWithRoomStanzaId(room, "room-stanza")
        assertTrue(databaseBackend.linkHistoricalMamIdentity(room, historical, "archive", "room-stanza"))
        assertFalse(databaseBackend.linkHistoricalMamIdentity(room, historical, "other-archive", "room-stanza"))
        val reloaded = databaseBackend.getMessageWithServerMsgId(room, "archive")
        assertEquals(row.uuid, reloaded.uuid)
        assertEquals("room-stanza", reloaded.roomStanzaId)
        assertEquals("client", reloaded.remoteMsgId)
        assertTrue(reloaded.containsArchiveCorrection("revision"))
        assertFalse(reloaded.isRead)
        assertFalse(reloaded.isDeleted)
        assertEquals("", reloaded.body)
        assertEquals(current, databaseBackend.findSecureMessagePayloadReference(account, row.uuid))
        assertEquals(SecureMessagePayloadMode.PROTECTED, databaseBackend.getSecureMessagePayloadMode(account, row.uuid))
        reloaded.secureMessagePayloadMode = SecureMessagePayloadMode.PROTECTED
        assertTrue(repository.hydrate(reloaded))
        assertEquals("current revision", reloaded.body)
    }

    @Test
    fun historicalRoomLinkDoesNotChangePendingPublication() {
        val (room, row, journal) = mamOriginal(
            SecureMessagePayloadPublicationPhase.PREPARED, SecureMessagePayloadMode.PENDING,
        )
        val account = room.account.uuid
        assertTrue(databaseBackend.linkHistoricalMamIdentity(room, row, "archive", "room-stanza"))
        assertEquals(row.uuid, databaseBackend.getMessageWithRoomStanzaId(room, "room-stanza").uuid)
        assertEquals(SecureMessagePayloadMode.PENDING, databaseBackend.getSecureMessagePayloadMode(account, row.uuid))
        assertEquals(journal, databaseBackend.getSecureMessagePayloadPublications(account, row.uuid).single())
        assertNull(databaseBackend.findSecureMessagePayloadReference(account, row.uuid))
    }

    @Test
    fun archiveUidBindingFinalizesTheOriginalPendingObjectAndItsReplayIsIdempotent() {
        val (room, row, journal) = mamOriginal(
            SecureMessagePayloadPublicationPhase.STORE_COMMITTED, SecureMessagePayloadMode.PENDING,
        )
        val account = room.account.uuid
        val store = RuntimeSecureContentStore(context, registeredRegistry(account))
        publishStoreObject(store, account, row.uuid, journal.contentId, "historical".toByteArray())
        databaseBackend.writableDatabase.execSQL(
            "UPDATE messages SET serverMsgId=NULL, roomStanzaId=?, remoteMsgId=?, read=0 WHERE uuid=?",
            arrayOf("archive", "client", row.uuid),
        )
        val existing = databaseBackend.getHistoricalMamIdentityCandidates(room, "archive", "archive").single()
        assertTrue(databaseBackend.linkHistoricalMamIdentity(room, existing, "archive", "archive"))
        val repository = SecureMessageTextRepository(
            DatabaseSecureMessagePayloadCoordinator(store, databaseBackend), databaseBackend,
        )
        val replay = mamReplay(room).also { it.roomStanzaId = "archive"; it.remoteMsgId = "client" }
        assertNull(repository.retryInitialFromMam(replay, row.uuid))
        val current = databaseBackend.findSecureMessagePayloadReference(account, row.uuid)
            ?: error("Missing current object")
        assertEquals(journal.contentId, current.contentId)
        assertEquals(SecureMessagePayloadMode.PROTECTED, databaseBackend.getSecureMessagePayloadMode(account, row.uuid))
        assertTrue(databaseBackend.getSecureMessagePayloadPublications(account, row.uuid).isEmpty())
        val after = databaseBackend.getMessageWithServerMsgId(room, "archive")
        assertEquals(row.uuid, after.uuid)
        assertFalse(after.isRead)
        assertFalse(databaseBackend.linkHistoricalMamIdentity(room, after, "archive", "archive"))
        assertEquals(current, databaseBackend.findSecureMessagePayloadReference(account, row.uuid))
    }

    private fun mamOriginal(phase: SecureMessagePayloadPublicationPhase, mode: SecureMessagePayloadMode):
        Triple<Conversation, Message, SecureMessagePayloadPublicationRecord> {
        val account = Account(Jid.of("owner@example"), "")
        val room = Conversation(freshId("room"), "test", null, account.uuid, Jid.of("room@example"),
            1L, 0, Conversation.MODE_MULTI, "{}", null).also { it.account = account }
        val db = databaseBackend.writableDatabase
        db.execSQL("INSERT INTO accounts(uuid) VALUES(?)", arrayOf(account.uuid))
        db.execSQL("INSERT INTO conversations(uuid,accountUuid,mode) VALUES(?,?,?)",
            arrayOf(room.uuid, account.uuid, Conversation.MODE_MULTI))
        val row = mamReplay(room)
        assertTrue(databaseBackend.createProtectedTextMessage(row, account.uuid))
        assertTrue(databaseBackend.updateSecureMessagePayloadMode(account.uuid, row.uuid, mode))
        val journal = SecureMessagePayloadPublicationRecord(
            freshId("publication"), account.uuid, row.uuid, freshId("content"),
            SecureMessagePayloadContext.NAMESPACE, phase, 1L, 1L,
        )
        assertTrue(databaseBackend.createSecureMessagePayloadPublication(journal))
        return Triple(room, row, journal)
    }

    private fun mamReplay(room: Conversation, body: String = "historical"): Message =
        Message(room, body, Message.ENCRYPTION_NONE, Message.STATUS_RECEIVED).also {
            it.counterpart = Jid.of("room@example/peer")
            it.serverMsgId = "archive"
        }

    private fun publishStoreObject(
        store: RuntimeSecureContentStore,
        accountUuid: String,
        messageUuid: String,
        contentId: String,
        payload: ByteArray,
    ) {
        val handle = store.allocate(
            SecureContentMetadata(
                accountUuid = accountUuid,
                contentId = contentId,
                namespace = SecureMessagePayloadContext.NAMESPACE,
                messageUuid = messageUuid,
                mimeType = "text/plain",
                sizeBytes = payload.size.toLong(),
            ),
        )
        val writer = store.beginWrite(handle)
        writer.openPlaintextOutputStream().use { it.write(payload) }
        assertEquals(
            SecureContentState.COMMITTED,
            writer.finishAndBeginCommit().commit().state,
        )
    }

    private fun insertOutgoingTextMessage(): MessageFixture {
        val accountUuid = freshId("account")
        val conversationUuid = freshId("conversation")
        val messageUuid = freshId("message")
        val db = databaseBackend.writableDatabase

        db.insertOrThrow(
            Account.TABLENAME,
            null,
            ContentValues().apply {
                put(Account.UUID, accountUuid)
            },
        )
        db.insertOrThrow(
            Conversation.TABLENAME,
            null,
            ContentValues().apply {
                put(Conversation.UUID, conversationUuid)
                put(Conversation.ACCOUNT, accountUuid)
            },
        )
        db.insertOrThrow(
            Message.TABLENAME,
            null,
            ContentValues().apply {
                put(Message.UUID, messageUuid)
                put(Message.CONVERSATION, conversationUuid)
                put(Message.TYPE, Message.TYPE_TEXT)
                put(Message.STATUS, Message.STATUS_UNSEND)
                put(Message.BODY, "legacy-body-sentinel")
            },
        )

        assertTrue(databaseBackend.hasMessageForAccount(accountUuid, messageUuid))
        assertTrue(databaseBackend.isOutgoingTextMessageForAccount(accountUuid, messageUuid))
        return MessageFixture(accountUuid, messageUuid)
    }

    private fun registeredRegistry(accountUuid: String): SecureContentAccountRegistry =
        SecureContentAccountRegistry().also {
            it.replaceRegisteredAccountUuids(listOf(accountUuid))
        }

    private fun expectIOException(block: () -> Unit) {
        try {
            block()
            fail("expected IOException")
        } catch (_: IOException) {
            // expected
        }
    }

    private fun freshId(prefix: String): String = "$prefix-${UUID.randomUUID()}"

    private data class MessageFixture(
        val accountUuid: String,
        val messageUuid: String,
    )

    private companion object {
        const val DATABASE_NAME = "history"
        const val DATABASE_PASSWORD = "secure-message-payload-test"
    }
}
