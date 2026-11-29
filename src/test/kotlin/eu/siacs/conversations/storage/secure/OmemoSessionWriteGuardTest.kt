package eu.siacs.conversations.storage.secure

import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test

class OmemoSessionWriteGuardTest {
    private val guard = OmemoSessionWriteGuard
    private fun begin() = guard.beginInbound("account") { true }
    private fun refused(block: () -> Unit) {
        try { block(); fail("expected typed failure") }
        catch (_: OmemoSessionVaultException) { }
    }
    private fun success() {
        begin()
        val mutation = guard.mutation("account")
        mutation.beforeWrite()
        mutation.finish(true)
        guard.expectPayloadOutcome()
        guard.noteOutcome(true)
        guard.finishInbound(true)
        assertFalse(guard.hasInboundMutation())
    }

    @Test fun ordinaryWriteCompletesWithoutStickyState() { success(); success() }

    @Test fun failureBeforeWriteAllowsNextInbound() {
        begin()
        guard.mutation("account").finish(false)
        guard.finishInbound(false)
        success()
    }

    @Test fun unknownWriteDoesNotBlockNextInbound() {
        begin()
        val mutation = guard.mutation("account")
        mutation.beforeWrite()
        mutation.finish(false)
        guard.finishInbound(false)
        assertFalse(guard.hasInboundMutation())
        success()
    }

    @Test fun swallowedWriteErrorStillAbortsCurrentStanzaOnly() {
        begin()
        val mutation = guard.mutation("account")
        mutation.beforeWrite()
        mutation.finish(false)
        refused { guard.finishInbound(true) }
        success()
    }

    @Test fun swallowedPrewriteErrorStillAbortsCurrentStanzaOnly() {
        begin()
        guard.mutation("account").finish(false)
        refused { guard.finishInbound(true) }
        success()
    }

    @Test fun failedPayloadProofIsStickyOnlyWithinCurrentStanza() {
        begin()
        val mutation = guard.mutation("account")
        mutation.beforeWrite()
        mutation.finish(true)
        guard.expectPayloadOutcome()
        guard.noteOutcome(false)
        guard.noteOutcome(true)
        refused { guard.finishInbound(true) }
        success()
    }

    @Test fun missingPayloadProofDoesNotAcknowledgeThisStanza() {
        begin()
        val mutation = guard.mutation("account")
        mutation.beforeWrite()
        mutation.finish(true)
        guard.expectPayloadOutcome()
        refused { guard.finishInbound(true) }
        success()
    }

    @Test fun keyTransportDoesNotRequireTimelineProof() {
        begin()
        val mutation = guard.mutation("account")
        mutation.beforeWrite()
        mutation.finish(true)
        guard.finishInbound(true)
        success()
    }

    @Test fun supersededAttemptCannotStartMutation() {
        val current = AtomicBoolean(true)
        guard.beginInbound("account", current::get)
        val mutation = guard.mutation("account")
        current.set(false)
        refused { mutation.beforeWrite() }
        assertFalse(mutation.writeStarted)
        mutation.finish(false)
        guard.finishInbound(false)
        success()
    }

    @Test fun standaloneFailureLeavesNoAccountLatch() {
        val mutation = guard.mutation("account")
        mutation.beforeWrite()
        mutation.finish(false)
        success()
    }

    @Test fun staleOtherAccountMutationCannotPoisonCurrentInbound() {
        begin()
        val other = guard.mutation("other")
        other.beforeWrite()
        other.finish(false)
        guard.finishInbound(true)
        success()
    }

    @Test fun mamLatchSeesFailedWriteBeforeClosingResult() {
        begin()
        val mutation = guard.mutation("account")
        mutation.beforeWrite()
        mutation.finish(false)
        assertTrue(guard.hasInboundFailure())
        refused { guard.finishInbound(true) }
        assertFalse(guard.hasInboundFailure())
    }

    @Test fun mamLatchCannotConfirmAnOtherwiseAcknowledgedPage() {
        val barrier = eu.siacs.conversations.services.MamPersistenceBarrier()
        val result = barrier.beginResult()!!
        begin()
        val mutation = guard.mutation("account")
        mutation.beforeWrite()
        mutation.finish(true)
        guard.expectPayloadOutcome()
        result.complete(true)
        if (guard.hasInboundFailure()) result.complete(false)
        result.close()
        assertFalse(barrier.finishPage())
        refused { guard.finishInbound(true) }
        success()
    }

    @Test fun mamLatchSeesUnsettledPayloadBeforeClosingResult() {
        begin()
        val mutation = guard.mutation("account")
        mutation.beforeWrite()
        mutation.finish(true)
        guard.expectPayloadOutcome()
        assertTrue(guard.hasInboundFailure())
        guard.noteOutcome(true)
        assertFalse(guard.hasInboundFailure())
        guard.noteOutcome(false)
        assertTrue(guard.hasInboundFailure())
        refused { guard.finishInbound(true) }
        success()
    }

}
