package eu.siacs.conversations.storage.secure

import eu.siacs.conversations.entities.Account
import eu.siacs.conversations.entities.Conversation
import eu.siacs.conversations.entities.Message
import eu.siacs.conversations.persistance.DatabaseBackend
import eu.siacs.conversations.xmpp.Jid
import java.io.ByteArrayInputStream
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class SecureMessageTextInvalidationTest {
    @Test
    fun messageInvalidationDrainsACachedReadBeforeClearingPresentation() {
        exerciseInvalidation(accountWide = false, checkIndependentRead = true)
    }

    @Test
    fun accountInvalidationDrainsACachedReadBeforeClearingPresentation() {
        exerciseInvalidation(accountWide = true, checkIndependentRead = false)
    }

    private fun exerciseInvalidation(accountWide: Boolean, checkIndependentRead: Boolean) {
        val account = Account(Jid.of("owner@example.org/device"), "fixture")
        val chat = Conversation("peer", account, Jid.of("peer@example.org"), Conversation.MODE_SINGLE, null)
        val message = Message(chat, "", Message.ENCRYPTION_NONE)
        message.secureMessagePayloadMode = SecureMessagePayloadMode.PROTECTED
        val other = Message(chat, "", Message.ENCRYPTION_NONE)
        other.secureMessagePayloadMode = SecureMessagePayloadMode.PROTECTED
        fun referenceFor(uuid: String) = SecureMessagePayloadReference(account.uuid, uuid, "content-" + uuid)
        val cached = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val invalidating = CountDownLatch(1)
        val stopAt = AtomicInteger(-1)
        val database = Proxy.newProxyInstance(
            DatabaseBackend::class.java.classLoader,
            arrayOf(DatabaseBackend::class.java),
        ) { _, method, args ->
            when (method.name) {
                "findSecureMessagePayloadReference" -> referenceFor(args!![1] as String)
                "isMessageRetracted" -> {
                    if (args!![1] == message.uuid && stopAt.getAndDecrement() == 0) {
                        cached.countDown()
                        check(resume.await(5, TimeUnit.SECONDS))
                    }
                    false
                }
                else -> error(method.name)
            }
        } as DatabaseBackend
        val coordinator = Proxy.newProxyInstance(
            SecureMessagePayloadCoordinator::class.java.classLoader,
            arrayOf(SecureMessagePayloadCoordinator::class.java),
        ) { _, method, args ->
            check(method.name == "openProtectedTextPayload")
            val reference = referenceFor((args!![0] as SecureMessagePayloadContext).messageUuid)
            object : SecureContentReadSession {
                override val handle = SecureContentHandle(account.uuid, reference.contentId, null)
                override var state = SecureContentReadState.OPEN
                override fun openPlaintextInputStream() = ByteArrayInputStream("cached text".toByteArray())
                override fun verifyTerminal(): SecureContentObject {
                    state = SecureContentReadState.TERMINAL_VERIFIED
                    return SecureContentObject(SecureContentMetadata(
                        accountUuid = account.uuid,
                        contentId = reference.contentId,
                        namespace = reference.namespace,
                        messageUuid = reference.messageUuid,
                        state = SecureContentState.COMMITTED,
                    ))
                }
                override fun close() = Unit
            }
        } as SecureMessagePayloadCoordinator
        val repository = SecureMessageTextRepository(coordinator, database)
        assertTrue(repository.hydrate(message))
        assertEquals("cached text", message.verifiedProtectedBodyOrNull)
        val pool = Executors.newFixedThreadPool(2)
        try {
            stopAt.set(1) // Stop the second retraction check, after retrieving the cache entry.
            val reader = pool.submit<Boolean> { repository.hydrate(message) }
            assertTrue(cached.await(5, TimeUnit.SECONDS))
            if (checkIndependentRead) {
                assertTrue(pool.submit<Boolean> { repository.hydrate(other) }.get(5, TimeUnit.SECONDS))
                assertEquals("cached text", other.verifiedProtectedBodyOrNull)
            }
            val invalidation = pool.submit {
                invalidating.countDown()
                if (accountWide) repository.invalidateAccount(account.uuid)
                else repository.invalidate(account.uuid, message.uuid)
            }
            assertTrue(invalidating.await(5, TimeUnit.SECONDS))
            assertThrows(TimeoutException::class.java) { invalidation.get(100, TimeUnit.MILLISECONDS) }
            resume.countDown()
            assertTrue(reader.get(5, TimeUnit.SECONDS))
            invalidation.get(5, TimeUnit.SECONDS)
            assertNull(message.verifiedProtectedBodyOrNull)
        } finally {
            resume.countDown()
            pool.shutdownNow()
        }
    }
}
