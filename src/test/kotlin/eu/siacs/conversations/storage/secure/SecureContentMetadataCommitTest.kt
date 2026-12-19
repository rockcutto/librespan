package eu.siacs.conversations.storage.secure

import android.content.Context
import android.content.SharedPreferences
import com.google.crypto.tink.Aead
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class SecureContentMetadataCommitTest {
    @Test
    fun readersSeeOnlyCommittedMetadataWhileWriterWaits() {
        exerciseCommit(writeSucceeds = true, initialState = SecureContentState.WRITING)
    }

    @Test
    fun failedInitialCommitRestoresBothRecordAndRelation() {
        exerciseCommit(writeSucceeds = false, initialState = SecureContentState.WRITING)
    }

    @Test
    fun bestEffortAllocationPublishesImmediatelyWithoutSynchronousCommit() {
        val ctx = RuntimeEnvironment.getApplication()
        val backing = ctx.getSharedPreferences("metadata-best-effort", Context.MODE_PRIVATE)
        val commitCalls = java.util.concurrent.atomic.AtomicInteger()
        val counting = object : SharedPreferences by backing {
            override fun edit(): SharedPreferences.Editor {
                val delegate = backing.edit()
                return object : SharedPreferences.Editor by delegate {
                    override fun commit(): Boolean {
                        commitCalls.incrementAndGet()
                        return delegate.commit()
                    }
                }
            }
        }
        val aead = object : Aead {
            override fun encrypt(plaintext: ByteArray, associatedData: ByteArray) = plaintext.copyOf()
            override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray) = ciphertext.copyOf()
        }
        val store = AccountProtectedSecureContentMetadataStore(counting, { aead }, { aead })
        val metadata = SecureContentMetadata(
            accountUuid = "account", messageUuid = "message", contentId = "content",
        )
        store.create(metadata, null)
        // ALLOCATED is published best-effort: visible immediately, without a synchronous commit.
        assertNotNull(store.find("account", "content"))
        assertEquals(listOf("content"), store.findByMessageUuid("account", "message").map { it.contentId })
        assertEquals(0, commitCalls.get())
    }

    @Test
    fun anUnconfirmedRollbackKeepsThePreviousStableImageVisible() {
        val ctx = RuntimeEnvironment.getApplication()
        val backing = ctx.getSharedPreferences("metadata-rollback-unconfirmed", Context.MODE_PRIVATE)
        val commitCalls = java.util.concurrent.atomic.AtomicInteger()
        val failingRollback = object : SharedPreferences by backing {
            override fun edit(): SharedPreferences.Editor {
                val delegate = backing.edit()
                return object : SharedPreferences.Editor by delegate {
                    override fun putString(key: String, value: String?): SharedPreferences.Editor {
                        delegate.putString(key, value)
                        return this
                    }

                    override fun putInt(key: String, value: Int): SharedPreferences.Editor {
                        delegate.putInt(key, value)
                        return this
                    }

                    override fun remove(key: String): SharedPreferences.Editor {
                        delegate.remove(key)
                        return this
                    }

                    override fun commit(): Boolean {
                        return if (commitCalls.incrementAndGet() == 1) {
                            delegate.commit()
                            false
                        } else {
                            // Simulate a rollback whose write is not applied and is not confirmed.
                            false
                        }
                    }
                }
            }
        }
        val aead = object : Aead {
            override fun encrypt(plaintext: ByteArray, associatedData: ByteArray) = plaintext.copyOf()
            override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray) = ciphertext.copyOf()
        }
        val store = AccountProtectedSecureContentMetadataStore(failingRollback, { aead }, { aead })
        val metadata = SecureContentMetadata(
            accountUuid = "account",
            messageUuid = "message",
            contentId = "content",
            state = SecureContentState.WRITING,
        )

        assertFalse(runCatching { store.create(metadata, null) }.isSuccess)
        assertEquals(2, commitCalls.get())
        assertNull(store.find("account", "content"))
        assertTrue(store.findByMessageUuid("account", "message").isEmpty())
        assertTrue(store.findByAccount("account").isEmpty())
    }

    @Test
    fun aSlowCryptoPreparationDoesNotOwnTheMetadataWriterOrCacheMonitor() {
        val ctx = RuntimeEnvironment.getApplication()
        val preferences = ctx.getSharedPreferences("metadata-crypto", Context.MODE_PRIVATE)
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val fast = object : Aead {
            override fun encrypt(plaintext: ByteArray, associatedData: ByteArray) = plaintext.copyOf()
            override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray) = ciphertext.copyOf()
        }
        val store = AccountProtectedSecureContentMetadataStore(preferences, { fast }) { account ->
            if (account == "slow") {
                entered.countDown()
                check(resume.await(5, TimeUnit.SECONDS))
            }
            fast
        }
        val pool = Executors.newFixedThreadPool(2)
        try {
            val first = pool.submit {
                store.create(SecureContentMetadata(accountUuid = "slow", contentId = "first"), null)
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            pool.submit {
                assertNull(store.find("slow", "first"))
                store.create(SecureContentMetadata(accountUuid = "other", contentId = "second"), null)
                assertNotNull(store.find("other", "second"))
            }.get(5, TimeUnit.SECONDS)
            resume.countDown()
            first.get(5, TimeUnit.SECONDS)
            assertNotNull(store.find("slow", "first"))
        } finally {
            resume.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun failedWritingReservationRestoresRecordRelationAndIncompleteMarker() {
        exerciseCommit(writeSucceeds = false, initialState = SecureContentState.WRITING)
    }

    private fun exerciseCommit(
        writeSucceeds: Boolean,
        initialState: SecureContentState = SecureContentState.WRITING,
    ) {
        val ctx = RuntimeEnvironment.getApplication()
        val backing = ctx.getSharedPreferences("metadata-commit-$initialState-$writeSucceeds", Context.MODE_PRIVATE)
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val blockOnce = AtomicBoolean(true)
        val paused = object : SharedPreferences by backing {
            override fun edit(): SharedPreferences.Editor {
                val delegate = backing.edit()
                return object : SharedPreferences.Editor by delegate {
                    override fun putString(key: String, value: String?): SharedPreferences.Editor {
                        delegate.putString(key, value)
                        return this
                    }

                    override fun commit(): Boolean {
                        val committed = delegate.commit()
                        if (!blockOnce.compareAndSet(true, false)) return committed
                        entered.countDown()
                        check(resume.await(5, TimeUnit.SECONDS))
                        return committed && writeSucceeds
                    }
                }
            }
        }
        val aead = object : Aead {
            override fun encrypt(plaintext: ByteArray, associatedData: ByteArray) = plaintext.copyOf()
            override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray) = ciphertext.copyOf()
        }
        val store = AccountProtectedSecureContentMetadataStore(paused, { aead }, { aead })
        val metadata = SecureContentMetadata(
            accountUuid = "account", messageUuid = "message", contentId = "content", state = initialState,
        )
        val pool = Executors.newFixedThreadPool(2)
        try {
            val writer = pool.submit<Boolean> {
                runCatching { store.create(metadata, null) }.isSuccess
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            pool.submit {
                assertNull(store.find("account", "content"))
                assertTrue(store.findByMessageUuid("account", "message").isEmpty())
            }.get(5, TimeUnit.SECONDS)
            resume.countDown()
            assertEquals(writeSucceeds, writer.get(5, TimeUnit.SECONDS))
            val reopened = AccountProtectedSecureContentMetadataStore(backing, { aead }, { aead })
            val expected = if (writeSucceeds) listOf("content") else emptyList()
            assertEquals(expected, reopened.findByMessageUuid("account", "message").map { it.contentId })
            assertEquals(writeSucceeds, reopened.find("account", "content") != null)
            assertEquals(writeSucceeds, reopened.incompleteRecords().any { it.contentId == "content" })
            if (!writeSucceeds) assertTrue(backing.all.keys.none { it.startsWith("incomplete.") })
        } finally {
            resume.countDown()
            pool.shutdownNow()
        }
    }
}
