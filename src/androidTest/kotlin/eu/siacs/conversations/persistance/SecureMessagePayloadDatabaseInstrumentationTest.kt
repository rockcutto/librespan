package eu.siacs.conversations.persistance

import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import eu.siacs.conversations.crypto.axolotl.SQLiteAxolotlStore
import eu.siacs.conversations.entities.Account
import eu.siacs.conversations.entities.Conversation
import eu.siacs.conversations.entities.Message
import eu.siacs.conversations.entities.ServiceDiscoveryResult
import eu.siacs.conversations.parser.MessageParser
import eu.siacs.conversations.services.MessageArchiveService
import eu.siacs.conversations.services.XmppConnectionService
import eu.siacs.conversations.services.MamDiagnostics.Reason
import eu.siacs.conversations.storage.secure.DatabaseSecureMessagePayloadCoordinator
import eu.siacs.conversations.storage.secure.IncomingMucEditResult
import eu.siacs.conversations.storage.secure.OmemoSessionVaultException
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
import eu.siacs.conversations.xml.Namespace
import eu.siacs.conversations.xmpp.Jid
import eu.siacs.conversations.xmpp.MamArchiveIdentity
import eu.siacs.conversations.xmpp.XmppConnection
import eu.siacs.conversations.xmpp.mam.MamReference
import im.conversations.android.xmpp.model.forward.Forwarded
import im.conversations.android.xmpp.model.stanza.Iq
import im.conversations.android.xmpp.model.stanza.Message as MessageStanza
import java.io.IOException
import java.time.Instant
import java.util.UUID
import java.util.function.Consumer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.whispersystems.libsignal.SignalProtocolAddress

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
    fun pendingMamCorrectionSurvivesReopenAndBlocksCheckpointWhilePayloadIsHidden() {
        val (room, _, _) = mamOriginal(
            SecureMessagePayloadPublicationPhase.PREPARED, SecureMessagePayloadMode.PENDING,
        )
        val account = room.account.uuid
        val namespace = "urn:xmpp:mam:2"
        databaseBackend.writableDatabase.execSQL("UPDATE conversations SET status=? WHERE uuid=?",
            arrayOf(Conversation.STATUS_AVAILABLE, room.uuid))
        val anchor = MamReference(1L, "previous", namespace)
        assertTrue(room.persistMucRecoveryAnchor(anchor, databaseBackend::updateConversationForMam))
        val correction = MamCorrectionObligation(namespace, "correction", Jid.of("room@example/peer"),
            "original", 20L, "room-correction", "occupant", null, null, null, freshId("pending"))
        assertEquals(MamCorrectionObligation.Registration(correction, false),
            databaseBackend.recordMamCorrection(room, correction) { true })
        val registry = registeredRegistry(account)
        val payload = mamReplay(room, "retained correction body").also {
            it.uuid = correction.payloadUuid()
            it.serverMsgId = null
        }
        assertFalse(databaseBackend.createProtectedTextMessage(payload, account))
        SecureMessageTextRepository(
            DatabaseSecureMessagePayloadCoordinator(RuntimeSecureContentStore(context, registry), databaseBackend),
            databaseBackend,
        ).publishMamCorrection(payload) { true }

        databaseBackend.close()
        databaseBackend = DatabaseBackendImpl(context, DATABASE_PASSWORD)
        assertEquals(listOf(correction), databaseBackend.getPendingMamCorrections(room, namespace))
        val hidden = requireNotNull(databaseBackend.getMamCorrectionPayload(room, correction))
        assertTrue(hidden.isDeferredArchiveHidden)
        assertTrue(hidden.body.isEmpty())
        databaseBackend.readableDatabase.rawQuery("SELECT body FROM messages WHERE uuid=?", arrayOf(hidden.uuid)).use {
            assertTrue(it.moveToFirst())
            assertEquals("", it.getString(0))
        }
        assertTrue(databaseBackend.getMessagesByLocalUuids(room, listOf(hidden.uuid)).isEmpty())
        assertTrue(eu.siacs.conversations.storage.secure.DatabaseSecureMessageSearchIndex(databaseBackend)
            .findUnindexedProtectedPayloads(account, 10).none { it.messageUuid == hidden.uuid })
        val checkpointWriter = java.util.function.Predicate<Conversation.AttributeWrite> { write ->
            databaseBackend.updateConversationForMam(write.requireNoMamCorrectionObligations())
        }
        assertFalse(room.clearMucRecovery(room.mucRecoveryState, checkpointWriter))
        assertFalse(databaseBackend.settleMamCorrection(room, namespace, "absent") { true })
        assertTrue(databaseBackend.settleMamCorrection(room, namespace, correction.uid()) { true })
        assertEquals(MamCorrectionObligation.Registration(correction, true),
            databaseBackend.recordMamCorrection(room, correction) { true })
        assertTrue(room.clearMucRecovery(room.mucRecoveryState, checkpointWriter))
    }

    @Test
    fun reRegisteringCorrectionRetainsKnownRoomSidAndVerifiesAReplacementAgainstTheStoredHead() {
        val (room, target, _) = mamOriginal(
            SecureMessagePayloadPublicationPhase.PREPARED, SecureMessagePayloadMode.PENDING,
        )
        val namespace = "urn:xmpp:mam:2"
        val realAuthor = Jid.of("author@example")
        val correction = MamCorrectionObligation(namespace, "correction", target.counterpart,
            "original", 20L, "room-correction", null, realAuthor, target.uuid, "known", freshId("payload"))
        assertEquals(MamCorrectionObligation.Registration(correction, false),
            databaseBackend.recordMamCorrection(room, correction) { true })

        fun reRegister(sid: String?) = databaseBackend.recordMamCorrection(room, MamCorrectionObligation(
            namespace, correction.uid(), correction.sender(), correction.target(), correction.archiveTime(),
            correction.roomStanzaId(), null, realAuthor, target.uuid, sid, freshId("retry"),
        )) { true }

        assertEquals(MamCorrectionObligation.Registration(correction, false), reRegister(null))
        databaseBackend.close()
        databaseBackend = DatabaseBackendImpl(context, DATABASE_PASSWORD)
        assertEquals(listOf(correction), databaseBackend.getPendingMamCorrections(room, namespace))
        assertNull(reRegister("different"))
        assertEquals(listOf(correction), databaseBackend.getPendingMamCorrections(room, namespace))

        assertTrue(target.recordIncomingCorrection("new-edit", null, 0L, "room/different"))
        val proof = ContentValues().apply {
            put(Message.REMOTE_MSG_ID, correction.target())
            put(Message.TRUE_COUNTERPART, realAuthor.toString())
            put(Message.EDITED, target.contentValues.getAsString(Message.EDITED))
        }
        assertEquals(1, databaseBackend.writableDatabase.update(
            Message.TABLENAME, proof, "uuid=?", arrayOf(target.uuid),
        ))
        val updated = requireNotNull(reRegister("different")).obligation()
        assertEquals("different", updated.storedEditSid())
        assertEquals(correction.payloadUuid(), updated.payloadUuid())
        assertEquals(listOf(updated), databaseBackend.getPendingMamCorrections(room, namespace))
    }

    @Test
    fun checkpointRetiresOnlyExpiredObligationsAndPreservesWithdrawalProof() {
        val (room, _, _) = mamOriginal(
            SecureMessagePayloadPublicationPhase.PREPARED, SecureMessagePayloadMode.PENDING,
        )
        val namespace = "urn:xmpp:mam:2"
        databaseBackend.writableDatabase.execSQL("UPDATE conversations SET status=? WHERE uuid=?",
            arrayOf(Conversation.STATUS_AVAILABLE, room.uuid))
        assertTrue(room.persistMucRecoveryAnchor(MamReference(1L, "previous", namespace),
            databaseBackend::updateConversationForMam))
        val old = MamCorrectionObligation(namespace, "old", Jid.of("room@example/peer"),
            "original", 19L, "room-old", "occupant", null, null, null, freshId("expired"))
        val boundary = old.copyForTest("boundary", 20L, freshId("boundary"))
        val withdrawn = old.copyForTest("withdrawn", 19L, freshId("withdrawn"))
        for (correction in listOf(old, boundary, withdrawn)) {
            assertEquals(MamCorrectionObligation.Registration(correction, false),
                databaseBackend.recordMamCorrection(room, correction) { true })
        }
        assertTrue(databaseBackend.settleMamCorrection(room, namespace, withdrawn.uid(), true) { true })

        val blocked = java.util.function.Predicate<Conversation.AttributeWrite> { write ->
            databaseBackend.updateConversationForMam(write.requireNoMamCorrectionObligations(20L))
        }
        assertFalse(room.clearMucRecovery(room.mucRecoveryState, blocked))
        assertEquals(listOf(old, boundary), databaseBackend.getPendingMamCorrections(room, namespace))
        assertTrue(room.clearMucRecovery(room.mucRecoveryState) { write ->
            databaseBackend.updateConversationForMam(write.requireNoMamCorrectionObligations(21L))
        })
        assertTrue(databaseBackend.getPendingMamCorrections(room, namespace).isEmpty())
        assertTrue(databaseBackend.getSettledMamCorrections(room, namespace).isEmpty())
        assertEquals(withdrawn, databaseBackend.getWithdrawnMamCorrection(room, namespace, withdrawn.uid()))
    }

    private fun MamCorrectionObligation.copyForTest(uid: String, timestamp: Long, payload: String) =
        MamCorrectionObligation(namespace(), uid, sender(), target(), timestamp, "room-$uid", occupantId(),
            realSender(), targetUuid(), storedEditSid(), payload)

    @Test
    fun correctionJournalReadsPastFirstPageWithTiedArchiveTimes() {
        val (room, _, _) = mamOriginal(
            SecureMessagePayloadPublicationPhase.PREPARED, SecureMessagePayloadMode.PENDING,
        )
        val namespace = "urn:xmpp:mam:2"
        val corrections = (1..130).map { number ->
            MamCorrectionObligation(namespace, "entry-$number", Jid.of("room@example/peer"),
                "original", 20L, "room-$number", "occupant", null, null, null, freshId("entry"))
        }
        for (correction in corrections) {
            assertNotNull(databaseBackend.recordMamCorrection(room, correction) { true })
            val payload = mamReplay(room, "hidden").also {
                it.uuid = correction.payloadUuid()
                it.serverMsgId = null
            }
            assertTrue(databaseBackend.createMamCorrectionPayload(payload, room.account.uuid) { true })
        }
        assertEquals(corrections.toSet(), databaseBackend.getPendingMamCorrections(room, namespace).toSet())
        for (correction in corrections) {
            assertTrue(databaseBackend.settleMamCorrection(room, namespace, correction.uid()) { true })
        }
        assertEquals(corrections.toSet(), databaseBackend.getSettledMamCorrections(room, namespace).toSet())
        assertEquals(corrections.toSet(), databaseBackend.expireMamCorrections(room, 21L) { true }.toSet())
        assertTrue(databaseBackend.getSettledMamCorrections(room, namespace).isEmpty())
    }

    /** Count the real metadata editor calls, independently of debug timing counters. */
    private class CountingMetadataContext(base: Context) : ContextWrapper(base) {
        var commits = 0
        var afterCommit: (() -> Unit)? = null
        override fun getApplicationContext(): Context = this

        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val prefs = super.getSharedPreferences(name, mode)
            if (name != "secure_content_metadata_v1") return prefs
            return object : SharedPreferences by prefs {
                override fun edit(): SharedPreferences.Editor {
                    val editor = prefs.edit()
                    return object : SharedPreferences.Editor by editor {
                        override fun putString(key: String, value: String?): SharedPreferences.Editor {
                            editor.putString(key, value)
                            return this
                        }

                        override fun remove(key: String): SharedPreferences.Editor {
                            editor.remove(key)
                            return this
                        }

                        override fun commit(): Boolean {
                            commits++
                            val durable = editor.commit()
                            if (durable) afterCommit?.invoke()
                            return durable
                        }
                    }
                }
            }
        }
    }

    @Test
    fun ownerRevokedDuringInitialTextReservationCannotObtainWriter() {
        val account = freshId("account")
        val registry = registeredRegistry(account)
        val counter = CountingMetadataContext(context)
        val store = RuntimeSecureContentStore(counter, registry)
        val metadata = SecureContentMetadata(
            accountUuid = account, contentId = freshId("content"),
            namespace = SecureMessagePayloadContext.NAMESPACE, messageUuid = freshId("message"),
        )
        counter.afterCommit = { registry.replaceRegisteredAccountUuids(emptyList()) }
        try {
            val attempt = runCatching { store.beginInitialTextWrite(metadata) }
            attempt.getOrNull()?.abort()
            assertTrue(attempt.exceptionOrNull() is IllegalArgumentException)
            assertFalse(registry.isRegisteredAccount(account))
        } finally {
            counter.afterCommit = null
            registry.replaceRegisteredAccountUuids(listOf(account))
            val recovered = RuntimeSecureContentStore(context, registry)
            recovered.delete(account, metadata.contentId)
        }
    }

    @Test
    fun firstProtectedTextUsesTwoDurableCommitsAndSurvivesReopen() {
        val (room, _, _) = mamOriginal(
            SecureMessagePayloadPublicationPhase.PREPARED, SecureMessagePayloadMode.PENDING,
        )
        val account = room.account.uuid
        val registry = registeredRegistry(account)
        val counter = CountingMetadataContext(context)
        val store = RuntimeSecureContentStore(counter, registry)
        val coordinator = DatabaseSecureMessagePayloadCoordinator(store, databaseBackend)
        val message = mamReplay(room, "first protected text").also { it.serverMsgId = freshId("initial") }
        counter.commits = 0
        val reference = SecureMessageTextRepository(coordinator, databaseBackend).publishInitial(message)
        try {
            // WRITING (durable: record + relation + incomplete marker) and COMMITTED (durable).
            // READY_TO_COMMIT is a best-effort apply() recovered via the journal, so it is not
            // a synchronous commit() and is not counted here.
            assertEquals(2, counter.commits)
            databaseBackend.close()
            databaseBackend = DatabaseBackendImpl(context, DATABASE_PASSWORD)
            assertEquals(reference, databaseBackend.findSecureMessagePayloadReference(account, message.uuid))
            assertEquals(SecureMessagePayloadMode.PROTECTED, databaseBackend.getSecureMessagePayloadMode(account, message.uuid))
            assertTrue(databaseBackend.getSecureMessagePayloadPublications(account, message.uuid).isEmpty())
            val reopened = RuntimeSecureContentStore(context, registry)
            reopened.open(account, reference.contentId).use { session ->
                val bytes = session.openPlaintextInputStream().use { it.readBytes() }
                assertEquals(message.uuid, session.verifyTerminal().messageUuid)
                assertArrayEquals("first protected text".toByteArray(Charsets.UTF_8), bytes)
            }
        } finally {
            store.delete(account, reference.contentId)
        }
    }

    @Test
    fun initialPublicationSurvivesFailedWakeAndMacAndLeavesDurableDebt() {
        val (room, _, _) = mamOriginal(
            SecureMessagePayloadPublicationPhase.PREPARED, SecureMessagePayloadMode.PENDING,
        )
        val account = room.account.uuid
        val registry = registeredRegistry(account)
        val store = RuntimeSecureContentStore(context, registry)
        val index = eu.siacs.conversations.storage.secure.DatabaseSecureMessageSearchIndex(databaseBackend)
        var macCalls = 0
        var wakes = 0
        val failingCodec = eu.siacs.conversations.storage.secure.SecureMessageSearchIndexCodec { _, _ ->
            macCalls++
            throw IOException("test search MAC failure")
        }
        val coordinator = DatabaseSecureMessagePayloadCoordinator(store, databaseBackend,
            eu.siacs.conversations.storage.secure.SecureMessageSearchCoordinator(failingCodec, index),
            Runnable { wakes++; throw IllegalStateException("test wake failure") })
        val message = mamReplay(room, "initial protected text").also { it.serverMsgId = freshId("initial") }
        val reference = SecureMessageTextRepository(coordinator, databaseBackend).publishInitial(message)
        assertEquals(0, macCalls)
        assertEquals(1, wakes)
        assertEquals(SecureMessagePayloadMode.PROTECTED, databaseBackend.getSecureMessagePayloadMode(account, message.uuid))
        assertEquals(reference, databaseBackend.findSecureMessagePayloadReference(account, message.uuid))
        assertTrue(databaseBackend.getSecureMessagePayloadPublications(account, message.uuid).isEmpty())
        assertEquals("initial protected text", message.body)
        assertEquals(listOf(reference), index.findUnindexedProtectedPayloads(account, 4, ""))
        val failed = coordinator.repairSearchIndexBatch(account, 4)
        assertEquals(1, failed.failed)
        assertTrue(failed.retry)
        assertTrue(macCalls > 0)
        assertEquals(listOf(reference), index.findUnindexedProtectedPayloads(account, 4, ""))

        databaseBackend.close()
        databaseBackend = DatabaseBackendImpl(context, DATABASE_PASSWORD)
        val reopenedIndex = eu.siacs.conversations.storage.secure.DatabaseSecureMessageSearchIndex(databaseBackend)
        val codec = eu.siacs.conversations.storage.secure.SecureMessageSearchIndexCodec { _, input ->
            java.security.MessageDigest.getInstance("SHA-256").digest(input)
        }
        val restarted = DatabaseSecureMessagePayloadCoordinator(
            RuntimeSecureContentStore(context, registry), databaseBackend,
            eu.siacs.conversations.storage.secure.SecureMessageSearchCoordinator(codec, reopenedIndex))
        assertEquals(1, restarted.repairSearchIndexBatch(account, 4).repaired)
        assertTrue(reopenedIndex.findUnindexedProtectedPayloads(account, 4, "").isEmpty())
    }

    @Test
    fun initialPublicationContinuesWhileEarlierSearchRepairIsBlocked() {
        val (room, _, _) = mamOriginal(
            SecureMessagePayloadPublicationPhase.PREPARED, SecureMessagePayloadMode.PENDING,
        )
        val account = room.account.uuid
        val store = RuntimeSecureContentStore(context, registeredRegistry(account))
        val index = eu.siacs.conversations.storage.secure.DatabaseSecureMessageSearchIndex(databaseBackend)
        val entered = java.util.concurrent.CountDownLatch(1)
        val resume = java.util.concurrent.CountDownLatch(1)
        val codec = eu.siacs.conversations.storage.secure.SecureMessageSearchIndexCodec { _, input ->
            entered.countDown()
            assertTrue(resume.await(15, java.util.concurrent.TimeUnit.SECONDS))
            java.security.MessageDigest.getInstance("SHA-256").digest(input)
        }
        val coordinator = DatabaseSecureMessagePayloadCoordinator(store, databaseBackend,
            eu.siacs.conversations.storage.secure.SecureMessageSearchCoordinator(codec, index))
        val repository = SecureMessageTextRepository(coordinator, databaseBackend)
        val first = mamReplay(room, "first text").also { it.serverMsgId = freshId("initial") }
        val firstReference = repository.publishInitial(first)
        val workers = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val repair = workers.submit<eu.siacs.conversations.storage.secure.SecureMessageSearchRepairResult> {
                coordinator.repairSearchIndexBatch(account, 4)
            }
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val second = mamReplay(room, "second text").also { it.serverMsgId = freshId("initial") }
            val publish = workers.submit<eu.siacs.conversations.storage.secure.SecureMessagePayloadReference> {
                repository.publishInitial(second)
            }
            val secondReference = publish.get(10, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals("second text", second.body)
            assertTrue(databaseBackend.getSecureMessagePayloadPublications(account, second.uuid).isEmpty())
            assertEquals(setOf(firstReference, secondReference), index.findUnindexedProtectedPayloads(account, 4, "").toSet())
            resume.countDown()
            assertEquals(1, repair.get(10, java.util.concurrent.TimeUnit.SECONDS).repaired)
            assertEquals(1, coordinator.repairSearchIndexBatch(account, 4).repaired)
            assertTrue(index.findUnindexedProtectedPayloads(account, 4, "").isEmpty())
        } finally {
            resume.countDown()
            workers.shutdownNow()
        }
    }

    @Test
    fun mamOriginalRecoveryFinalizesBeforeSearchRepair() {
        val (room, row, journal) = mamOriginal(
            SecureMessagePayloadPublicationPhase.STORE_COMMITTED, SecureMessagePayloadMode.PENDING,
        )
        val account = room.account.uuid
        val store = RuntimeSecureContentStore(context, registeredRegistry(account))
        publishStoreObject(store, account, row.uuid, journal.contentId, "historical".toByteArray())
        val index = eu.siacs.conversations.storage.secure.DatabaseSecureMessageSearchIndex(databaseBackend)
        var macCalls = 0
        var wakes = 0
        val codec = eu.siacs.conversations.storage.secure.SecureMessageSearchIndexCodec { _, _ ->
            macCalls++
            throw IOException("test search MAC failure")
        }
        val coordinator = DatabaseSecureMessagePayloadCoordinator(store, databaseBackend,
            eu.siacs.conversations.storage.secure.SecureMessageSearchCoordinator(codec, index),
            Runnable { wakes++ })
        val repo = SecureMessageTextRepository(coordinator, databaseBackend)
        assertEquals(Reason.SCS_REPLAY_MISMATCH, repo.retryInitialFromMam(mamReplay(room, "wrong"), row.uuid))
        assertEquals(0, wakes)
        val replay = mamReplay(room)
        assertNull(repo.retryInitialFromMam(replay, row.uuid))
        assertEquals(0, macCalls)
        assertEquals(1, wakes)
        assertEquals("historical", replay.body)
        assertTrue(databaseBackend.getSecureMessagePayloadPublications(account, row.uuid).isEmpty())
        val reference = requireNotNull(databaseBackend.findSecureMessagePayloadReference(account, row.uuid))
        assertEquals(journal.contentId, reference.contentId)
        assertEquals(listOf(reference), index.findUnindexedProtectedPayloads(account, 4, ""))
    }

    @Test
    fun interruptedInitialPublicationRecoversWithoutDerivingSearchTerms() {
        val (room, row, journal) = mamOriginal(
            SecureMessagePayloadPublicationPhase.STORE_COMMITTED, SecureMessagePayloadMode.PENDING,
        )
        val account = room.account.uuid
        val store = RuntimeSecureContentStore(context, registeredRegistry(account))
        publishStoreObject(store, account, row.uuid, journal.contentId, "historical".toByteArray())
        val index = eu.siacs.conversations.storage.secure.DatabaseSecureMessageSearchIndex(databaseBackend)
        var wakes = 0
        var macCalls = 0
        val codec = eu.siacs.conversations.storage.secure.SecureMessageSearchIndexCodec { _, _ ->
            macCalls++
            throw IOException("test search MAC failure")
        }
        val coordinator = DatabaseSecureMessagePayloadCoordinator(store, databaseBackend,
            eu.siacs.conversations.storage.secure.SecureMessageSearchCoordinator(codec, index),
            Runnable { wakes++ })
        coordinator.recoverInterruptedPublications()
        assertEquals(0, macCalls)
        assertEquals(1, wakes)
        assertEquals(SecureMessagePayloadMode.PROTECTED, databaseBackend.getSecureMessagePayloadMode(account, row.uuid))
        assertTrue(databaseBackend.getSecureMessagePayloadPublications(account, row.uuid).isEmpty())
        val reference = requireNotNull(databaseBackend.findSecureMessagePayloadReference(account, row.uuid))
        assertEquals(journal.contentId, reference.contentId)
        assertEquals(listOf(reference), index.findUnindexedProtectedPayloads(account, 4, ""))
    }

    @Test
    fun deferredIndexDebtForRetainedDisabledAccountRemainsLocallyRepairable() {
        val (room, _, _) = mamOriginal(
            SecureMessagePayloadPublicationPhase.PREPARED, SecureMessagePayloadMode.PENDING,
        )
        val account = room.account.uuid
        val store = RuntimeSecureContentStore(context, registeredRegistry(account))
        val index = eu.siacs.conversations.storage.secure.DatabaseSecureMessageSearchIndex(databaseBackend)
        val codec = eu.siacs.conversations.storage.secure.SecureMessageSearchIndexCodec { _, input ->
            java.security.MessageDigest.getInstance("SHA-256").digest(input)
        }
        val coordinator = DatabaseSecureMessagePayloadCoordinator(store, databaseBackend,
            eu.siacs.conversations.storage.secure.SecureMessageSearchCoordinator(codec, index))
        val message = mamReplay(room, "locally searchable").also { it.serverMsgId = freshId("initial") }
        val reference = SecureMessageTextRepository(coordinator, databaseBackend).publishInitial(message)
        room.account.setOption(Account.OPTION_DISABLED, true)
        assertFalse(room.account.isConnectionEnabled)
        assertEquals(listOf(reference), index.findUnindexedProtectedPayloads(account, 4, ""))
        assertEquals(1, coordinator.repairSearchIndexBatch(account, 4).repaired)
        val actual = mutableSetOf<String>()
        databaseBackend.readableDatabase.rawQuery(
            "SELECT token_digest FROM secure_message_search_v1 WHERE account_uuid=? AND message_uuid=?",
            arrayOf(account, message.uuid),
        ).use { while (it.moveToNext()) actual += it.getString(0) }
        assertEquals(codec.indexTerms(account, "locally searchable"), actual)
    }

    @Test
    fun deferredIndexRevocationDuringHmacLeavesDebtUntilPublicationAdmissionRestored() {
        val (room, _, _) = mamOriginal(
            SecureMessagePayloadPublicationPhase.PREPARED, SecureMessagePayloadMode.PENDING,
        )
        val account = room.account.uuid
        val store = RuntimeSecureContentStore(context, registeredRegistry(account))
        val index = eu.siacs.conversations.storage.secure.DatabaseSecureMessageSearchIndex(databaseBackend)
        val runtime = eu.siacs.conversations.security.cryptolock.SecureContentCryptoSessionRuntimeV1
        val entered = java.util.concurrent.CountDownLatch(1)
        val resume = java.util.concurrent.CountDownLatch(1)
        val blockOnce = java.util.concurrent.atomic.AtomicBoolean(true)
        val codec = eu.siacs.conversations.storage.secure.SecureMessageSearchIndexCodec { _, input ->
            if (blockOnce.compareAndSet(true, false)) {
                entered.countDown()
                assertTrue(resume.await(15, java.util.concurrent.TimeUnit.SECONDS))
            }
            java.security.MessageDigest.getInstance("SHA-256").digest(input)
        }
        val coordinator = DatabaseSecureMessagePayloadCoordinator(store, databaseBackend,
            eu.siacs.conversations.storage.secure.SecureMessageSearchCoordinator(codec, index))
        val message = mamReplay(room, "protected debt").also { it.serverMsgId = freshId("initial") }
        val reference = SecureMessageTextRepository(coordinator, databaseBackend).publishInitial(message)
        val workers = java.util.concurrent.Executors.newSingleThreadExecutor()
        val available = java.util.concurrent.atomic.AtomicInteger()
        val listener = Runnable { available.incrementAndGet() }
        runtime.addPublicationAvailabilityListener(listener)
        try {
            val before = runtime.presentationGeneration()
            assertTrue(runtime.permitsPublicationGeneration(before))
            val pending = workers.submit<eu.siacs.conversations.storage.secure.SecureMessageSearchRepairResult> {
                coordinator.repairSearchIndexBatch(account, 4)
            }
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            runtime.invalidatePresentationForPrivacy()
            resume.countDown()
            val revoked = pending.get(10, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals(0, revoked.repaired)
            assertEquals(1, revoked.rejected)
            assertEquals(listOf(reference), index.findUnindexedProtectedPayloads(account, 4, ""))
            assertEquals(0, coordinator.repairSearchIndexBatch(account, 4).selected)
            runtime.onPublicationPrivacyRestored()
            assertEquals(1, available.get())
            assertFalse(runtime.permitsPublicationGeneration(before))
            assertEquals(1, coordinator.repairSearchIndexBatch(account, 4).repaired)
            assertTrue(index.findUnindexedProtectedPayloads(account, 4, "").isEmpty())
        } finally {
            resume.countDown()
            workers.shutdownNow()
            runtime.removePublicationAvailabilityListener(listener)
            if (!runtime.permitsPublicationGeneration(runtime.presentationGeneration())) {
                runtime.onPublicationPrivacyRestored()
            }
        }
    }

    @Test
    fun heldSearchSqlTransactionAndNewPublicationBothFinishWithoutLostDebt() {
        val (room, _, _) = mamOriginal(
            SecureMessagePayloadPublicationPhase.PREPARED, SecureMessagePayloadMode.PENDING,
        )
        val account = room.account.uuid
        val store = RuntimeSecureContentStore(context, registeredRegistry(account))
        val index = eu.siacs.conversations.storage.secure.DatabaseSecureMessageSearchIndex(databaseBackend)
        val codec = eu.siacs.conversations.storage.secure.SecureMessageSearchIndexCodec { _, input ->
            java.security.MessageDigest.getInstance("SHA-256").digest(input)
        }
        val coordinator = DatabaseSecureMessagePayloadCoordinator(store, databaseBackend,
            eu.siacs.conversations.storage.secure.SecureMessageSearchCoordinator(codec, index))
        val repository = SecureMessageTextRepository(coordinator, databaseBackend)
        val first = mamReplay(room, "first sql text").also { it.serverMsgId = freshId("initial") }
        val firstReference = repository.publishInitial(first)
        val terms = codec.indexTerms(account, "first sql text")
        val entered = java.util.concurrent.CountDownLatch(1)
        val resume = java.util.concurrent.CountDownLatch(1)
        val metadataEntered = java.util.concurrent.CountDownLatch(1)
        val metadataReturned = java.util.concurrent.CountDownLatch(1)
        val realDb = databaseBackend
        val competingDb = object : DatabaseBackend by realDb {
            override fun createProtectedTextMessage(message: Message, accountUuid: String): Boolean {
                metadataEntered.countDown()
                return try {
                    realDb.createProtectedTextMessage(message, accountUuid)
                } finally {
                    metadataReturned.countDown()
                }
            }
        }
        val competingRepository = SecureMessageTextRepository(coordinator, competingDb)
        val workers = java.util.concurrent.Executors.newFixedThreadPool(2)
        val runtime = eu.siacs.conversations.security.cryptolock.SecureContentCryptoSessionRuntimeV1
        val generation = runtime.presentationGeneration()
        val admission = java.util.function.BooleanSupplier { runtime.permitsPublicationGeneration(generation) }
        try {
            // Hold the real SQLCipher writer transaction after token insertion, before final admission.
            val repair = workers.submit<Boolean> {
                index.publishMissingIndex(firstReference, room.uuid, terms, admission,
                    java.util.function.BooleanSupplier {
                        entered.countDown()
                        assertTrue(resume.await(15, java.util.concurrent.TimeUnit.SECONDS))
                        runtime.tryAdmitSearchIndexCommit(generation)
                    })
            }
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val second = mamReplay(room, "second sql text").also { it.serverMsgId = freshId("initial") }
            val publish = workers.submit<eu.siacs.conversations.storage.secure.SecureMessagePayloadReference> {
                competingRepository.publishInitial(second)
            }
            assertTrue(metadataEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            // Force overlap at the metadata writer. SQL serialization is allowed; observe
            // contention without assuming a device-specific latency or SQLCipher lock timing.
            val metadataCompletedWhileHeld = metadataReturned.await(150, java.util.concurrent.TimeUnit.MILLISECONDS)
            android.util.Log.d("SecureSearchRepairTest", "metadata_completed_while_index_transaction_held=" +
                metadataCompletedWhileHeld)
            resume.countDown()
            assertTrue(repair.get(15, java.util.concurrent.TimeUnit.SECONDS))
            val secondReference = publish.get(15, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals(secondReference, databaseBackend.findSecureMessagePayloadReference(account, second.uuid))
            assertTrue(databaseBackend.getSecureMessagePayloadPublications(account, second.uuid).isEmpty())
            assertEquals("second sql text", second.body)
            assertEquals(listOf(secondReference), index.findUnindexedProtectedPayloads(account, 4, ""))
            assertEquals(1, coordinator.repairSearchIndexBatch(account, 4).repaired)
            assertTrue(index.findUnindexedProtectedPayloads(account, 4, "").isEmpty())
        } finally {
            resume.countDown()
            workers.shutdownNow()
        }
    }

    @Test
    fun repairIndexRequiresExactMissingLiveRevisionAndRollsBackOnRevocation() {
        val (room, row, journal) = mamOriginal(
            SecureMessagePayloadPublicationPhase.MESSAGE_LINKED, SecureMessagePayloadMode.PROTECTED,
        )
        val account = room.account.uuid
        val reference = eu.siacs.conversations.storage.secure.SecureMessagePayloadReference(
            account, row.uuid, journal.contentId,
        )
        val index = eu.siacs.conversations.storage.secure.DatabaseSecureMessageSearchIndex(databaseBackend)
        val codec = eu.siacs.conversations.storage.secure.SecureMessageSearchIndexCodec { _, input ->
            java.security.MessageDigest.getInstance("SHA-256").digest(input)
        }
        val terms = codec.indexTerms(account, "alpha bravo")
        val admit = java.util.function.BooleanSupplier { true }
        val db = databaseBackend.writableDatabase
        fun count(): Int = db.rawQuery(
            "SELECT count(*) FROM secure_message_search_v1 WHERE account_uuid=? AND message_uuid=?",
            arrayOf(account, row.uuid),
        ).use { assertTrue(it.moveToFirst()); it.getInt(0) }
        assertTrue(databaseBackend.linkSecureMessagePayloadReference(reference))
        assertFalse(index.publishMissingIndex(reference, room.uuid, terms, admit, admit)) // active publication
        assertTrue(databaseBackend.deleteSecureMessagePayloadPublication(journal.publicationId))
        assertEquals(listOf(reference), index.findUnindexedProtectedPayloads(account, 8, ""))
        assertFalse(index.publishMissingIndex(reference.copy(contentId = freshId("wrong")), room.uuid, terms, admit, admit))
        assertFalse(index.publishMissingIndex(reference, freshId("wrong-room"), terms, admit, admit))
        for (flag in listOf("deleted", "moderated", "retracted")) {
            db.execSQL("UPDATE messages SET $flag=1 WHERE uuid=?", arrayOf(row.uuid))
            assertTrue(index.findUnindexedProtectedPayloads(account, 8, "").isEmpty())
            assertFalse(index.publishMissingIndex(reference, room.uuid, terms, admit, admit))
            db.execSQL("UPDATE messages SET $flag=0 WHERE uuid=?", arrayOf(row.uuid))
        }
        val retirement = SecureMessagePayloadRetirementRecord(
            freshId("retire"), account, row.uuid, reference.contentId, reference.namespace,
            SecureMessagePayloadRetirementPhase.PREPARED, 1L, 1L,
        )
        assertTrue(databaseBackend.createSecureMessagePayloadRetirement(retirement))
        assertFalse(index.publishMissingIndex(reference, room.uuid, terms, admit, admit))
        assertTrue(index.findUnindexedProtectedPayloads(account, 8, "").isEmpty())
        assertTrue(databaseBackend.deleteSecureMessagePayloadRetirement(retirement.retirementId))
        var checks = 0
        assertTrue(runCatching {
            index.publishMissingIndex(reference, room.uuid, terms, java.util.function.BooleanSupplier { ++checks <= 3 }, admit)
        }.exceptionOrNull() is java.util.concurrent.CancellationException)
        assertEquals(0, count()) // revoked after first token, whole transaction rolled back
        // Revocation at the final decision rolls back ALL tokens, not only the last insert.
        var finalAdmissionChecks = 0
        assertTrue(runCatching {
            index.publishMissingIndex(reference, room.uuid, terms, admit,
                java.util.function.BooleanSupplier { finalAdmissionChecks++; false })
        }.exceptionOrNull() is java.util.concurrent.CancellationException)
        assertEquals(1, finalAdmissionChecks)
        assertEquals(0, count())
        // A VERIFIED retraction may be durable before its row flags have been scrubbed.
        db.execSQL("INSERT INTO message_retraction(account_uuid,conversation_uuid,retraction_request_id," +
            "target_room_stanza_id,target_message_uuid,sender_full_jid,event_time,state) VALUES(?,?,?,?,?,?,?,?)",
            arrayOf(account, room.uuid, "verified-test", "test-sid", row.uuid, "room@example/peer", 1, 1))
        assertFalse(index.publishMissingIndex(reference, room.uuid, terms, admit, admit))
        assertTrue(index.findUnindexedProtectedPayloads(account, 8, "").isEmpty())
        db.execSQL("DELETE FROM message_retraction WHERE account_uuid=? AND retraction_request_id=?",
            arrayOf(account, "verified-test"))
        val failingToken = terms.last()
        db.execSQL("CREATE TRIGGER test_search_rollback BEFORE INSERT ON secure_message_search_v1 " +
            "WHEN NEW.token_digest='$failingToken' BEGIN SELECT RAISE(ABORT,'test rollback'); END")
        try {
            assertTrue(runCatching { index.publishMissingIndex(reference, room.uuid, terms, admit, admit) }.isFailure)
            assertEquals(0, count())
        } finally {
            db.execSQL("DROP TRIGGER test_search_rollback")
        }
        assertTrue(index.publishMissingIndex(reference, room.uuid, terms, admit, admit))
        assertEquals(terms.size, count())
        assertFalse(index.publishMissingIndex(reference, room.uuid, codec.indexTerms(account, "other"), admit, admit))
        assertEquals(terms.size, count())
        val replacement = reference.copy(contentId = freshId("replacement"))
        assertTrue(databaseBackend.replaceSecureMessagePayloadReference(reference, replacement))
        index.deleteMessage(account, row.uuid)
        assertFalse(index.publishMissingIndex(reference, room.uuid, terms, admit, admit))
        assertEquals(0, count())
        assertEquals(listOf(replacement), index.findUnindexedProtectedPayloads(account, 8, ""))
    }

    @Test
    fun repairHmacDoesNotOwnCoordinatorOrPublicationGateAndRejectsRetiredRevision() {
        val (room, row, journal) = mamOriginal(
            SecureMessagePayloadPublicationPhase.MESSAGE_LINKED, SecureMessagePayloadMode.PROTECTED,
        )
        val account = room.account.uuid
        val reference = eu.siacs.conversations.storage.secure.SecureMessagePayloadReference(
            account, row.uuid, journal.contentId,
        )
        val store = RuntimeSecureContentStore(context, registeredRegistry(account))
        publishStoreObject(store, account, row.uuid, journal.contentId, "alpha bravo".toByteArray())
        assertTrue(databaseBackend.linkSecureMessagePayloadReference(reference))
        assertTrue(databaseBackend.deleteSecureMessagePayloadPublication(journal.publicationId))
        val gate = Any()
        val entered = java.util.concurrent.CountDownLatch(1)
        val resume = java.util.concurrent.CountDownLatch(1)
        val index = eu.siacs.conversations.storage.secure.DatabaseSecureMessageSearchIndex(databaseBackend)
        lateinit var coordinator: DatabaseSecureMessagePayloadCoordinator
        val codec = eu.siacs.conversations.storage.secure.SecureMessageSearchIndexCodec { _, input ->
            assertFalse(Thread.holdsLock(coordinator))
            assertFalse(Thread.holdsLock(gate))
            entered.countDown()
            assertTrue(resume.await(5, java.util.concurrent.TimeUnit.SECONDS))
            java.security.MessageDigest.getInstance("SHA-256").digest(input)
        }
        coordinator = DatabaseSecureMessagePayloadCoordinator(store, databaseBackend,
            eu.siacs.conversations.storage.secure.SecureMessageSearchCoordinator(codec, index))
        val workers = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val repair = workers.submit<eu.siacs.conversations.storage.secure.SecureMessageSearchRepairResult> {
                coordinator.repairSearchIndexBatch(account, 4, java.util.function.BooleanSupplier { true }, gate)
            }
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val retire = workers.submit<Boolean> {
                synchronized(gate) {
                    synchronized(coordinator) {
                        databaseBackend.createSecureMessagePayloadRetirement(SecureMessagePayloadRetirementRecord(
                            freshId("retire"), account, row.uuid, reference.contentId, reference.namespace,
                            SecureMessagePayloadRetirementPhase.PREPARED, 1L, 1L,
                        ))
                    }
                }
            }
            assertTrue(retire.get(5, java.util.concurrent.TimeUnit.SECONDS))
            resume.countDown()
            val result = repair.get(5, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals(0, result.repaired)
            assertEquals(1, result.rejected)
            databaseBackend.writableDatabase.rawQuery(
                "SELECT count(*) FROM secure_message_search_v1 WHERE account_uuid=? AND message_uuid=?",
                arrayOf(account, row.uuid),
            ).use { assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(0)) }
        } finally {
            resume.countDown()
            workers.shutdownNow()
        }
    }

    @Test
    fun delayedRepairCannotReplaceSynchronousNewRevisionAndFailureDebtRemains() {
        val (room, row, journal) = mamOriginal(
            SecureMessagePayloadPublicationPhase.MESSAGE_LINKED, SecureMessagePayloadMode.PROTECTED,
        )
        val account = room.account.uuid
        val reference = eu.siacs.conversations.storage.secure.SecureMessagePayloadReference(
            account, row.uuid, journal.contentId,
        )
        val store = RuntimeSecureContentStore(context, registeredRegistry(account))
        publishStoreObject(store, account, row.uuid, reference.contentId, "old text".toByteArray())
        assertTrue(databaseBackend.linkSecureMessagePayloadReference(reference))
        assertTrue(databaseBackend.deleteSecureMessagePayloadPublication(journal.publicationId))
        databaseBackend.writableDatabase.execSQL("UPDATE messages SET remoteMsgId='client' WHERE uuid=?", arrayOf(row.uuid))
        val index = eu.siacs.conversations.storage.secure.DatabaseSecureMessageSearchIndex(databaseBackend)
        val gate = Any()
        val entered = java.util.concurrent.CountDownLatch(1)
        val resume = java.util.concurrent.CountDownLatch(1)
        val blockOnce = java.util.concurrent.atomic.AtomicBoolean(true)
        val codec = eu.siacs.conversations.storage.secure.SecureMessageSearchIndexCodec { _, input ->
            if (blockOnce.compareAndSet(true, false)) {
                entered.countDown()
                assertTrue(resume.await(5, java.util.concurrent.TimeUnit.SECONDS))
            }
            java.security.MessageDigest.getInstance("SHA-256").digest(input)
        }
        val search = eu.siacs.conversations.storage.secure.SecureMessageSearchCoordinator(codec, index)
        val coordinator = DatabaseSecureMessagePayloadCoordinator(store, databaseBackend, search)
        val workers = java.util.concurrent.Executors.newFixedThreadPool(2)
        val allow = java.util.function.BooleanSupplier { true }
        val repository = SecureMessageTextRepository(coordinator, databaseBackend)
        try {
            val repair = workers.submit<eu.siacs.conversations.storage.secure.SecureMessageSearchRepairResult> {
                coordinator.repairSearchIndexBatch(account, 4, allow, gate)
            }
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            // Exercise the real synchronous publication path while the repair HMAC is paused.
            val replacement = workers.submit<eu.siacs.conversations.storage.secure.SecureMessagePayloadReference> {
                val other = mamReplay(room, "independent new message").also {
                    it.serverMsgId = "independent-archive"
                }
                repository.publishInitial(other)
                // Isolate unrelated search-index debt from this one-row test.
                search.replaceMessage(account, other.uuid, "independent new message")
                val target = databaseBackend.getMessagesByLocalUuids(room, listOf(row.uuid)).single()
                target.secureMessagePayloadMode = SecureMessagePayloadMode.PROTECTED
                target.body = "new text"
                assertEquals(IncomingMucEditResult.ACCEPTED,
                    target.prepareIncomingCorrection("edit-client", null, 0, "room/edit-one", false))
                repository.replaceIncomingMuc(target, reference, "client", null) { true }
            }.get(5, java.util.concurrent.TimeUnit.SECONDS)
            assertFalse(reference.contentId == replacement.contentId)
            resume.countDown()
            val stale = repair.get(5, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals(0, stale.repaired)
            assertEquals(1, stale.rejected)
            val actual = mutableSetOf<String>()
            databaseBackend.writableDatabase.rawQuery(
                "SELECT token_digest FROM secure_message_search_v1 WHERE account_uuid=? AND message_uuid=?",
                arrayOf(account, row.uuid),
            ).use { while (it.moveToNext()) actual += it.getString(0) }
            assertEquals(codec.indexTerms(account, "new text"), actual)
            // A failing final page must request backoff; a new coordinator can recover durable debt.
            index.deleteMessage(account, row.uuid)
            val failing = DatabaseSecureMessagePayloadCoordinator(store, databaseBackend,
                eu.siacs.conversations.storage.secure.SecureMessageSearchCoordinator(
                    eu.siacs.conversations.storage.secure.SecureMessageSearchIndexCodec { _, _ ->
                        throw IOException("test failure")
                    }, index))
            val failed = failing.repairSearchIndexBatch(account, 4, allow, gate)
            assertEquals(1, failed.failed)
            assertFalse(failed.more)
            assertTrue(failed.retry)
            // A full failing page advances the cursor, but the following empty page
            // still discovers the missing durable row from the beginning of the sweep.
            val first = failing.repairSearchIndexBatch(account, 1, allow, gate)
            assertEquals(1, first.failed)
            assertTrue(first.more)
            val empty = failing.repairSearchIndexBatch(account, 1, allow, gate)
            assertEquals(0, empty.selected)
            assertFalse(empty.more)
            assertTrue(empty.retry)
            databaseBackend.close()
            databaseBackend = DatabaseBackendImpl(context, DATABASE_PASSWORD)
            val reopenedIndex = eu.siacs.conversations.storage.secure.DatabaseSecureMessageSearchIndex(databaseBackend)
            val reopenedStore = RuntimeSecureContentStore(context, registeredRegistry(account))
            val restarted = DatabaseSecureMessagePayloadCoordinator(reopenedStore, databaseBackend,
                eu.siacs.conversations.storage.secure.SecureMessageSearchCoordinator(codec, reopenedIndex))
            assertEquals(1, restarted.repairSearchIndexBatch(account, 4, allow, gate).repaired)
            assertTrue(reopenedIndex.findUnindexedProtectedPayloads(account, 4, "").isEmpty())
        } finally {
            resume.countDown()
            workers.shutdownNow()
        }
    }

    @Test
    fun unexpectedStoredTextIsUnavailableOnBothReadPathsAndSurvivesMetadataUpdate() {
        val (room, _, _) = mamOriginal(
            SecureMessagePayloadPublicationPhase.PREPARED, SecureMessagePayloadMode.PENDING,
        )
        val legacy = mamReplay(room).also {
            it.serverMsgId = "unexpected-legacy"
        }
        val originalBody = legacy.body
        databaseBackend.writableDatabase.insertOrThrow(Message.TABLENAME, null, legacy.contentValues)

        val restored = databaseBackend.getMessageWithServerMsgId(room, "unexpected-legacy")
        val detached = databaseBackend.getMessagesByLocalUuids(room, listOf(legacy.uuid)).single()
        for (message in listOf(restored, detached)) {
            assertEquals(SecureMessagePayloadMode.UNAVAILABLE, message.secureMessagePayloadMode)
            assertEquals("", message.body)
            assertNull(message.bodyForSecurePublication)
            databaseBackend.loadSecureMessagePayloadModes(room.account.uuid, listOf(message))
            assertEquals(SecureMessagePayloadMode.UNAVAILABLE, message.secureMessagePayloadMode)
        }
        assertTrue(databaseBackend.updateMessage(restored, true))
        databaseBackend.readableDatabase.query(
            Message.TABLENAME,
            arrayOf(Message.BODY),
            Message.UUID + "=?",
            arrayOf(legacy.uuid),
            null, null, null,
        ).use {
            assertTrue(it.moveToFirst())
            assertEquals(originalBody, it.getString(0))
        }
        assertNull(databaseBackend.getSecureMessagePayloadMode(room.account.uuid, legacy.uuid))
    }

    @Test
    fun oobAndDownloadableMetadataSurviveWriteAndBothCursorReaders() {
        val (room, _, _) = mamOriginal(
            SecureMessagePayloadPublicationPhase.PREPARED, SecureMessagePayloadMode.PENDING,
        )
        val service = object : XmppConnectionService() {
            init { attachBaseContext(this@SecureMessagePayloadDatabaseInstrumentationTest.context) }
        }.also { it.databaseBackend = databaseBackend }
        val url = "https://example.test/oob"
        val oobBody = "$url|4096"
        val downloadable = "https://example.test/download#" + "a0".repeat(44)
        val written = buildList {
            for (type in listOf(Message.TYPE_TEXT, Message.TYPE_PRIVATE)) {
                for ((body, oob) in listOf(oobBody to true, downloadable to false)) {
                    val message = mamReplay(room, body).also {
                        it.type = type
                        it.setOob(oob)
                        it.serverMsgId = freshId("attachment")
                    }
                    assertFalse(XmppConnectionService.isProtectedTextCandidate(message))
                    assertTrue(service.persistIncomingMamMessage(message))
                    assertNull(databaseBackend.getSecureMessagePayloadMode(room.account.uuid, message.uuid))
                    add(Triple(message, body, oob))
                }
            }
        }

        reopenDatabase()
        for ((writtenMessage, body, oob) in written) {
            for (restored in readThroughBothCursors(room, writtenMessage)) {
                assertEquals(writtenMessage.type, restored.type)
                assertEquals(oob, restored.isOOb())
                assertEquals(body, restored.body)
                assertEquals(!oob, restored.treatAsDownloadable())
                if (oob) {
                    assertEquals(url, restored.fileParams.url)
                    assertEquals(4096L, restored.fileParams.getSize())
                }
                assertFalse(XmppConnectionService.isProtectedTextCandidate(restored))
                databaseBackend.loadSecureMessagePayloadModes(room.account.uuid, listOf(restored))
                assertNull(restored.secureMessagePayloadMode)
                assertEquals(body, restored.body)
            }
        }
    }

    @Test
    fun protectedTextReopensWithoutFallbackEvenWithAttachmentShapedSqlBody() {
        val (room, _, _) = mamOriginal(
            SecureMessagePayloadPublicationPhase.PREPARED, SecureMessagePayloadMode.PENDING,
        )
        val accountUuid = room.account.uuid
        val registry = registeredRegistry(accountUuid)
        val repo = SecureMessageTextRepository(
            DatabaseSecureMessagePayloadCoordinator(RuntimeSecureContentStore(context, registry), databaseBackend),
            databaseBackend,
        )
        val plaintext = "https://example.test/ordinary-link"
        val written = listOf(Message.TYPE_TEXT, Message.TYPE_PRIVATE).map { type ->
            mamReplay(room, plaintext).also {
                it.type = type
                it.serverMsgId = freshId("protected")
                assertTrue(XmppConnectionService.isProtectedTextCandidate(it))
                repo.publishInitial(it)
            }
        }
        reopenDatabase()
        val reopenedRepo = SecureMessageTextRepository(
            DatabaseSecureMessagePayloadCoordinator(RuntimeSecureContentStore(context, registry), databaseBackend),
            databaseBackend,
        )
        for (message in written) {
            for (restored in readThroughBothCursors(room, message)) {
                assertEquals("", restored.body)
                databaseBackend.loadSecureMessagePayloadModes(accountUuid, listOf(restored))
                assertEquals(SecureMessagePayloadMode.PROTECTED, restored.secureMessagePayloadMode)
                assertTrue(reopenedRepo.hydrate(restored))
                assertEquals(plaintext, restored.body)
            }
        }

        // Even a conflicting OOB flag or downloadable URL is not presentation authority.
        for ((message, metadata) in written.zip(listOf(
            "https://example.test/stale|64" to 1,
            "https://example.test/stale-download#" + "a0".repeat(44) to 0,
        ))) {
            databaseBackend.writableDatabase.execSQL(
                "UPDATE messages SET body=?,oob=? WHERE uuid=?",
                arrayOf(metadata.first, metadata.second, message.uuid),
            )
            for (restored in readThroughBothCursors(room, message)) {
                assertEquals(SecureMessagePayloadMode.UNAVAILABLE, restored.secureMessagePayloadMode)
                assertEquals("", restored.body)
                assertNull(restored.bodyForSecurePublication)
            }
        }
    }

    private fun reopenDatabase() {
        databaseBackend.close()
        databaseBackend = DatabaseBackendImpl(context, DATABASE_PASSWORD)
    }

    private fun readThroughBothCursors(room: Conversation, written: Message): List<Message> =
        listOf(
            requireNotNull(databaseBackend.getMessageWithServerMsgId(room, written.serverMsgId)),
            databaseBackend.getMessagesByLocalUuids(room, listOf(written.uuid)).single(),
        )

    @Test
    fun legacyPrivateSessionIsRejectedWithoutRewritingItsRow() {
        val (room, _, _) = mamOriginal(
            SecureMessagePayloadPublicationPhase.PREPARED, SecureMessagePayloadMode.PENDING,
        )
        val address = SignalProtocolAddress("peer@example.test", 19)
        val session = ContentValues().apply {
            put(SQLiteAxolotlStore.ACCOUNT, room.account.uuid)
            put(SQLiteAxolotlStore.NAME, address.name)
            put(SQLiteAxolotlStore.DEVICE_ID, address.deviceId)
            put(SQLiteAxolotlStore.KEY, "legacy-session-sentinel")
        }
        databaseBackend.writableDatabase.insertOrThrow(SQLiteAxolotlStore.SESSION_TABLENAME, null, session)
        try {
            databaseBackend.loadSession(room.account, address)
            fail("expected blocked legacy private record")
        } catch (rejected: OmemoSessionVaultException) {
            assertEquals("READ_LEGACY_PRIVATE_RECORD", rejected.reason)
        }
        databaseBackend.readableDatabase.query(
            SQLiteAxolotlStore.SESSION_TABLENAME,
            arrayOf(SQLiteAxolotlStore.KEY),
            SQLiteAxolotlStore.ACCOUNT + "=? AND " + SQLiteAxolotlStore.NAME + "=?",
            arrayOf(room.account.uuid, address.name),
            null, null, null,
        ).use {
            assertTrue(it.moveToFirst())
            assertEquals("legacy-session-sentinel", it.getString(0))
        }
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
            "UPDATE messages SET serverMsgId=NULL, roomStanzaId=?, remoteMsgId=?, read=0, edited=?, mucIdentityUnresolved=1 WHERE uuid=?",
            arrayOf("room-stanza", "client", """[{"edited_id":"edit","server_msg_id":"revision"}]""", row.uuid),
        )
        val historical = databaseBackend.getMessageWithRoomStanzaId(room, "room-stanza")
        assertTrue(databaseBackend.hasUnresolvedMucIdentity(room, row.uuid))
        assertTrue(databaseBackend.linkHistoricalMamIdentity(room, historical, "archive", "room-stanza"))
        assertFalse(databaseBackend.hasUnresolvedMucIdentity(room, row.uuid))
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

    @Test
    fun distinctInsertRechecksIdentityBeforeCreatingAnotherProtectedPayload() {
        val (room, first, journal) = mamOriginal(
            SecureMessagePayloadPublicationPhase.STORE_COMMITTED, SecureMessagePayloadMode.PENDING,
        )
        val account = room.account.uuid
        val store = RuntimeSecureContentStore(context, registeredRegistry(account))
        publishStoreObject(store, account, first.uuid, journal.contentId, "historical".toByteArray())
        val db = databaseBackend.writableDatabase
        db.execSQL("UPDATE messages SET remoteMsgId='client' WHERE uuid=?", arrayOf(first.uuid))
        val repository = SecureMessageTextRepository(
            DatabaseSecureMessagePayloadCoordinator(store, databaseBackend), databaseBackend,
        )
        val same = mamReplay(room).also { it.remoteMsgId = "client" }
        assertNull(repository.retryInitialFromMam(same, first.uuid))
        val firstRef = databaseBackend.findSecureMessagePayloadReference(account, first.uuid)
            ?: error("Missing first protected object")
        val distinct = mamReplay(room).also {
            it.remoteMsgId = "client"
            it.serverMsgId = "second-archive"
            it.roomStanzaId = "second-room-id"
            it.setHistoricalDistinctInsert(MamArchiveIdentity.DistinctInsert("client", null))
        }

        // A weak client-ID match is not proof of identity: a distinct archive event is admitted
        // even when the competing row has no room SID (the SQL-level policy is covered by
        // MamIndependentOriginalSqlTest). Only the authoritative archive/room identity blocks.
        val weakProbe = mamReplay(room).also {
            it.remoteMsgId = "client"
            it.serverMsgId = "probe-archive"
            it.roomStanzaId = "probe-room-id"
            it.setHistoricalDistinctInsert(MamArchiveIdentity.DistinctInsert("client", null))
        }
        assertTrue(databaseBackend.createProtectedTextMessage(weakProbe, account))
        assertEquals(SecureMessagePayloadMode.PENDING, databaseBackend.getSecureMessagePayloadMode(account, weakProbe.uuid))

        db.execSQL("UPDATE messages SET roomStanzaId='first-room-id' WHERE uuid=?", arrayOf(first.uuid))
        val secondRef = repository.publishInitial(distinct)
        assertFalse(firstRef.contentId == secondRef.contentId)
        assertEquals(firstRef, databaseBackend.findSecureMessagePayloadReference(account, first.uuid))
        assertEquals(SecureMessagePayloadMode.PROTECTED, databaseBackend.getSecureMessagePayloadMode(account, distinct.uuid))

        val concurrentReplay = mamReplay(room).also {
            it.remoteMsgId = "client"
            it.serverMsgId = "second-archive"
            it.roomStanzaId = "second-room-id"
            it.setHistoricalDistinctInsert(MamArchiveIdentity.DistinctInsert("client", null))
        }
        assertFalse(databaseBackend.createProtectedTextMessage(concurrentReplay, account))
        assertNull(databaseBackend.getSecureMessagePayloadMode(account, concurrentReplay.uuid))
        assertEquals(distinct.uuid, databaseBackend.getMessageWithServerMsgId(room, "second-archive").uuid)
        db.rawQuery("SELECT body FROM messages WHERE conversationUuid=?", arrayOf(room.uuid)).use { rows ->
            assertEquals(3, rows.count)
            while (rows.moveToNext()) assertEquals("", rows.getString(0))
        }
    }

    @Test
    fun incomingEditChecksTargetAgainAfterStorePreparation() {
        val (room, original, journal) = mamOriginal(
            SecureMessagePayloadPublicationPhase.STORE_COMMITTED, SecureMessagePayloadMode.PENDING,
        )
        val account = room.account.uuid
        val store = RuntimeSecureContentStore(context, registeredRegistry(account))
        publishStoreObject(store, account, original.uuid, journal.contentId, "historical".toByteArray())
        val repo = SecureMessageTextRepository(DatabaseSecureMessagePayloadCoordinator(store, databaseBackend), databaseBackend)
        databaseBackend.writableDatabase.execSQL("UPDATE messages SET remoteMsgId='client' WHERE uuid=?", arrayOf(original.uuid))
        assertNull(repo.retryInitialFromMam(mamReplay(room).also { it.remoteMsgId = "client" }, original.uuid))
        val expected = requireNotNull(databaseBackend.findSecureMessagePayloadReference(account, original.uuid))
        val target = databaseBackend.getMessagesByLocalUuids(room, listOf(original.uuid)).single()
        target.secureMessagePayloadMode = SecureMessagePayloadMode.PROTECTED
        target.body = "replacement"
        assertTrue(target.recordIncomingCorrection("edit", "archive-edit", 1, "sm/replayed-edit"))

        fun reject(admitted: Boolean) {
            assertTrue(runCatching { repo.replaceIncomingMuc(target, expected, "client", null) { admitted } }.isFailure)
            assertEquals(expected, databaseBackend.findSecureMessagePayloadReference(account, original.uuid))
            assertFalse(databaseBackend.getMessagesByLocalUuids(room, listOf(original.uuid)).single().edited())
            databaseBackend.writableDatabase.rawQuery("SELECT count(*) FROM secure_message_payload_publication WHERE message_uuid=?", arrayOf(original.uuid)).use {
                assertTrue(it.moveToFirst())
                assertEquals(0, it.getInt(0))
            }
        }
        databaseBackend.writableDatabase.execSQL("UPDATE messages SET mucIdentityUnresolved=1 WHERE uuid=?", arrayOf(original.uuid))
        reject(true)
        val archived = databaseBackend.getMessagesByLocalUuids(room, listOf(original.uuid)).single()
        assertTrue(databaseBackend.linkHistoricalMamIdentity(room, archived, "archive", "verified-room-id"))
        assertFalse(databaseBackend.hasUnresolvedMucIdentity(room, original.uuid))

        // A crash after Store commit but before the reference swap leaves only a candidate.
        val orphan = journal.copy(publicationId = "incoming-muc/" + UUID.randomUUID(),
            contentId = freshId("candidate"), previousContentId = expected.contentId)
        assertTrue(databaseBackend.createSecureMessagePayloadPublication(orphan))
        publishStoreObject(store, account, original.uuid, orphan.contentId, "interrupted".toByteArray())
        DatabaseSecureMessagePayloadCoordinator(store, databaseBackend).recoverInterruptedPublications()
        assertNull(store.find(account, orphan.contentId))
        assertEquals(expected, databaseBackend.findSecureMessagePayloadReference(account, original.uuid))

        // Each durable suppression flag independently fences an edit selected before it was set.
        for (flag in listOf("deleted", "moderated", "retracted")) {
            databaseBackend.writableDatabase.execSQL("UPDATE messages SET $flag=1 WHERE uuid=?", arrayOf(original.uuid))
            reject(true)
            databaseBackend.writableDatabase.execSQL("UPDATE messages SET $flag=0 WHERE uuid=?", arrayOf(original.uuid))
        }
        reject(false) // Worker from a superseded connection.
        var admissions = 0
        assertTrue(runCatching {
            repo.replaceIncomingMuc(target, expected, "client", null) { ++admissions == 1 }
        }.isFailure)
        assertEquals(2, admissions)
        assertEquals(expected, databaseBackend.findSecureMessagePayloadReference(account, original.uuid))
        assertFalse(databaseBackend.getMessagesByLocalUuids(room, listOf(original.uuid)).single().edited())
        val second = mamReplay(room).also { it.remoteMsgId = "client"; it.serverMsgId = "second" }
        val realDb = databaseBackend
        val competingWriter = java.util.concurrent.Executors.newSingleThreadExecutor()
        val concurrentDb = object : DatabaseBackend by realDb {
            override fun canRetirePublicationObject(
                publication: SecureMessagePayloadPublicationRecord,
                contentId: String,
            ): Boolean = realDb.canRetirePublicationObject(publication, contentId)


            override fun acceptIncomingMucEdit(target: Message, clientId: String, occupantId: String?,
                expected: eu.siacs.conversations.storage.secure.SecureMessagePayloadReference,
                replacement: eu.siacs.conversations.storage.secure.SecureMessagePayloadReference,
                admission: java.util.function.BooleanSupplier,
            ): eu.siacs.conversations.storage.secure.IncomingMucEditResult {
                // SQL publication was called only after the runtime Store committed its candidate.
                assertEquals(SecureContentState.COMMITTED, store.find(account, replacement.contentId)?.state)
                assertTrue(competingWriter.submit<Boolean> { realDb.createMessageForMam(second) }
                    .get(5, java.util.concurrent.TimeUnit.SECONDS))
                return realDb.acceptIncomingMucEdit(target, clientId, occupantId, expected, replacement, admission)
            }
        }
        try {
            val concurrentRepo = SecureMessageTextRepository(
                DatabaseSecureMessagePayloadCoordinator(store, concurrentDb), concurrentDb,
            )
            val rejected = runCatching { concurrentRepo.replaceIncomingMuc(target, expected, "client", null) { true } }
            assertTrue(rejected.exceptionOrNull() is eu.siacs.conversations.storage.secure.IncomingMucEditResult.Rejected)
            assertEquals(expected, realDb.findSecureMessagePayloadReference(account, original.uuid))
            assertFalse(realDb.getMessagesByLocalUuids(room, listOf(original.uuid)).single().edited())
            val remainingPublications =
                realDb.getSecureMessagePayloadPublications(account, original.uuid)
            val cleanupFailures = rejected.exceptionOrNull()?.suppressed
                ?.joinToString("\n") { it.stackTraceToString() } ?: "none"
            assertTrue(
                "Remaining publications=${remainingPublications.size}; cleanup=$cleanupFailures",
                remainingPublications.isEmpty(),
            )
        } finally {
            competingWriter.shutdownNow()
        }
        databaseBackend.writableDatabase.delete("messages", "uuid=?", arrayOf(second.uuid))
        val accepted = repo.replaceIncomingMuc(target, expected, "client", null) { true }
        assertFalse(expected.contentId == accepted.contentId)
        val durable = databaseBackend.getMessagesByLocalUuids(room, listOf(original.uuid)).single()
        assertTrue(durable.containsIncomingCorrection("archive-edit", null))
        assertTrue(durable.containsIncomingCorrection(null, "sm/replayed-edit"))
        assertFalse(durable.containsIncomingCorrection(null, "sm/other-edit"))
    }

    @Test
    fun archivedReplayConfirmsLiveEditWithoutReplacingItsScsObject() {
        val (room, original, journal) = mamOriginal(
            SecureMessagePayloadPublicationPhase.STORE_COMMITTED, SecureMessagePayloadMode.PENDING,
        )
        val account = room.account.uuid
        val store = RuntimeSecureContentStore(context, registeredRegistry(account))
        fun repository() = SecureMessageTextRepository(
            DatabaseSecureMessagePayloadCoordinator(store, databaseBackend), databaseBackend,
        )
        fun head() = databaseBackend.getMessagesByLocalUuids(room, listOf(original.uuid)).single().apply {
            secureMessagePayloadMode = SecureMessagePayloadMode.PROTECTED
        }
        publishStoreObject(store, account, original.uuid, journal.contentId, "historical".toByteArray())
        var repo = repository()
        databaseBackend.writableDatabase.execSQL("UPDATE messages SET remoteMsgId='client' WHERE uuid=?", arrayOf(original.uuid))
        assertNull(repo.retryInitialFromMam(mamReplay(room).also { it.remoteMsgId = "client" }, original.uuid))
        val originalReference = requireNotNull(databaseBackend.findSecureMessagePayloadReference(account, original.uuid))

        val live = head()
        live.body = "live edit"
        assertEquals(IncomingMucEditResult.ACCEPTED,
            live.prepareIncomingCorrection("edit-client", null, 0, "room/edit-one", false))
        val liveReference = repo.replaceIncomingMuc(live, originalReference, "client", null) { true }

        val staleResident = head()
        val staleEditHistory = staleResident.getEditHistory()
        // Without a trusted archive timestamp the archived replay cannot be ordered against the
        // live edit, so it is deferred rather than accepted (no out-of-order overwrite).
        assertEquals(IncomingMucEditResult.STORED_ORDER_UNKNOWN,
            staleResident.prepareIncomingCorrection("edit-client", "z-e1", 10, null, true))
        // The deferred correction must not mutate the stored edit history.
        assertEquals(staleEditHistory, staleResident.getEditHistory())
        assertEquals(IncomingMucEditResult.ARCHIVE_TIME_MISSING,
            head().prepareIncomingCorrection("edit-client", "z-e1", 0, "room/edit-one", true))
        val replay = head()
        assertEquals(IncomingMucEditResult.METADATA_CONFIRMED,
            replay.prepareIncomingCorrection("rewritten-client", "z-e1", 10, "room/edit-one", true))
        val competing = head()
        assertEquals(IncomingMucEditResult.ACCEPTED,
            competing.prepareIncomingCorrection("competing", null, 0, "room/competing", false))
        competing.body = "competing edit"

        for (flag in listOf("deleted", "moderated", "retracted")) {
            databaseBackend.writableDatabase.execSQL("UPDATE messages SET $flag=1 WHERE uuid=?", arrayOf(original.uuid))
            assertEquals(IncomingMucEditResult.AMBIGUOUS_TARGET,
                databaseBackend.verifyIncomingMucEdit(replay, "client", null, liveReference, true) { true })
            databaseBackend.writableDatabase.execSQL("UPDATE messages SET $flag=0 WHERE uuid=?", arrayOf(original.uuid))
        }
        var admissions = 0
        assertEquals(IncomingMucEditResult.STALE_GENERATION,
            databaseBackend.verifyIncomingMucEdit(replay, "client", null, liveReference, true) { ++admissions == 1 })
        assertEquals(2, admissions)
        assertEquals(0L, head().latestCorrectionArchiveTime())
        assertEquals(IncomingMucEditResult.ACCEPTED,
            databaseBackend.verifyIncomingMucEdit(replay, "client", null, liveReference, true) { true })
        assertEquals(liveReference, databaseBackend.findSecureMessagePayloadReference(account, original.uuid))
        assertTrue(databaseBackend.getSecureMessagePayloadPublications(account, original.uuid).isEmpty())
        assertTrue(databaseBackend.updateMessage(staleResident, false))

        val rejected = runCatching { repo.replaceIncomingMuc(competing, liveReference, "client", null) { true } }
        assertEquals(IncomingMucEditResult.REVISION_CHANGED,
            (rejected.exceptionOrNull() as? IncomingMucEditResult.Rejected)?.result)
        assertEquals(liveReference, databaseBackend.findSecureMessagePayloadReference(account, original.uuid))

        databaseBackend.close()
        databaseBackend = DatabaseBackendImpl(context, DATABASE_PASSWORD)
        repo = repository()
        val confirmed = head()
        assertEquals(10L, confirmed.latestCorrectionArchiveTime())
        assertEquals("edit-client", confirmed.editedId)
        assertEquals(IncomingMucEditResult.ALREADY_APPLIED,
            confirmed.prepareIncomingCorrection("rewritten-client", "z-e1", 10, "room/edit-one", true))
        assertEquals(IncomingMucEditResult.EVIDENCE_CONFLICT,
            confirmed.prepareIncomingCorrection("different", "z-e1", 10, "room/different", true))
        assertEquals(IncomingMucEditResult.ARCHIVE_TIME_TIED,
            confirmed.prepareIncomingCorrection("different", "independent", 10, "room/different", true))
        assertEquals(IncomingMucEditResult.SUPERSEDED,
            confirmed.prepareIncomingCorrection("older", "older", 9, "room/older", true))
        assertTrue(repo.hydrate(confirmed))
        assertEquals("live edit", confirmed.body)
        assertEquals(IncomingMucEditResult.ACCEPTED,
            confirmed.prepareIncomingCorrection("newer", "a-e2", 20, "room/edit-two", true))
        confirmed.body = "archived edit"
        val latestReference = repo.replaceIncomingMuc(confirmed, liveReference, "client", null) { true }
        assertFalse(liveReference.contentId == latestReference.contentId)
        assertEquals(IncomingMucEditResult.REVISION_CHANGED,
            databaseBackend.verifyIncomingMucEdit(replay, "client", null, liveReference, true) { true })
        val latest = head()
        assertEquals(20L, latest.latestCorrectionArchiveTime())
        assertTrue(repo.hydrate(latest))
        assertEquals("archived edit", latest.body)
        assertEquals(IncomingMucEditResult.ALREADY_APPLIED,
            latest.prepareIncomingCorrection("edit-client", "z-e1", 10, "room/edit-one", true))
    }

    @Test
    fun olderMamEditDoesNotOverwriteNewerLiveEditWithoutArchiveTime() {
        val (room, original, journal) = mamOriginal(
            SecureMessagePayloadPublicationPhase.STORE_COMMITTED, SecureMessagePayloadMode.PENDING,
        )
        val account = room.account.uuid
        val store = RuntimeSecureContentStore(context, registeredRegistry(account))
        fun repository() = SecureMessageTextRepository(
            DatabaseSecureMessagePayloadCoordinator(store, databaseBackend), databaseBackend,
        )
        fun head() = databaseBackend.getMessagesByLocalUuids(room, listOf(original.uuid)).single().apply {
            secureMessagePayloadMode = SecureMessagePayloadMode.PROTECTED
        }
        publishStoreObject(store, account, original.uuid, journal.contentId, "historical".toByteArray())
        val repo = repository()
        databaseBackend.writableDatabase.execSQL("UPDATE messages SET remoteMsgId='client' WHERE uuid=?", arrayOf(original.uuid))
        assertNull(repo.retryInitialFromMam(mamReplay(room).also { it.remoteMsgId = "client" }, original.uuid))
        val originalReference = requireNotNull(databaseBackend.findSecureMessagePayloadReference(account, original.uuid))

        // A newer live edit arrives first, without a trusted archive timestamp.
        val live = head()
        live.body = "live edit"
        assertEquals(IncomingMucEditResult.ACCEPTED,
            live.prepareIncomingCorrection("edit-client", null, 0, "room/edit-one", false))
        val liveReference = repo.replaceIncomingMuc(live, originalReference, "client", null) { true }

        // An older MAM edit arrives while the live edit still has no trusted archive time. It must
        // be deferred (not accepted) so it cannot overwrite the newer local revision out of order.
        val older = head()
        assertEquals(IncomingMucEditResult.STORED_ORDER_UNKNOWN,
            older.prepareIncomingCorrection("older-client", "older-archive", 5, "room/older", true))

        // The newer live edit's content and SCS reference survive the out-of-order replay.
        assertEquals(liveReference, databaseBackend.findSecureMessagePayloadReference(account, original.uuid))
        val verified = head()
        assertTrue(repo.hydrate(verified))
        assertEquals("live edit", verified.body)
    }

    @Test
    fun liveInsertRechecksUnresolvedPeersAndGenerationInTheRowTransaction() {
        val (room, old, _) = mamOriginal(SecureMessagePayloadPublicationPhase.PREPARED, SecureMessagePayloadMode.PENDING)
        databaseBackend.writableDatabase.execSQL("UPDATE messages SET remoteMsgId='client' WHERE uuid=?", arrayOf(old.uuid))
        fun observation() = mamReplay(room).also {
            it.remoteMsgId = "client"
            it.serverMsgId = "new-room-id"
            it.roomStanzaId = it.serverMsgId
            it.setHistoricalDistinctInsert(MamArchiveIdentity.DistinctInsert("client", null, true) { true })
        }
        val stale = observation()
        var admissions = 0
        stale.setHistoricalDistinctInsert(MamArchiveIdentity.DistinctInsert("client", null, true) { ++admissions == 1 })
        assertFalse(databaseBackend.createProtectedTextMessage(stale, room.account.uuid))
        assertNull(databaseBackend.getSecureMessagePayloadMode(room.account.uuid, stale.uuid))
        val incoming = observation()
        assertTrue(databaseBackend.createProtectedTextMessage(incoming, room.account.uuid))
        databaseBackend.close()
        databaseBackend = DatabaseBackendImpl(context, DATABASE_PASSWORD)
        assertNull(databaseBackend.getMessagesByLocalUuids(room, listOf(old.uuid)).single().roomStanzaId)
        assertTrue(databaseBackend.hasUnresolvedMucPeer(room, incoming, "client", null, null))
        assertFalse(databaseBackend.createProtectedTextMessage(observation(), room.account.uuid))
    }

    @Test
    fun inactiveObservationCannotAcquireAnIdButDoesNotBlockTheProvenOwner() {
        val (room, owner, _) = mamOriginal(
            SecureMessagePayloadPublicationPhase.PREPARED, SecureMessagePayloadMode.PENDING,
        )
        assertTrue(databaseBackend.linkHistoricalMamIdentity(room, owner, "archive", "room-id"))
        val observer = mamReplay(room).also {
            it.counterpart = Jid.of("room@example/conflicting")
            it.roomStanzaId = "room-id"
            it.serverMsgId = "room-id"
            it.setHistoricalDistinctInsert(MamArchiveIdentity.DistinctInsert("distinct-client", null, true) { true })
        }
        assertTrue(databaseBackend.createMessageForMam(observer))
        assertTrue(databaseBackend.hasConflictingMucRoomObservation(room, "room-id", null))
        assertTrue(databaseBackend.hasActiveMucRoomObservation(room, "room-id"))
        val db = databaseBackend.writableDatabase
        db.execSQL("UPDATE messages SET mucIdentityUnresolved=1 WHERE uuid=?", arrayOf(owner.uuid))
        val exact = requireNotNull(databaseBackend.getMessageWithServerMsgId(room, "archive"))
        assertEquals(owner.uuid, exact.uuid)
        assertFalse(databaseBackend.linkHistoricalMamIdentity(room, exact, "archive", "room-id"))
        val liveReplay = mamReplay(room).also {
            it.roomStanzaId = "room-id"
            it.serverMsgId = "room-id"
            it.remoteMsgId = "rewritten-client-id"
            it.setHistoricalDistinctInsert(MamArchiveIdentity.DistinctInsert("rewritten-client-id", null, true) { true })
        }
        assertNull(databaseBackend.findVerifiedLiveMucOwner(room, liveReplay))

        for (flag in listOf("deleted", "moderated", "retracted")) {
            db.execSQL("UPDATE messages SET $flag=1 WHERE uuid=?", arrayOf(observer.uuid))
            assertFalse(databaseBackend.hasActiveMucRoomObservation(room, "room-id"))
            assertTrue(databaseBackend.hasConflictingMucRoomObservation(room, "room-id", null))
            assertNull(databaseBackend.getMessagesByLocalUuids(room, listOf(observer.uuid)).single().roomStanzaId)
            db.execSQL("UPDATE messages SET $flag=0 WHERE uuid=?", arrayOf(observer.uuid))
        }
        db.execSQL("UPDATE messages SET moderated=1 WHERE uuid=?", arrayOf(observer.uuid))
        val identityRows = buildString {
            db.rawQuery(
                "SELECT uuid,serverMsgId,roomStanzaId,mucIdentityUnresolved,"
                    + "mucObservedRoomId,mucMamArchiveUid,counterpart,remoteMsgId,"
                    + "occupantId,deleted,moderated,retracted FROM messages "
                    + "WHERE conversationUuid=? ORDER BY uuid",
                arrayOf(room.uuid),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    append((0 until cursor.columnCount).joinToString("|") {
                        if (cursor.isNull(it)) "NULL" else cursor.getString(it)
                    }).append('\n')
                }
            }
        }
        val identityLinked =
            databaseBackend.linkHistoricalMamIdentity(room, exact, "archive", "room-id")
        assertTrue("Historical identity link failed. Rows: $identityRows", identityLinked)
        assertFalse(databaseBackend.hasUnresolvedMucIdentity(room, owner.uuid))
        assertEquals(owner.uuid, databaseBackend.findVerifiedLiveMucOwner(room, liveReplay)?.uuid)
        assertFalse(databaseBackend.createMessageForMam(liveReplay))
        assertFalse(databaseBackend.createProtectedTextMessage(liveReplay, room.account.uuid))
        assertNull(databaseBackend.getSecureMessagePayloadMode(room.account.uuid, liveReplay.uuid))
        assertEquals("room-id", liveReplay.roomStanzaId) // Rejection did not turn the replay into a shadow.
        db.delete("messages", "uuid=?", arrayOf(owner.uuid))
        assertNull(databaseBackend.findVerifiedLiveMucOwner(room, liveReplay))
        assertFalse(databaseBackend.createMessageForMam(liveReplay))
        val replay = mamReplay(room).also {
            it.roomStanzaId = "room-id"
            it.setHistoricalDistinctInsert(MamArchiveIdentity.DistinctInsert(null, null))
        }
        assertFalse(databaseBackend.createMessageForMam(replay))
        assertTrue(databaseBackend.hasConflictingMucRoomObservation(room, "room-id", null))
        db.delete("messages", "uuid=?", arrayOf(observer.uuid))
        assertFalse(databaseBackend.hasConflictingMucRoomObservation(room, "room-id", null))
    }

    @Test
    fun smSlotRetriesAProtectedOriginalWithNoArchiveOrRoomId() {
        val (room, pending, journal) = mamOriginal(
            SecureMessagePayloadPublicationPhase.STORE_COMMITTED, SecureMessagePayloadMode.PENDING,
        )
        val account = room.account.uuid
        val slot = pending.uuid
        databaseBackend.writableDatabase.execSQL("UPDATE messages SET serverMsgId=NULL WHERE uuid=?", arrayOf(slot))
        val store = RuntimeSecureContentStore(context, registeredRegistry(account))
        publishStoreObject(store, account, slot, journal.contentId, "historical".toByteArray())
        databaseBackend.close()
        databaseBackend = DatabaseBackendImpl(context, DATABASE_PASSWORD)
        val reopenedStore = RuntimeSecureContentStore(context, registeredRegistry(account))
        val repo = SecureMessageTextRepository(DatabaseSecureMessagePayloadCoordinator(reopenedStore, databaseBackend), databaseBackend)
        val replay = mamReplay(room).also { it.uuid = slot; it.serverMsgId = null }
        assertEquals(Reason.SCS_JOURNAL_CONFLICT, repo.retryInitialFromMam(replay, slot, freshId("different-slot")))
        assertNull(databaseBackend.findSecureMessagePayloadReference(account, slot))
        assertEquals(Reason.SCS_UNAVAILABLE, repo.retryInitialFromMam(replay, slot, slot) { false })
        assertNull(repo.retryInitialFromMam(replay, slot, slot))
        assertEquals(journal.contentId, databaseBackend.findSecureMessagePayloadReference(account, slot)?.contentId)
        assertEquals("historical", replay.body)
        assertNull(replay.roomStanzaId)
        assertTrue(databaseBackend.getSecureMessagePayloadPublications(account, slot).isEmpty())
    }

    @Test
    fun smSlotCanReserveAnUnlinkedPendingOriginalWithoutAJournal() {
        val (room, pending, journal) = mamOriginal(
            SecureMessagePayloadPublicationPhase.PREPARED, SecureMessagePayloadMode.PENDING,
        )
        val account = room.account.uuid
        val slot = pending.uuid
        assertTrue(databaseBackend.deleteSecureMessagePayloadPublication(journal.publicationId))
        databaseBackend.writableDatabase.execSQL("UPDATE messages SET serverMsgId=NULL WHERE uuid=?", arrayOf(slot))
        val store = RuntimeSecureContentStore(context, registeredRegistry(account))
        val repo = SecureMessageTextRepository(DatabaseSecureMessagePayloadCoordinator(store, databaseBackend), databaseBackend)
        val replay = mamReplay(room).also { it.uuid = slot; it.serverMsgId = null }
        assertNull(repo.retryInitialFromMam(replay, slot, slot))
        assertEquals(SecureMessagePayloadMode.PROTECTED, databaseBackend.getSecureMessagePayloadMode(account, slot))
        assertEquals("historical", replay.body)
        assertTrue(databaseBackend.getSecureMessagePayloadPublications(account, slot).isEmpty())
    }

    @Test
    fun ownReflectionSlotAndStatusCommitTogether() {
        val (room, sent, journal) = mamOriginal(
            SecureMessagePayloadPublicationPhase.STORE_COMMITTED, SecureMessagePayloadMode.PENDING,
        )
        val registry = registeredRegistry(room.account.uuid)
        val store = RuntimeSecureContentStore(context, registry)
        publishStoreObject(store, room.account.uuid, sent.uuid, journal.contentId, "historical".toByteArray())
        val repo = SecureMessageTextRepository(DatabaseSecureMessagePayloadCoordinator(store, databaseBackend), databaseBackend)
        assertNull(repo.retryInitialFromMam(mamReplay(room), sent.uuid))
        sent.serverMsgId = null
        sent.status = Message.STATUS_SEND
        val sender = Jid.of("room@example/new-nick")
        databaseBackend.writableDatabase.execSQL(
            "UPDATE messages SET status=?,serverMsgId=NULL,counterpart=? WHERE uuid=?",
            arrayOf(sent.status, room.jid.asBareJid().toString(), sent.uuid),
        )
        sent.counterpart = sender
        val slot = UUID.randomUUID().toString()
        var admissionChecks = 0
        assertFalse(databaseBackend.acknowledgeOwnMucReflection(room, sent, sender, null, null, slot) {
            ++admissionChecks == 1
        })
        assertNull(databaseBackend.getOwnMucReflectionBySmSlot(room, slot))
        assertEquals(Message.STATUS_SEND, databaseBackend.getMessagesByLocalUuids(room, listOf(sent.uuid)).single().status)

        assertTrue(databaseBackend.acknowledgeOwnMucReflection(room, sent, sender, null, null, slot) { true })
        databaseBackend.close()
        databaseBackend = DatabaseBackendImpl(context, DATABASE_PASSWORD)
        val receipt = requireNotNull(databaseBackend.getOwnMucReflectionBySmSlot(room, slot))
        assertEquals(sent.uuid, receipt.uuid)
        assertEquals(Message.STATUS_SEND_RECEIVED, receipt.status)
        assertEquals(sender, receipt.counterpart)
        assertNull(receipt.roomStanzaId)
        assertNull(receipt.serverMsgId)
        assertEquals(journal.contentId, databaseBackend.findSecureMessagePayloadReference(room.account.uuid, sent.uuid)?.contentId)
        val reopenedStore = RuntimeSecureContentStore(context, registry)
        val reopened = SecureMessageTextRepository(
            DatabaseSecureMessagePayloadCoordinator(reopenedStore, databaseBackend), databaseBackend,
        )
        databaseBackend.loadSecureMessagePayloadModes(room.account.uuid, listOf(receipt))
        assertTrue(reopened.hydrate(receipt))
        assertEquals("historical", receipt.body)
        assertNull(databaseBackend.getOwnMucReflectionBySmSlot(room, UUID.randomUUID().toString()))
    }

    @Test
    fun smCounterWaitsForCommittedRowsToBeVerifiedAfterDatabaseReopen() {
        for (protectedText in listOf(false, true)) {
            val (room, _, _) = mamOriginal(
                SecureMessagePayloadPublicationPhase.PREPARED, SecureMessagePayloadMode.PENDING,
            )
            val account = room.account
            val service = object : eu.siacs.conversations.services.XmppConnectionService() {
                init { attachBaseContext(context) }
            }
            val connection = eu.siacs.conversations.xmpp.XmppConnection(account, service)
            account.setXmppConnection(connection)
            fun field(name: String) = connection.javaClass.getDeclaredField(name).also { it.isAccessible = true }
            val running = field("runningAttemptGeneration").get(connection) as ThreadLocal<*>
            @Suppress("UNCHECKED_CAST")
            val attempt = running as ThreadLocal<Long>
            field("mThread").set(connection, Thread.currentThread())
            field("inSmacksSession").setBoolean(connection, true)
            field("connectionAttemptTerminated").setBoolean(connection, false)
            field("inboundSmEpoch").set(connection, UUID.randomUUID().toString())
            field("connectionAttemptGeneration").setLong(connection, 11)
            attempt.set(11L)
            val handled = field("stanzasReceived")
            val handle = connection.javaClass.getDeclaredMethod("handleInboundMessage", Runnable::class.java)
                .also { it.isAccessible = true }
            val slot = requireNotNull(connection.inboundMucDeliveryUuid())
            val body = if (protectedText) "historical" else "https://example.test/attachment"
            val incoming = mamReplay(room, body).also {
                it.setOob(!protectedText)
                it.uuid = slot
                it.serverMsgId = null
                it.setHistoricalDistinctInsert(MamArchiveIdentity.DistinctInsert("live-client", null, true) { true })
            }
            val registry = registeredRegistry(account.uuid)
            val store = RuntimeSecureContentStore(context, registry)
            val repo = SecureMessageTextRepository(DatabaseSecureMessagePayloadCoordinator(store, databaseBackend), databaseBackend)
            val interruption = runCatching {
                handle.invoke(connection, Runnable {
                    if (protectedText) repo.publishInitial(incoming)
                    else assertTrue(databaseBackend.createMessageForMam(incoming))
                    // Stop between the real SQLite/Store commit and the transport counter increment.
                    throw eu.siacs.conversations.xmpp.XmppConnection.InboundPersistenceException()
                })
            }.exceptionOrNull()
            assertTrue(interruption is java.lang.reflect.InvocationTargetException)
            assertTrue(interruption?.cause is eu.siacs.conversations.xmpp.XmppConnection.InboundPersistenceException)
            assertEquals(0, handled.getInt(connection))
            databaseBackend.close()
            databaseBackend = DatabaseBackendImpl(context, DATABASE_PASSWORD)
            val reopenedStore = RuntimeSecureContentStore(context, registry)
            val reopenedRepo = SecureMessageTextRepository(
                DatabaseSecureMessagePayloadCoordinator(reopenedStore, databaseBackend), databaseBackend,
            )
            field("connectionAttemptGeneration").setLong(connection, 12)
            attempt.set(12L)
            handle.invoke(connection, Runnable {
                assertEquals(slot, connection.inboundMucDeliveryUuid())
                val row = databaseBackend.getMessagesByLocalUuids(room, listOf(slot)).single()
                assertNull(row.roomStanzaId)
                assertNull(row.serverMsgId)
                assertTrue(databaseBackend.hasUnresolvedMucIdentity(room, slot))
                if (protectedText) {
                    databaseBackend.loadSecureMessagePayloadModes(account.uuid, listOf(row))
                    assertTrue(reopenedRepo.hydrate(row))
                }
                assertEquals(body, row.body)
                assertEquals(0, handled.getInt(connection))
            })
            assertEquals(1, handled.getInt(connection))
            assertEquals(1, databaseBackend.getMessagesByLocalUuids(room, listOf(slot)).size)
            assertFalse(slot == connection.inboundMucDeliveryUuid())
        }
    }

    @Test
    fun deferredArchiveReplaysThroughParserAfterSqlCipherReopenBeforeAndAfterDistinct() {
        val (room, peer, journal) = mamOriginal(
            SecureMessagePayloadPublicationPhase.STORE_COMMITTED, SecureMessagePayloadMode.PENDING,
        )
        val account = room.account.uuid
        val registry = registeredRegistry(account)
        val store = RuntimeSecureContentStore(context, registry)
        publishStoreObject(store, account, peer.uuid, journal.contentId, "historical".toByteArray())
        val repo = SecureMessageTextRepository(DatabaseSecureMessagePayloadCoordinator(store, databaseBackend), databaseBackend)
        val db = databaseBackend.writableDatabase
        db.execSQL("UPDATE messages SET remoteMsgId='shared-client' WHERE uuid=?", arrayOf(peer.uuid))
        assertNull(repo.retryInitialFromMam(mamReplay(room).also { it.remoteMsgId = "shared-client" }, peer.uuid))
        val peerRef = requireNotNull(databaseBackend.findSecureMessagePayloadReference(account, peer.uuid))

        fun deferredMessage() = mamReplay(room, "independent archived text").also {
            it.remoteMsgId = "shared-client"
            it.serverMsgId = "verified-uid"
            it.markRead()
            it.setHistoricalDistinctInsert(MamArchiveIdentity.DistinctInsert(
                "shared-client", null, false, { true }, "verified-uid", peer.uuid,
            ))
        }
        val archived = deferredMessage()
        assertFalse(databaseBackend.createMessageForMam(archived)) // Cannot write a plaintext fallback.
        val ref = repo.publishInitial(archived)
        assertFalse(databaseBackend.createProtectedTextMessage(deferredMessage(), account))
        assertEquals(1, db.update(Conversation.TABLENAME, room.contentValues, "uuid=?", arrayOf(room.uuid)))

        val local = requireNotNull(databaseBackend.getMessageWithServerMsgId(room, "archive"))
        assertEquals(peer.uuid, local.uuid)
        assertTrue(databaseBackend.linkHistoricalMamIdentity(room, local, "archive", "peer-sid"))
        assertEquals(
            "peer-sid before SQLCipher reopen",
            peer.uuid,
            databaseBackend.getMessageWithServerMsgId(room, "archive")?.takeIf {
                it.roomStanzaId == "peer-sid"
            }?.uuid,
        )
        val reopenedRoom = replayDeferredArchiveAfterReopen(room, registry, peer.uuid)

        val held = requireNotNull(databaseBackend.findDeferredMamArchive(reopenedRoom, "verified-uid"))
        assertEquals(archived.uuid, held.message().uuid)
        assertEquals(peer.uuid, held.peerUuid())
        assertTrue(held.unresolved())
        assertTrue(held.message().isRead)
        assertTrue(held.message().isDeferredArchiveHidden)
        assertNull(held.message().serverMsgId)
        assertNull(held.message().roomStanzaId)
        assertEquals("", held.message().body)
        assertNull(databaseBackend.findDeferredMamArchive(reopenedRoom, "archive"))
        assertEquals(1, databaseBackend.countUnavailableDeferredMamArchive(reopenedRoom))
        assertTrue(databaseBackend.getMessagesByLocalUuids(reopenedRoom, listOf(archived.uuid)).isEmpty())
        assertTrue(databaseBackend.getMessages(reopenedRoom, 50).none { it.uuid == archived.uuid })
        assertEquals(ref, databaseBackend.findSecureMessagePayloadReference(account, archived.uuid))
        assertEquals(peerRef, databaseBackend.findSecureMessagePayloadReference(account, peer.uuid))

        val original = requireNotNull(databaseBackend.getMessageWithServerMsgId(reopenedRoom, "archive"))
        assertEquals(peer.uuid, original.uuid)
        assertEquals("peer-sid", original.roomStanzaId)
        assertFalse(databaseBackend.resolveDeferredMamArchive(reopenedRoom, "verified-uid", held, original,
            "archive-sid", "shared-client", null, false) { false })
        assertTrue(databaseBackend.hasUnresolvedMucIdentity(reopenedRoom, original.uuid))
        // The repair selector and UI cache count the same active hidden rows.
        for (flag in listOf("deleted", "moderated", "retracted")) {
            databaseBackend.writableDatabase.execSQL("UPDATE messages SET $flag=1 WHERE uuid=?", arrayOf(archived.uuid))
            assertEquals(0, databaseBackend.countUnavailableDeferredMamArchive(reopenedRoom))
            assertTrue(databaseBackend.getMamIdentityTargets(reopenedRoom, 0, "", 1).isEmpty())
            databaseBackend.writableDatabase.execSQL("UPDATE messages SET $flag=0 WHERE uuid=?", arrayOf(archived.uuid))
        }
        assertEquals(1, databaseBackend.countUnavailableDeferredMamArchive(reopenedRoom))
        assertEquals(listOf("verified-uid"), databaseBackend.getMamIdentityTargets(reopenedRoom, 0, "", 1).map { it.uid() })
        // Each policy independently blocks publication, even after an authoritative SID arrives.
        for (flag in listOf("deleted", "moderated", "retracted")) {
            databaseBackend.writableDatabase.execSQL("UPDATE messages SET $flag=1 WHERE uuid=?", arrayOf(peer.uuid))
            assertFalse(databaseBackend.resolveDeferredMamArchive(reopenedRoom, "verified-uid", held, original,
                "archive-sid", "shared-client", null, false) { true })
            assertEquals(1, databaseBackend.countUnavailableDeferredMamArchive(reopenedRoom))
            assertTrue(databaseBackend.getMessages(reopenedRoom, 50).none { it.uuid == archived.uuid })
            databaseBackend.writableDatabase.execSQL("UPDATE messages SET $flag=0 WHERE uuid=?", arrayOf(peer.uuid))
        }
        assertTrue(databaseBackend.resolveDeferredMamArchive(reopenedRoom, "verified-uid", held, original,
            "archive-sid", "shared-client", null, false) { true })
        assertFalse(databaseBackend.hasUnresolvedMucIdentity(reopenedRoom, original.uuid))
        assertEquals(0, databaseBackend.countUnavailableDeferredMamArchive(reopenedRoom))
        val resolved = databaseBackend.getMessages(reopenedRoom, 50).single { it.uuid == archived.uuid }
        assertEquals("archive-sid", resolved.roomStanzaId)
        assertNull(resolved.serverMsgId)
        assertTrue(resolved.hasDeferredMamArchiveUid())
        assertTrue(resolved.isRead)
        assertTrue(databaseBackend.getHistoricalMamIdentityCandidates(reopenedRoom, "verified-uid", null).isEmpty())
        assertEquals(archived.uuid, databaseBackend.getHistoricalMamIdentityCandidates(
            reopenedRoom, "other-uid", "archive-sid",
        ).single().uuid)

        val secondReopen = replayDeferredArchiveAfterReopen(reopenedRoom, registry, original.uuid)
        val repeated = requireNotNull(databaseBackend.findDeferredMamArchive(secondReopen, "verified-uid"))
        assertFalse(repeated.unresolved())
        assertNull(repeated.peerUuid())
        assertNull(repeated.message().serverMsgId)
        assertEquals("archive-sid", repeated.message().roomStanzaId)
        assertEquals(archived.uuid, repeated.message().uuid)
        assertTrue(repeated.message().isRead)
        assertEquals(ref, databaseBackend.findSecureMessagePayloadReference(account, archived.uuid))
        assertEquals(peerRef, databaseBackend.findSecureMessagePayloadReference(account, original.uuid))
    }

    private fun replayDeferredArchiveAfterReopen(
        originalRoom: Conversation,
        registry: SecureContentAccountRegistry,
        peerUuid: String,
    ): Conversation {
        databaseBackend.close()
        databaseBackend = DatabaseBackendImpl(context, DATABASE_PASSWORD)
        val room = requireNotNull(databaseBackend.findConversation(originalRoom.uuid))
        val account = originalRoom.account
        room.account = account
        assertEquals(
            "peer-sid after SQLCipher reopen",
            peerUuid,
            databaseBackend.getMessageWithServerMsgId(room, "archive")?.takeIf {
                it.roomStanzaId == "peer-sid"
            }?.uuid,
        )
        account.setStatus(Account.State.ONLINE)
        val namespace = MessageArchiveService.Version.MAM_2.namespace
        val capabilities = Iq(Iq.Type.RESULT)
        val disco = capabilities.addChild("query", Namespace.DISCO_INFO)
        disco.addChild("feature").setAttribute("var", namespace)
        disco.addChild("feature").setAttribute("var", Namespace.STANZA_IDS)
        room.mucOptions.updateConfiguration(ServiceDiscoveryResult(capabilities))
        room.mucOptions.setOnline()
        val store = RuntimeSecureContentStore(context, registry)
        val reopenedRepo = SecureMessageTextRepository(
            DatabaseSecureMessagePayloadCoordinator(store, databaseBackend), databaseBackend,
        )
        var request: Iq? = null
        val service = object : XmppConnectionService() {
            init { attachBaseContext(this@SecureMessagePayloadDatabaseInstrumentationTest.context) }
            override fun findAccountByUuid(uuid: String): Account? = account.takeIf { it.uuid == uuid }
            override fun getSecureMessageTextRepository() = reopenedRepo
            override fun getAutomaticMessageDeletionDate() = 0L
            override fun sendIqPacket(owner: Account, packet: Iq, callback: Consumer<Iq>) {
                request = packet
            }
        }
        service.databaseBackend = databaseBackend
        service.conversations.add(room)
        account.setXmppConnection(XmppConnection(account, service))
        val query = requireNotNull(service.messageArchiveService.query(room, MamReference(0L), 0L, false))
        val queryId = requireNotNull(request).findChild("query", namespace).getAttribute("queryid")
        assertEquals(query.queryId, queryId)

        val envelope = MessageStanza().also {
            it.setFrom(room.jid.asBareJid())
            it.setTo(account.jid)
        }
        val result = envelope.addChild("result", namespace).setAttribute("queryid", queryId)
            .setAttribute("id", "verified-uid")
        val forwarded = Forwarded()
        result.addChild(forwarded)
        forwarded.addChild("delay", "urn:xmpp:delay").setAttribute("stamp", Instant.now().toString())
        forwarded.addChild(MessageStanza().also {
            it.setFrom(room.jid.withResource("peer"))
            it.setTo(account.jid)
            it.setAttribute("type", "groupchat")
            it.setId("shared-client")
            it.setBody("independent archived text")
        })
        MessageParser(service, account).accept(envelope)
        assertEquals(
            "peer-sid after deferred archive parser replay",
            peerUuid,
            databaseBackend.getMessageWithServerMsgId(room, "archive")?.takeIf {
                it.roomStanzaId == "peer-sid"
            }?.uuid,
        )
        assertEquals(1, query.actualInThisQuery)
        assertTrue(query.persistence.finishPage())
        databaseBackend.readableDatabase.rawQuery("SELECT COUNT(*) FROM messages WHERE conversationUuid=?",
            arrayOf(room.uuid)).use {
            assertTrue(it.moveToFirst())
            assertEquals(2, it.getInt(0))
        }
        return room
    }


    @Test
    fun liveIncomingAndOutgoingRemainSingleAfterSqlCipherReopenAndMamReplay() {
        val account = Account(Jid.of("owner@example"), "")
        val room = Conversation(
            freshId("room"), "test", null, account.uuid,
            Jid.of("room@example"), 1L, 0, Conversation.MODE_MULTI, "{}", null,
        ).also { it.account = account }

        val db = databaseBackend.writableDatabase
        db.execSQL("INSERT INTO accounts(uuid) VALUES(?)", arrayOf(account.uuid))
        db.insertOrThrow(Conversation.TABLENAME, null, room.contentValues)

        val registry = registeredRegistry(account.uuid)
        val store = RuntimeSecureContentStore(context, registry)
        val repository = SecureMessageTextRepository(
            DatabaseSecureMessagePayloadCoordinator(store, databaseBackend),
            databaseBackend,
        )

        val incoming = Message(
            room, "incoming text", Message.ENCRYPTION_NONE, Message.STATUS_RECEIVED,
        ).also {
            it.counterpart = room.jid.withResource("peer")
            it.remoteMsgId = "client-in"
            it.serverMsgId = "room-sid-in"
            it.roomStanzaId = "room-sid-in"
        }

        val outgoing = Message(
            room, "outgoing text", Message.ENCRYPTION_NONE, Message.STATUS_SEND_RECEIVED,
        ).also {
            it.counterpart = room.jid.withResource("self")
            it.remoteMsgId = "client-out"
            it.serverMsgId = "room-sid-out"
            it.roomStanzaId = "room-sid-out"
        }

        repository.publishInitial(incoming)
        repository.publishInitial(outgoing)

        val incomingUuid = incoming.uuid
        val outgoingUuid = outgoing.uuid

        fun rowCount(): Int =
            databaseBackend.readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM messages WHERE conversationUuid=?",
                arrayOf(room.uuid),
            ).use {
                check(it.moveToFirst())
                it.getInt(0)
            }

        assertEquals(2, rowCount())

        // Simulate process/database restart.
        databaseBackend.close()
        databaseBackend = DatabaseBackendImpl(context, DATABASE_PASSWORD)

        val reopenedRoom = requireNotNull(databaseBackend.findConversation(room.uuid)).also {
            it.account = account
        }

        assertEquals(
            incomingUuid,
            databaseBackend.getHistoricalMamIdentityCandidates(
                reopenedRoom, "mam-archive-in", "room-sid-in",
            ).single().uuid,
        )
        assertEquals(
            outgoingUuid,
            databaseBackend.getHistoricalMamIdentityCandidates(
                reopenedRoom, "mam-archive-out", "room-sid-out",
            ).single().uuid,
        )

        account.setStatus(Account.State.ONLINE)

        val namespace = MessageArchiveService.Version.MAM_2.namespace
        val capabilities = Iq(Iq.Type.RESULT)
        val disco = capabilities.addChild("query", Namespace.DISCO_INFO)
        disco.addChild("feature").setAttribute("var", namespace)
        disco.addChild("feature").setAttribute("var", Namespace.STANZA_IDS)

        reopenedRoom.mucOptions.updateConfiguration(ServiceDiscoveryResult(capabilities))
        reopenedRoom.mucOptions.setOnline()

        val reopenedRepository = SecureMessageTextRepository(
            DatabaseSecureMessagePayloadCoordinator(
                RuntimeSecureContentStore(context, registry),
                databaseBackend,
            ),
            databaseBackend,
        )

        var request: Iq? = null

        val service = object : XmppConnectionService() {
            init {
                attachBaseContext(this@SecureMessagePayloadDatabaseInstrumentationTest.context)
            }

            override fun findAccountByUuid(uuid: String): Account? =
                account.takeIf { it.uuid == uuid }

            override fun getSecureMessageTextRepository() = reopenedRepository

            override fun getAutomaticMessageDeletionDate() = 0L

            override fun sendIqPacket(
                owner: Account,
                packet: Iq,
                callback: Consumer<Iq>,
            ) {
                request = packet
            }
        }

        service.databaseBackend = databaseBackend
        service.conversations.add(reopenedRoom)
        account.setXmppConnection(XmppConnection(account, service))

        val query = requireNotNull(
            service.messageArchiveService.query(reopenedRoom, MamReference(0L), 0L, false),
        )
        val queryId = requireNotNull(request)
            .findChild("query", namespace)
            .getAttribute("queryid")

        fun archiveEnvelope(
            archiveUid: String,
            clientId: String,
            roomSid: String,
            sender: Jid,
            body: String,
        ): MessageStanza {
            val envelope = MessageStanza().also {
                it.setFrom(reopenedRoom.jid.asBareJid())
                it.setTo(account.jid)
            }

            val result = envelope.addChild("result", namespace)
                .setAttribute("queryid", queryId)
                .setAttribute("id", archiveUid)

            val forwarded = Forwarded()
            result.addChild(forwarded)

            forwarded.addChild("delay", "urn:xmpp:delay")
                .setAttribute("stamp", Instant.now().toString())

            forwarded.addChild(MessageStanza().also {
                it.setFrom(sender)
                it.setTo(account.jid)
                it.setAttribute("type", "groupchat")
                it.setId(clientId)
                it.setBody(body)

                it.addChild("stanza-id", Namespace.STANZA_IDS)
                    .setAttribute("by", reopenedRoom.jid.asBareJid().toString())
                    .setAttribute("id", roomSid)
            })

            return envelope
        }

        val parser = MessageParser(service, account)

        // Archive UIDs deliberately differ from the live room-issued SIDs.
        parser.accept(
            archiveEnvelope(
                "mam-archive-in-10", "client-in", "room-sid-in",
                room.jid.withResource("peer"), "incoming text",
            ),
        )

        parser.accept(
            archiveEnvelope(
                "mam-archive-out-11", "client-out", "room-sid-out",
                room.jid.withResource("self"), "outgoing text",
            ),
        )

        assertEquals(2, rowCount())
        assertEquals(
            incomingUuid,
            databaseBackend.getMessageWithRoomStanzaId(reopenedRoom, "room-sid-in")?.uuid,
        )
        assertEquals(
            outgoingUuid,
            databaseBackend.getMessageWithRoomStanzaId(reopenedRoom, "room-sid-out")?.uuid,
        )

        assertTrue(query.persistence.finishPage())

        // Verify persistence after another database reopen.
        databaseBackend.close()
        databaseBackend = DatabaseBackendImpl(context, DATABASE_PASSWORD)

        val finalRoom = requireNotNull(databaseBackend.findConversation(room.uuid)).also {
            it.account = account
        }

        assertEquals(2, rowCount())
        assertEquals(
            incomingUuid,
            databaseBackend.getMessageWithRoomStanzaId(finalRoom, "room-sid-in")?.uuid,
        )
        assertEquals(
            outgoingUuid,
            databaseBackend.getMessageWithRoomStanzaId(finalRoom, "room-sid-out")?.uuid,
        )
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
