package eu.siacs.conversations.services

import eu.siacs.conversations.entities.Account
import eu.siacs.conversations.entities.Conversation
import eu.siacs.conversations.entities.Conversational
import eu.siacs.conversations.entities.Message
import eu.siacs.conversations.persistance.DatabaseBackendStub
import eu.siacs.conversations.security.cryptolock.PublicationPrivacyTestSupport
import eu.siacs.conversations.storage.secure.*
import eu.siacs.conversations.xmpp.Jid
import eu.siacs.conversations.xmpp.MucCorrectionAuthor
import java.io.ByteArrayInputStream
import java.io.IOException
import java.lang.reflect.Proxy
import java.util.function.BooleanSupplier
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Exercises real service + repository validation; only DB and Store read capability are controlled.
 * No native SQLCipher, cryptographic integrity or power-loss guarantee is claimed by this fixture. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class MamDuplicatePersistenceTest {
    private class Fixture {
        val account = Account(Jid.of("test@example.test"), "")
        val room = Conversation("test", account, Jid.of("room@conference.example"), Conversation.MODE_MULTI, null)
        val persisted = Message(room, "", Message.ENCRYPTION_NONE)
        val resident = Message(room, "transient body cannot prove storage", Message.ENCRYPTION_NONE)
        var mode: SecureMessagePayloadMode? = SecureMessagePayloadMode.PROTECTED
        var relation = true
        var rowExists = true
        var failTerminal = false
        var reads = 0
        val editVerifications = mutableListOf<Boolean>()
        val ref = SecureMessagePayloadReference(account.uuid, persisted.uuid, "synthetic-content")
        val backend = object : DatabaseBackendStub() {
            override fun getMessagesByLocalUuids(c: Conversational, uuids: Collection<String>): ArrayList<Message> =
                if (rowExists && c.uuid == room.uuid && uuids.contains(persisted.uuid)) arrayListOf(persisted) else arrayListOf()
            override fun getMamCorrectionTargets(c: Conversation, clientId: String, author: MucCorrectionAuthor): List<Message> =
                if (rowExists && c.uuid == room.uuid && clientId == "original"
                    && author.matches(MucCorrectionAuthor.of(room, persisted))) listOf(persisted) else emptyList()
            override fun getSecureMessagePayloadMode(accountUuid: String, messageUuid: String): SecureMessagePayloadMode? = mode
            override fun findSecureMessagePayloadReference(accountUuid: String, messageUuid: String): SecureMessagePayloadReference? =
                if (relation) ref else null
            override fun isTextMessageForAccount(accountUuid: String, messageUuid: String): Boolean =
                rowExists && accountUuid == account.uuid && messageUuid == persisted.uuid
            override fun verifyIncomingMucEdit(
                target: Message, clientId: String, occupantId: String?,
                expected: SecureMessagePayloadReference, confirmMetadata: Boolean, admission: BooleanSupplier,
            ): IncomingMucEditResult {
                assertSame(persisted, target)
                assertEquals("original", clientId)
                assertEquals(ref, expected)
                assertTrue(admission.asBoolean)
                editVerifications.add(confirmMetadata)
                return IncomingMucEditResult.ACCEPTED
            }
        }
        private val snapshot = SecureContentObject(SecureContentMetadata(
            accountUuid = account.uuid, contentId = ref.contentId,
            namespace = SecureMessagePayloadContext.NAMESPACE, messageUuid = persisted.uuid,
            state = SecureContentState.COMMITTED,
        ))
        private val store = Proxy.newProxyInstance(
            SecureContentStore::class.java.classLoader, arrayOf(SecureContentStore::class.java),
        ) { _, method, args ->
            when (method.name) {
                "find" -> {
                    assertEquals(ref.accountUuid, args[0])
                    assertEquals(ref.contentId, args[1])
                    snapshot
                }
                "open" -> {
                    assertEquals(snapshot.handle, args[0])
                    openRead()
                }
                "findByMessage" -> emptyList<SecureContentObject>()
                else -> throw AssertionError("unexpected Store operation ${method.name}")
            }
        } as SecureContentStore
        private fun openRead(): SecureContentReadSession {
            reads++
            return object : SecureContentReadSession {
                override val handle = snapshot.handle
                override val state = SecureContentReadState.OPEN
                override fun openPlaintextInputStream() = ByteArrayInputStream("verified synthetic body".toByteArray())
                override fun verifyTerminal(): SecureContentObject {
                    if (failTerminal) throw IOException("injected terminal failure")
                    return snapshot
                }
                override fun close() {}
            }
        }
        val repository = SecureMessageTextRepository(DatabaseSecureMessagePayloadCoordinator(store, backend), backend)
        val service = object : XmppConnectionService() {
            init { attachBaseContext(RuntimeEnvironment.getApplication()) }
            override fun isSecureContentAccountAvailableForMutation(message: Message) = true
            override fun getSecureMessageTextRepository() = repository
            override fun updateConversationUi() {}
        }
        init { resident.uuid = persisted.uuid; service.databaseBackend = backend }

        fun confirmOlderArchivedEdit(): IncomingMucEditResult? {
            val sender = Jid.of("peer@example.test")
            val counterpart = Jid.of("room@conference.example/peer")
            for (message in listOf(persisted, resident)) {
                message.counterpart = counterpart
                message.trueCounterpart = sender
                assertTrue(message.recordIncomingCorrection("newer", "mam-newer", 20L, "room/newer"))
            }
            val correction = Message(room, "older archive body", Message.ENCRYPTION_NONE)
            correction.counterpart = Jid.of("room@conference.example/renamed")
            correction.trueCounterpart = sender
            correction.remoteMsgId = "older"
            return service.confirmArchivedMucEdit(room, resident, correction, "original", 10L, "mam-older",
                "room/older", { true }, { fail("resident and persisted histories should match") })
        }
    }

    @Test fun fullyPersistedDuplicateRequiresRealRepositoryReadBeforeAcknowledgement() {
        val f = Fixture()
        assertTrue(f.service.isMamMessagePersisted(f.resident)); assertEquals(1, f.reads)
        assertEquals(0, f.room.countMessages()) // duplicate validation never appends a bubble
    }
    @Test fun repeatedVerifiedDuplicateUsesExistingVerifiedRepositoryContract() {
        val f = Fixture()
        assertTrue(f.service.isMamMessagePersisted(f.resident)); assertTrue(f.service.isMamMessagePersisted(f.resident))
        assertEquals(1, f.reads) // same exact relation may reuse a previously terminally verified read
    }
    @Test fun pendingUnavailableAndUnclassifiedTextCannotBeAcknowledged() {
        for (mode in arrayOf(SecureMessagePayloadMode.PENDING, SecureMessagePayloadMode.UNAVAILABLE, null)) {
            val f = Fixture(); f.mode = mode
            f.resident.setSecureMessagePayloadMode(SecureMessagePayloadMode.PROTECTED)
            f.resident.setVerifiedProtectedBody("stale resident plaintext")
            assertFalse(f.service.isMamMessagePersisted(f.resident)); assertEquals(0, f.reads)
        }
    }
    @Test fun committedModeWithoutRelationOrTerminalVerificationFailsClosed() {
        val missing = Fixture(); missing.relation = false
        assertFalse(missing.service.isMamMessagePersisted(missing.resident))
        val failed = Fixture(); failed.failTerminal = true
        assertFalse(failed.service.isMamMessagePersisted(failed.resident))
    }
    @Test fun residentBodyWithoutOwnedPersistedRowIsNotEnough() {
        val f = Fixture(); f.rowExists = false
        assertFalse(f.service.isMamMessagePersisted(f.resident)); assertEquals(0, f.reads)
    }
    @Test fun durablyRetractedOrModeratedRowsArePolicyOutcomesRatherThanMissingText() {
        val retracted = Fixture(); retracted.mode = SecureMessagePayloadMode.UNAVAILABLE
        retracted.persisted.markRetracted()
        assertTrue(retracted.service.isMamMessagePersisted(retracted.resident)); assertEquals(0, retracted.reads)
        val moderated = Fixture(); moderated.mode = SecureMessagePayloadMode.UNAVAILABLE
        moderated.persisted.markModerated("service", null, 123L)
        assertTrue(moderated.service.isMamMessagePersisted(moderated.resident)); assertEquals(0, moderated.reads)
    }

    @Test fun metadataOnlyLookupOfSupersededEditVerifiesTheCurrentBodyWithoutWritingMetadata() {
        PublicationPrivacyTestSupport.restoreIfSuspended()
        val f = Fixture()
        assertEquals(IncomingMucEditResult.SUPERSEDED, f.confirmOlderArchivedEdit())
        assertEquals(listOf(false), f.editVerifications)
        assertEquals(1, f.reads)
        assertEquals(20L, f.persisted.latestCorrectionArchiveTime())
        assertEquals(f.persisted.editHistory, f.resident.editHistory)
        assertEquals("verified synthetic body", f.resident.body)
    }

    @Test fun metadataOnlyLookupReturnsRetryableFailureWhenTheCurrentBodyCannotBeVerified() {
        PublicationPrivacyTestSupport.restoreIfSuspended()
        val f = Fixture()
        f.failTerminal = true
        assertEquals(IncomingMucEditResult.RETRYABLE_FAILURE, f.confirmOlderArchivedEdit())
        assertEquals(1, f.reads)
        assertTrue(f.editVerifications.isEmpty())
        assertEquals(20L, f.persisted.latestCorrectionArchiveTime())
        assertEquals(f.persisted.editHistory, f.resident.editHistory)
    }

    @Test fun timestampedCorrectionOrdersAroundUntimestampedTailEdit() {
        val room = Conversation("test", Account(Jid.of("test@example.test"), ""),
            Jid.of("room@conference.example"), Conversation.MODE_MULTI, null)
        val message = Message(room, "", Message.ENCRYPTION_NONE)
        // A verified correction establishes a trusted archive timestamp.
        assertTrue(message.recordIncomingCorrection("edit-1", "archive-1", 100L, "room/edit-1"))
        // A live preview arrives afterwards without an archive timestamp (untrusted tail).
        assertTrue(message.recordIncomingCorrection("edit-2", null, 0L, "room/edit-2"))
        // A trusted correction is ordered around the untrusted tail by the verified head.
        assertEquals(IncomingMucEditResult.SUPERSEDED,
            message.prepareIncomingCorrection("edit-3", "archive-3", 50L, "room/edit-3", true))
        assertEquals(IncomingMucEditResult.ACCEPTED,
            message.prepareIncomingCorrection("edit-4", "archive-4", 200L, "room/edit-4", true))
        // Without any trusted timestamp the replay cannot be ordered and must be deferred.
        val untrusted = Message(room, "", Message.ENCRYPTION_NONE)
        assertTrue(untrusted.recordIncomingCorrection("edit-1", null, 0L, "room/edit-1"))
        assertEquals(IncomingMucEditResult.STORED_ORDER_UNKNOWN,
            untrusted.prepareIncomingCorrection("edit-2", "archive-2", 100L, "room/edit-2", true))
    }
}
