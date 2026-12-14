package eu.siacs.conversations.ui.attachments

import android.app.Application
import eu.siacs.conversations.entities.Message
import eu.siacs.conversations.persistance.AttachmentMessageRecord
import eu.siacs.conversations.persistance.DatabaseBackendStub
import eu.siacs.conversations.storage.secure.SecureContentHandle
import eu.siacs.conversations.storage.secure.SecureContentMetadata
import eu.siacs.conversations.storage.secure.SecureContentObject
import eu.siacs.conversations.storage.secure.SecureContentState
import eu.siacs.conversations.storage.secure.SecureContentStore
import eu.siacs.conversations.storage.secure.SecureMessageMediaCoordinator
import eu.siacs.conversations.xmpp.Jid
import java.io.IOException
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, manifest = Config.NONE, sdk = [34])
class AttachmentAvailabilityTest {
    private val chat = Jid.of("chat@example.test")
    private val account = "account"
    private val rows = mutableListOf<AttachmentMessageRecord>()
    private val lookups = mutableListOf<String>()
    private val cursors = mutableListOf<Pair<Long, String?>>()
    private val database = object : DatabaseBackendStub() {
        override fun getAttachmentMessageRecords(
            account: String, jid: Jid, beforeTimeSent: Long, beforeMessageUuid: String?, limit: Int,
        ): List<AttachmentMessageRecord> {
            assertEquals(this@AttachmentAvailabilityTest.account, account)
            assertEquals(chat, jid)
            cursors.add(beforeTimeSent to beforeMessageUuid)
            return rows.dropWhile {
                beforeMessageUuid != null && (it.timeSent > beforeTimeSent ||
                    (it.timeSent == beforeTimeSent && it.messageUuid >= beforeMessageUuid))
            }
                .take(limit)
        }
    }

    @Test
    fun anyCommittedCategoryMakesGalleryAvailableWithoutReadingContent() {
        val message = addRow()
        for (mime in listOf("image/jpeg", "video/mp4", "audio/ogg", "application/pdf")) {
            assertEquals(true, repository { listOf(media(message, mime = mime)) }
                .getAttachmentAvailability(account, chat) { true })
        }
        assertEquals(List(4) { message }, lookups)
    }

    @Test
    fun emptyUncommittedAmbiguousOrForeignRelationsDoNotMakeGalleryAvailable() {
        val message = addRow()
        val committed = media(message)
        val fixtures = listOf(
            emptyList(),
            listOf(media(message, SecureContentState.WRITING)),
            listOf(committed, media(message, SecureContentState.FAILED)),
            listOf(committed.copy(metadata = committed.metadata.copy(accountUuid = "other"))),
            listOf(committed.copy(metadata = committed.metadata.copy(messageUuid = "other"))),
            listOf(committed.copy(metadata = committed.metadata.copy(namespace = "text"))),
        )
        for (relations in fixtures) {
            assertEquals(false, repository { relations }.getAttachmentAvailability(account, chat) { true })
        }
        assertNull(repository { throw IOException() }.getAttachmentAvailability(account, chat) { true })
        rows.clear()
        assertEquals(false, repository { throw AssertionError("empty chat must not look up SCS objects") }
            .getAttachmentAvailability(account, chat) { true })
    }

    @Test
    fun anUnreadableRelationDoesNotHideAnotherAvailableAttachment() {
        val unavailable = addRow()
        val available = addRow()
        val repository = repository {
            if (it == unavailable) throw IOException()
            listOf(media(available))
        }
        assertEquals(true, repository.getAttachmentAvailability(account, chat) { true })
        assertEquals(listOf(unavailable, available), lookups)
    }

    @Test
    fun usesChronologicalCursorAndStopsAtFirstAvailableAttachment() {
        repeat(80) { addRow() }
        val available = addRow()
        addRow()
        assertEquals(true, repository { if (it == available) listOf(media(it)) else emptyList() }
            .getAttachmentAvailability(account, chat) { true })
        assertEquals(listOf(Long.MAX_VALUE to null, rows[79].timeSent to rows[79].messageUuid), cursors)
        assertEquals(rows.take(81).map { it.messageUuid }, lookups)
    }

    @Test
    fun supersededProbeStopsBeforeAnotherLookup() {
        addRow()
        addRow()
        assertNull(repository { emptyList() }
            .getAttachmentAvailability(account, chat) { lookups.isEmpty() })
        assertEquals(1, lookups.size)
    }

    @Test
    fun galleryContinuesAfterUuidTieAndDoesNotEnumerateAccount() {
        val ids = List(3) { UUID.randomUUID().toString() }.sortedDescending()
        ids.forEach { rows.add(AttachmentMessageRecord(it, "chat", null, null, Message.TYPE_FILE, 42L)) }
        val repo = repository { listOf(media(it)) }
        val first = repo.loadPage(account, chat, AttachmentEntry.Category.MEDIA, null, 2)
        assertEquals(ids.take(2), first.entries.map { it.messageUuid })
        assertEquals(ids.take(2), lookups)
        val second = repo.loadPage(account, chat, AttachmentEntry.Category.MEDIA, first.nextCursor, 2)
        assertEquals(ids.drop(2), second.entries.map { it.messageUuid })
        assertEquals(ids, lookups)
        assertEquals(42L to ids[1], cursors.last())
        assertEquals(false, second.hasMore)
    }

    @Test
    fun unavailablePageDoesNotAdvancePastUnreadableMetadata() {
        val first = addRow()
        val second = addRow()
        val third = addRow()
        val anchor = AttachmentPage.Cursor(rows.first().timeSent, first)
        var fail = true
        val repo = repository {
            if (it == third && fail) throw IOException()
            listOf(media(it))
        }
        val failed = repo.loadPage(account, chat, AttachmentEntry.Category.MEDIA, anchor, 2)
        assertEquals(true, failed.unavailable)
        assertEquals(anchor, failed.nextCursor)
        assertEquals(0, failed.entries.size)
        fail = false
        val retry = repo.loadPage(account, chat, AttachmentEntry.Category.MEDIA, anchor, 2)
        assertEquals(listOf(second, third), retry.entries.map { it.messageUuid })
        assertEquals(cursors.first(), cursors.last())
    }

    private fun addRow(): String = UUID.randomUUID().toString().also {
        rows.add(AttachmentMessageRecord(it, "chat", null, null, Message.TYPE_FILE, 1000L - rows.size))
    }

    private fun media(
        message: String,
        state: SecureContentState = SecureContentState.COMMITTED,
        mime: String = "image/jpeg",
    ) = SecureContentObject(SecureContentMetadata(
        accountUuid = account,
        contentId = UUID.randomUUID().toString(),
        namespace = SecureMessageMediaCoordinator.NAMESPACE,
        messageUuid = message,
        mimeType = mime,
        state = state,
    ))

    private fun repository(relations: (String) -> List<SecureContentObject>): AttachmentBrowserRepository {
        val store = object : SecureContentStore {
            override fun findByMessage(accountUuid: String, messageUuid: String): List<SecureContentObject> {
                assertEquals(account, accountUuid)
                lookups.add(messageUuid)
                return relations(messageUuid)
            }

            override fun findByAccount(accountUuid: String): Nothing = throw AssertionError("account scan")
            override fun open(accountUuid: String, contentId: String): Nothing = throw AssertionError("content read")
            override fun allocate(metadata: SecureContentMetadata): Nothing = error("unexpected write")
            override fun beginWrite(handle: SecureContentHandle): Nothing = error("unexpected write")
            override fun find(accountUuid: String, contentId: String): Nothing = error("unexpected lookup")
            override fun delete(accountUuid: String, contentId: String): Nothing = error("unexpected write")
        }
        return AttachmentBrowserRepository(RuntimeEnvironment.getApplication(), database, null) { store }
    }
}
