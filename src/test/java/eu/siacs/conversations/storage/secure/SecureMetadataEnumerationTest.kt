// Copyright (c) 2026 rockcutto
// SPDX-License-Identifier: MPL-2.0
// Provenance: NATIVE-ANDROID

package eu.siacs.conversations.storage.secure

import android.content.Context
import com.google.crypto.tink.subtle.AesGcmJce
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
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
@Config(manifest = Config.NONE, sdk = [34], application = android.app.Application::class)
class SecureMetadataEnumerationTest {
    private fun duringScan(
        readers: Int,
        revoke: Boolean = false,
        change: (AccountProtectedSecureContentMetadataStore) -> Unit,
    ) {
        val prefs = RuntimeEnvironment.getApplication()
            .getSharedPreferences("enumeration-test", Context.MODE_PRIVATE)
        check(prefs.edit().clear().commit())
        val key = AesGcmJce(ByteArray(32) { it.toByte() })
        val arrived = CountDownLatch(readers)
        val release = CountDownLatch(1)
        val resolves = AtomicInteger()
        val store = AccountProtectedSecureContentMetadataStore(
            prefs,
            {
                if (resolves.incrementAndGet() <= readers) {
                    arrived.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                }
                key
            },
            { key },
        )
        store.create(SecureContentMetadata("a", "old", messageUuid = "m"), "first")
        store.resetAuthenticatedState()
        val pool = Executors.newFixedThreadPool(readers)
        try {
            val results = List(readers) {
                pool.submit<List<SecureContentMetadataRecord>> { store.findByAccount("a") }
            }
            assertTrue(arrived.await(10, TimeUnit.SECONDS))
            change(store)
            release.countDown()
            for (result in results) {
                if (revoke) {
                    val error = assertThrows(ExecutionException::class.java) {
                        result.get(10, TimeUnit.SECONDS)
                    }
                    assertTrue(error.cause is AccountProtectedSecureContentMetadataStore.SnapshotRevoked)
                } else {
                    val actual = result.get(10, TimeUnit.SECONDS)
                    val fresh = AccountProtectedSecureContentMetadataStore(prefs, { key }, { key })
                    assertEquals(fresh.findByAccount("a").sortedBy { it.contentId }, actual.sortedBy { it.contentId })
                    assertEquals(fresh.allRecords().toSet(), store.allRecords().toSet())
                    assertEquals(fresh.findByMessageUuid("a", "m"), store.findByMessageUuid("a", "m"))
                }
            }
            if (revoke) {
                val before = resolves.get()
                assertEquals("old", store.findByAccount("a").single().contentId)
                assertTrue(resolves.get() > before)
            }
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun twoReadersSeeCommittedChangesAcrossAccounts() = duringScan(2) { store ->
        assertTrue(store.updateStorageLocator("a", "old", "new"))
        assertTrue(store.updateState("a", "old", SecureContentState.COMMITTED))
        store.create(SecureContentMetadata("a", "second", messageUuid = "m"), null)
        store.create(SecureContentMetadata("b", "old"), null)
    }

    @Test fun deletionCannotBeResurrected() = duringScan(1) { store ->
        assertTrue(store.deleteMetadata("a", "old"))
    }

    @Test fun deleteAndRecreateUsesLatestRelation() = duringScan(1) { store ->
        assertTrue(store.deleteMetadata("a", "old"))
        store.create(SecureContentMetadata("a", "old", messageUuid = "other"), "replacement")
    }

    @Test fun resetRejectsEveryInFlightScan() = duringScan(2, revoke = true) { store ->
        store.resetAuthenticatedState()
    }

    @Test fun indexedPageResolvesOnlyItsAccountAndRejectsRevokedScope() {
        val prefs = RuntimeEnvironment.getApplication()
            .getSharedPreferences("gallery-index-test", Context.MODE_PRIVATE)
        check(prefs.edit().clear().commit())
        val key = AesGcmJce(ByteArray(32) { it.toByte() })
        val resolved = mutableListOf<String>()
        val store = AccountProtectedSecureContentMetadataStore(prefs, { resolved.add(it); key }, { key })
        store.create(SecureContentMetadata("a", "one", messageUuid = "m1"), null)
        store.create(SecureContentMetadata("a", "two", messageUuid = "m2"), null)
        store.create(SecureContentMetadata("b", "other", messageUuid = "m1"), null)
        assertTrue(store.backfillMessageRelationIndexIfNeeded())
        store.resetAuthenticatedState()
        resolved.clear()
        store.beginReadScope("a").use { scope ->
            assertTrue(scope.byMessage("absent").isEmpty())
            assertTrue(resolved.isEmpty())
            assertEquals("one", scope.byMessage("m1").single().contentId)
            assertEquals("two", scope.byMessage("m2").single().contentId)
            assertEquals(listOf("a"), resolved)
            store.resetAuthenticatedState()
            assertThrows(AccountProtectedSecureContentMetadataStore.SnapshotRevoked::class.java) {
                scope.byMessage("m1")
            }
        }
    }

    @Test fun preIndexGalleryReusesAuthenticatedSnapshotAcrossPages() {
        val prefs = RuntimeEnvironment.getApplication()
            .getSharedPreferences("gallery-legacy-test", Context.MODE_PRIVATE)
        check(prefs.edit().clear().commit())
        val key = AesGcmJce(ByteArray(32) { it.toByte() })
        val reads = AtomicInteger()
        val store = AccountProtectedSecureContentMetadataStore(prefs, { reads.incrementAndGet(); key }, { key })
        store.create(SecureContentMetadata("a", "one", messageUuid = "m"), null)
        store.resetAuthenticatedState()
        repeat(2) {
            store.beginReadScope("a").use { scope ->
                assertEquals("one", scope.byMessage("m").single().contentId)
            }
        }
        assertEquals(1, reads.get())
    }
}
