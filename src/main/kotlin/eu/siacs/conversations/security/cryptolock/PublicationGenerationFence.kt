package eu.siacs.conversations.security.cryptolock

import java.util.concurrent.atomic.AtomicReference

/** Memory-only ordering of privacy invalidation and final opaque-index commit admission. */
internal class PublicationGenerationFence {
    private data class State(val generation: Long, val suspended: Boolean)
    private val current = AtomicReference(State(1L, false))

    fun generation(): Long = current.get().generation
    fun isSuspended(): Boolean = current.get().suspended

    fun permits(candidate: Long): Boolean {
        val state = current.get()
        return !state.suspended && state.generation == candidate
    }

    // State transitions are owned by the existing crypto runtime monitor. No I/O here.
    fun suspendAdmission() { current.updateAndGet { it.copy(suspended = true) } }
    fun invalidate() { current.updateAndGet { it.copy(generation = it.generation + 1L) } }
    fun restoreAdmission() { current.updateAndGet { it.copy(suspended = false) } }

    /**
     * Linearization point for a single already-prepared opaque-token transaction.
     * Revocation that wins before this CAS prevents admission; an already admitted SQL
     * commit may finish after revocation. No caller may read plaintext or derive tokens
     * using this permission. In particular this is NOT a crypto session lease.
     */
    fun tryAdmitCommit(candidate: Long): Boolean {
        while (true) {
            val observed = current.get()
            if (observed.suspended || observed.generation != candidate) return false
            if (current.compareAndSet(observed, observed.copy())) return true
        }
    }
}
