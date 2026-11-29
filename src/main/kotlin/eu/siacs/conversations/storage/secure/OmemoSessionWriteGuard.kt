// SPDX-License-Identifier: MPL-2.0
package eu.siacs.conversations.storage.secure

import java.util.function.BooleanSupplier

/** Per-stanza observations only. No account quarantine, persistent intent or retry latch.
 * An ambiguous write is diagnosed and aborts the current stanza. The next connection
 * may retry using the existing vault; a repeated decrypt is not guaranteed to succeed.
 */
object OmemoSessionWriteGuard {
    private class Inbound(val account: String, val isCurrent: BooleanSupplier) {
        var writeStarted = false
        var failed = false
        var mutationFailed = false
        var payloadExpected = false
        var payloadSettled = false
    }

    private val inbound = ThreadLocal<Inbound>()

    @JvmStatic
    fun beginInbound(account: String, isCurrent: BooleanSupplier) {
        if (inbound.get() != null) throw OmemoSessionVaultException("INBOUND_NESTED")
        if (!isCurrent.asBoolean) throw OmemoSessionVaultException("INBOUND_SUPERSEDED")
        inbound.set(Inbound(account, isCurrent))
    }

    @JvmStatic
    fun expectPayloadOutcome() {
        inbound.get()?.let { scope ->
            scope.payloadExpected = true
            scope.payloadSettled = false
        }
    }

    @JvmStatic
    fun hasInboundMutation(): Boolean = inbound.get()?.writeStarted == true

    @JvmStatic
    fun noteOutcome(durableOrPolicySkip: Boolean) {
        val scope = inbound.get() ?: return
        if (!scope.payloadExpected) return
        if (durableOrPolicySkip) scope.payloadSettled = true else scope.failed = true
    }

    /** Latch the same failure before a MAM result is closed. Later SM handling is not proof of persistence. */
    @JvmStatic
    fun hasInboundFailure(): Boolean {
        val scope = inbound.get() ?: return false
        return scope.mutationFailed || (scope.writeStarted &&
            (scope.failed || (scope.payloadExpected && !scope.payloadSettled)))
    }

    @JvmStatic
    fun finishInbound(handlerReturned: Boolean) {
        val scope = inbound.get() ?: return
        // Always release the thread-local scope, including on failure or supersession.
        inbound.remove()
        val success = handlerReturned && !scope.failed && !scope.mutationFailed &&
            (!scope.payloadExpected || scope.payloadSettled)
        if (!success && scope.writeStarted) {
            if (handlerReturned) throw OmemoSessionVaultException("INBOUND_OUTCOME_UNCERTAIN")
        } else if (handlerReturned && scope.mutationFailed) {
            throw OmemoSessionVaultException("INBOUND_WRITE_REFUSED")
        }
    }

    internal fun mutation(account: String): Mutation {
        val scope = inbound.get()?.takeIf { it.account == account }
        return object : Mutation {
            override var writeStarted = false
                private set

            override fun beforeWrite() {
                if (scope != null && !scope.isCurrent.asBoolean) {
                    throw OmemoSessionVaultException("INBOUND_SUPERSEDED")
                }
                writeStarted = true
                scope?.writeStarted = true
            }

            override fun finish(success: Boolean) {
                if (!success) {
                    scope?.mutationFailed = true
                }
            }
        }
    }

    internal interface Mutation {
        val writeStarted: Boolean
        fun beforeWrite()
        fun finish(success: Boolean)
    }
}
