package eu.siacs.conversations.security.cryptolock

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class PublicationGenerationFenceTest {
    @Test fun revocationBeforeCommitAdmissionRejectsOldGenerationEvenAfterRestore() {
        val fence = PublicationGenerationFence()
        val old = fence.generation()
        assertTrue(fence.permits(old))
        fence.suspendAdmission()
        assertFalse(fence.tryAdmitCommit(old))
        fence.invalidate()
        fence.restoreAdmission()
        assertFalse(fence.tryAdmitCommit(old))
        assertTrue(fence.tryAdmitCommit(fence.generation()))
    }

    @Test fun admittedOpaqueCommitDoesNotMakeRevocationWaitForIo() {
        val fence = PublicationGenerationFence()
        val old = fence.generation()
        val admitted = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val commit = pool.submit<Boolean> {
                check(fence.tryAdmitCommit(old))
                admitted.countDown()
                finish.await(5, TimeUnit.SECONDS)
            }
            assertTrue(admitted.await(5, TimeUnit.SECONDS))
            pool.submit { fence.suspendAdmission(); fence.invalidate() }.get(5, TimeUnit.SECONDS)
            assertFalse(fence.tryAdmitCommit(old))
            assertFalse(commit.isDone)
            finish.countDown()
            assertTrue(commit.get(5, TimeUnit.SECONDS))
        } finally {
            finish.countDown()
            pool.shutdownNow()
        }
    }
}
