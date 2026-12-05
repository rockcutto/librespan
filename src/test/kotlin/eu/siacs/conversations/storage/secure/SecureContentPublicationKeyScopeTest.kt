package eu.siacs.conversations.storage.secure

import com.google.crypto.tink.Aead
import android.content.Context
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class SecureContentPublicationKeyScopeTest {
    @Test
    fun publicationReusesTheEnvelopeOnlyUntilTheScopeCloses() {
        val decrypts = AtomicInteger()
        val store = newStore { decrypts.incrementAndGet() }
        store.metadataAeadForWrite("first")
        store.withPublicationKeyScope("first") {
            assertNotNull(store.metadataAeadForRead("first"))
            store.metadataAeadForWrite("first")
            assertNotNull(store.metadataAeadForRead("first"))
            assertEquals(1, decrypts.get())
        }
        assertNotNull(store.metadataAeadForRead("first"))
        assertEquals(2, decrypts.get())
    }

    @Test
    fun unrelatedAccountCanOpenWhileSlowEnvelopeIsRevoked() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val slowAad = SecureContentAssociatedData.forAccountMaterial("first")
        val store = newStore { aad ->
            if (aad.contentEquals(slowAad)) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        }
        store.metadataAeadForWrite("first")
        store.metadataAeadForWrite("second")
        val pool = Executors.newFixedThreadPool(2)
        try {
            val rejected = pool.submit<Aead?> { store.metadataAeadForRead("first") }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            pool.submit {
                assertNotNull(store.metadataAeadForRead("second"))
                assertTrue(store.retireAccountKeyMaterialForRemoval("first"))
            }.get(5, TimeUnit.SECONDS)
            release.countDown()
            assertNull(rejected.get(5, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    private fun newStore(onDecrypt: (ByteArray) -> Unit): PersistentSecureContentKeyMaterialStore {
        val context: Context = RuntimeEnvironment.getApplication()
        val root = object : Aead {
            override fun encrypt(plaintext: ByteArray, associatedData: ByteArray) = plaintext.copyOf()
            override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray {
                onDecrypt(associatedData)
                return ciphertext.copyOf()
            }
        }
        return PersistentSecureContentKeyMaterialStore(context, root)
    }
}
