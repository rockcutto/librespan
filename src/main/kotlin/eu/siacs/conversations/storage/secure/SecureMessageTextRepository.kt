package eu.siacs.conversations.storage.secure

import eu.siacs.conversations.services.ContentPersistenceDiagnostics.Stage
import android.os.SystemClock
import eu.siacs.conversations.security.cryptolock.SecureContentCryptoSessionRuntimeV1
import eu.siacs.conversations.entities.Conversation
import eu.siacs.conversations.entities.Message
import eu.siacs.conversations.persistance.DatabaseBackend
import eu.siacs.conversations.services.MamDiagnostics.Reason
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.lang.ref.WeakReference
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.LinkedHashMap
import java.util.function.BooleanSupplier
import java.util.function.Consumer

data class SecureMessageSearchHydrationResult(
    val attempted: Int,
    val verified: Int,
    val failed: Int,
    val cancelled: Boolean,
)

/**
 * Production owner for protected text publication, verified presentation and bounded read cache.
 *
 * The Message DB body is cleared before initial publication. A protected Message receives text
 * only through [Message.setVerifiedProtectedBody] after a complete Store read and terminal
 * verification. Cache eviction drops only the read accelerator; it never invalidates an already
 * verified live Message presentation. RecyclerView binding never initializes or opens the Store.
 */
class SecureMessageTextRepository @JvmOverloads constructor(
    private val coordinator: SecureMessagePayloadCoordinator,
    private val databaseBackend: DatabaseBackend,
    private val maximumCachedMessages: Int = DEFAULT_CACHE_SIZE,
    private val trackEditPresentation: Boolean = false,
) {
    constructor(coordinator: SecureMessagePayloadCoordinator, databaseBackend: DatabaseBackend,
                trackEditPresentation: Boolean) :
        this(coordinator, databaseBackend, DEFAULT_CACHE_SIZE, trackEditPresentation)

    init {
        require(maximumCachedMessages > 0)
    }

    fun interface MutationLock : AutoCloseable {
        override fun close()
    }

    private val publicationLocks = SecureContentKeyedLocks<Pair<String, String>>()
    private val cleanupGate = java.util.concurrent.locks.ReentrantReadWriteLock(true)

    fun lockPublication(accountUuid: String, messageUuid: String): MutationLock {
        val producer = cleanupGate.readLock()
        producer.lock()
        val message = publicationLocks.acquire(accountUuid to messageUuid)
        return MutationLock {
            try {
                message.close()
            } finally {
                producer.unlock()
            }
        }
    }

    fun lockMutationsForCleanup(): MutationLock {
        val cleanup = cleanupGate.writeLock()
        cleanup.lock()
        return MutationLock { cleanup.unlock() }
    }

    private fun lockPublication(message: Message): MutationLock =
        lockPublication(message.conversation.account.uuid, message.uuid)

    private data class CacheKey(
        val accountUuid: String,
        val messageUuid: String,
        val contentId: String,
    )

    private data class CacheEntry(
        val text: String,
        val message: WeakReference<Message>,
        val generation: Long,
    )

    private val previewCache: LinkedHashMap<CacheKey, CacheEntry> =
        object : LinkedHashMap<CacheKey, CacheEntry>(16, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<CacheKey, CacheEntry>,
            ): Boolean =
                size > DEFAULT_PREVIEW_CACHE_SIZE
        }

    private val cache: LinkedHashMap<CacheKey, CacheEntry> =
        object : LinkedHashMap<CacheKey, CacheEntry>(16, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<CacheKey, CacheEntry>,
        ): Boolean {
            val remove = size > maximumCachedMessages
            if (remove) {
                val message = eldest.value.message.get()
                if (message != null && isConversationPreview(message)) {
                    previewCache[eldest.key] =
                        CacheEntry(eldest.value.text, WeakReference(message), eldest.value.generation)
                }
                // Cache eviction is not presentation invalidation. A live Message owns its
                // already-verified transient plaintext until an explicit lifecycle/security
                // invalidation clears it or the Message itself becomes unreachable.
            }
            return remove
        }
    }

    private fun isConversationPreview(message: Message): Boolean {
        return try {
            val conversation = message.conversation as? Conversation
            conversation != null && conversation.getLatestVisibleMessage() === message
        } catch (_: RuntimeException) {
            false
        }
    }

    /**
     * Persists a new incoming or outgoing text Message without its plaintext body, then publishes
     * and verifies the exact protected payload. The caller may send/render only after success.
     */
    @JvmOverloads
    @Throws(IOException::class)
    fun publishInitial(message: Message, failure: Consumer<Reason>? = null): SecureMessagePayloadReference =
        publishNewProtectedText(message, failure) { accountUuid ->
            databaseBackend.createProtectedTextMessage(message, accountUuid)
        }

    @Throws(IOException::class)
    fun publishMamCorrection(message: Message, admission: java.util.function.BooleanSupplier): SecureMessagePayloadReference =
        publishNewProtectedText(message, null) { accountUuid ->
            databaseBackend.createMamCorrectionPayload(message, accountUuid, admission)
        }

    private fun publishNewProtectedText(
        message: Message, failure: Consumer<Reason>?, createMetadata: (String) -> Boolean,
    ): SecureMessagePayloadReference = lockPublication(message).use {
        check(!message.hasProtectedTextPayload()) {
            "Protected text was already selected"
        }
        val utf8 = try {
            val plaintext = message.bodyForSecurePublication
                ?: throw IOException("Protected text plaintext is unavailable")
            encodeForPublication(plaintext)
        } catch (error: IOException) {
            failure?.accept(Reason.SCS_REPLAY_BODY)
            throw error
        }
        val accountUuid = message.conversation.account.uuid
        try {
            val created = try {
                persistenceStage(Stage.SCS_METADATA_WRITE) {
                    createMetadata(accountUuid)
                }
            } catch (error: RuntimeException) {
                failure?.accept(Reason.SCS_METADATA_WRITE)
                throw error
            }
            check(created) {
                failure?.accept(Reason.SCS_METADATA_REJECTED)
                "Unable to persist protected text metadata"
            }
            try {
                publishAndVerify(message, utf8, failure = failure)
            } catch (error: Exception) {
                message.secureMessagePayloadMode =
                    databaseBackend.getSecureMessagePayloadMode(accountUuid, message.uuid)
                        ?: SecureMessagePayloadMode.UNAVAILABLE
                throw if (error is IOException) error else IOException(
                    "Unable to publish protected text",
                    error,
                )
            }
        } finally {
            // Covers failures before publishAndVerify() takes ownership of the mutable buffer.
            utf8.fill(0)
        }
    }

    /** Resolve existing evidence first, or reserve a new write for the exact historical row. */
    @JvmOverloads
    fun retryInitialFromMam(replay: Message, uuid: String, smSlot: String? = null,
                            ownsStream: java.util.function.BooleanSupplier = java.util.function.BooleanSupplier { true }): Reason? = lockPublication(replay.conversation.account.uuid, uuid).use {
        val plaintext = replay.bodyForSecurePublication ?: return@use Reason.SCS_REPLAY_BODY
        val utf8 = try {
            encodeForPublication(plaintext)
        } catch (_: IOException) {
            return@use Reason.SCS_REPLAY_BODY
        }
        val account = replay.conversation.account.uuid
        try {
            if (!ownsStream.asBoolean) return@use Reason.SCS_UNAVAILABLE
            val journals = persistenceStage(Stage.SCS_RECOVERY_SCAN) {
                databaseBackend.getSecureMessagePayloadPublications(account, uuid)
            }
            if (journals.isNotEmpty()) {
                val journal = journals.singleOrNull() ?: return@use Reason.SCS_JOURNAL_CONFLICT
                val databaseCoordinator = coordinator as? DatabaseSecureMessagePayloadCoordinator
                    ?: return@use Reason.SCS_UNAVAILABLE
                val failure = persistenceStage(Stage.SCS_RECOVER_ORIGINAL) {
                    databaseCoordinator.recoverMamOriginal(replay, journal, utf8, smSlot, ownsStream)
                }
                if (failure != null) return@use failure
            }
            if (databaseBackend.getSecureMessagePayloadMode(account, uuid) == SecureMessagePayloadMode.PROTECTED) {
                if (journals.isEmpty()) return@use Reason.SCS_PAYLOAD_VERIFY
                replay.uuid = uuid
                replay.secureMessagePayloadMode = SecureMessagePayloadMode.PROTECTED
                invalidate(account, uuid)
                return@use try {
                    readAndCache(replay)
                    null
                } catch (_: Exception) {
                    Reason.SCS_PAYLOAD_VERIFY
                }
            }
            if (!ownsStream.asBoolean) return@use Reason.SCS_UNAVAILABLE
            val reserved = persistenceStage(Stage.SCS_RESERVE) {
                databaseBackend.reserveMamProtectedOriginal(replay, uuid, smSlot)
            }
            if (!reserved) {
                return@use if (smSlot == null) databaseBackend.mamOriginalReservationFailure(replay, uuid)
                else Reason.SCS_RESERVATION_REJECTED
            }
            replay.uuid = uuid
            invalidate(account, uuid)
            var failedStage = Reason.SCS_STORE_WRITE
            try {
                publishAndVerify(replay, utf8) { failedStage = it }
                null
            } catch (_: Exception) {
                failedStage
            }
        } catch (_: RuntimeException) {
            return@use Reason.SCS_RESERVATION_WRITE
        } finally {
            utf8.fill(0)
        }
    }

    fun recoverIncomingMucEdit(target: Message) = lockPublication(target).use {
        (coordinator as DatabaseSecureMessagePayloadCoordinator).recoverIncomingEdit(contextOf(target))
    }

    fun replaceIncomingMuc(target: Message, expected: SecureMessagePayloadReference, clientId: String,
                           occupantId: String?, admission: java.util.function.BooleanSupplier): SecureMessagePayloadReference = lockPublication(target).use {
        val managed = coordinator as DatabaseSecureMessagePayloadCoordinator
        val bytes = encodeForPublication(requireNotNull(target.bodyForSecurePublication))
        try {
            val session = managed.beginIncomingEdit(contextOf(target), expected) { replacement ->
                val result = databaseBackend.acceptIncomingMucEdit(target, clientId, occupantId, expected, replacement, admission)
                if (result != IncomingMucEditResult.ACCEPTED) throw IncomingMucEditResult.Rejected(result)
                true
            }
            invalidate(expected.accountUuid, expected.messageUuid)
            publishAndVerify(target, bytes, prepared = session)
        } finally {
            bytes.fill(0)
        }
    }

    /**
     * Replaces a protected payload for the same logical Message identity. The coordinator keeps
     * the old committed object until the new relation and secure search tokens are durable.
     */
    @Throws(IOException::class)
    fun replace(message: Message): SecureMessagePayloadReference = lockPublication(message).use {
        check(message.secureMessagePayloadMode == SecureMessagePayloadMode.PROTECTED) {
            "Protected text replacement requires a committed payload"
        }
        val plaintext = message.bodyForSecurePublication
            ?: throw IOException("Protected replacement plaintext is unavailable")
        val utf8 = encodeForPublication(plaintext)
        try {
            invalidate(message.conversation.account.uuid, message.uuid)
            publishAndVerify(message, utf8)
        } finally {
            // Covers failures before publishAndVerify() takes ownership of the mutable buffer.
            utf8.fill(0)
        }
    }

    @Throws(IOException::class)
    private fun publishAndVerify(
        message: Message,
        plaintext: ByteArray,
        prepared: SecureMessagePayloadWriteSession? = null,
        failure: Consumer<Reason>? = null,
    ): SecureMessagePayloadReference {
        val context = contextOf(message)
        val work = { commitAndVerify(message, context, plaintext, prepared, failure) }
        val databaseCoordinator = coordinator as? DatabaseSecureMessagePayloadCoordinator
        return if (databaseCoordinator == null) work()
        else databaseCoordinator.withPublicationKeyScope(context.accountUuid, work)
    }

    private fun commitAndVerify(
        message: Message,
        context: SecureMessagePayloadContext,
        plaintext: ByteArray,
        prepared: SecureMessagePayloadWriteSession?,
        failure: Consumer<Reason>?,
    ): SecureMessagePayloadReference {
        val session = try {
            prepared ?: persistenceStage(Stage.SCS_STORE_BEGIN) {
                coordinator.beginProtectedTextWrite(context)
            }
        } catch (error: Exception) {
            failure?.accept(Reason.SCS_STORE_BEGIN)
            throw error
        }
        val publishStartedAt = SystemClock.elapsedRealtime()
        var completed = false
        var failedStage = Reason.SCS_STORE_WRITE
        try {
            val writeStartedAt = SystemClock.elapsedRealtime()
            persistenceStage(Stage.SCS_STORE_WRITE) {
                session.openPlaintextOutputStream().use { output ->
                    // Avoid InputStream.copyTo(): it allocates an internal plaintext copy buffer that
                    // the caller cannot zeroize. RuntimeSecureContentStore validates the crypto epoch
                    // on write(ByteArray), so write the owned mutable buffer directly.
                    output.write(plaintext)
                }
            }
            SecureTextPayload.logStage(plaintext.size, "store_write", writeStartedAt)
            val commitStartedAt = SystemClock.elapsedRealtime()
            failedStage = Reason.SCS_PUBLICATION_COMMIT
            val measuredCommit = eu.siacs.conversations.services.ContentPersistenceDiagnostics.searchStart()
            try {
                persistenceStage(Stage.SCS_PUBLICATION) {
                    session.commitAndPublish(plaintext)
                }
            } finally {
                eu.siacs.conversations.services.ContentPersistenceDiagnostics.searchEnd(
                    eu.siacs.conversations.services.ContentPersistenceDiagnostics.SearchStage.SCS_PUBLISH_TOTAL,
                    measuredCommit,
                )
            }
            SecureTextPayload.logStage(plaintext.size, "store_commit", commitStartedAt)
            completed = true
            failedStage = Reason.SCS_PAYLOAD_VERIFY
            message.secureMessagePayloadMode = SecureMessagePayloadMode.PROTECTED
            val measuredVerify = eu.siacs.conversations.services.ContentPersistenceDiagnostics.searchStart()
            return try {
                readAndCache(message)
            } finally {
                eu.siacs.conversations.services.ContentPersistenceDiagnostics.searchEnd(
                    eu.siacs.conversations.services.ContentPersistenceDiagnostics.SearchStage.SCS_VERIFY_TOTAL,
                    measuredVerify,
                )
            }
        } catch (error: Exception) {
            failure?.accept(failedStage)
            val category = if (error is IOException) "io" else "runtime"
            SecureTextPayload.logStage(plaintext.size, "store_publish", publishStartedAt, category)
            throw error
        } finally {
            if (!completed) {
                try {
                    session.abort()
                } catch (_: Exception) {
                    // Durable coordinator evidence remains authoritative.
                }
            }
            // This UTF-8 publication buffer is mutable and owned by this call. The resident
            // presentation String cannot be zeroized on ART, but no plaintext byte copy needs to
            // survive publication/verification.
            plaintext.fill(0)
        }
    }

    /**
     * Loads classification using one metadata query, then decrypts only the bounded loaded page.
     * Callers invoke this on a repository/database worker before publishing the page to UI.
     */
    fun hydrateLoadedPage(messages: List<Message>) {
        hydratePage(messages, pinPreview = false)
    }

    fun hydrateConversationPreviews(messages: List<Message>) {
        hydratePage(messages, pinPreview = true)
    }

    private fun hydratePage(
        messages: List<Message>,
        pinPreview: Boolean,
    ) {
        if (messages.isEmpty()) return
        SecureColdStartPerfTrace.increment("secure_text_pages", 1)
        SecureColdStartPerfTrace.increment("secure_text_candidates", messages.size.toLong())
        val byAccount = messages.groupBy { it.conversation.account.uuid }
        byAccount.forEach { (accountUuid, accountMessages) ->
            val modeLoadStarted = System.nanoTime()
            databaseBackend.loadSecureMessagePayloadModes(accountUuid, accountMessages)
            SecureColdStartPerfTrace.stage(
                "secure_text_mode_load",
                System.nanoTime() - modeLoadStarted,
            )
            val protectedMessages =
                accountMessages.filter {
                    !it.isRetracted &&
                        it.secureMessagePayloadMode == SecureMessagePayloadMode.PROTECTED
                }
            SecureColdStartPerfTrace.increment(
                "secure_text_protected",
                protectedMessages.size.toLong(),
            )

            // Preview-first cold start may hand this repository the exact same resident Message
            // again when the full conversation page is restored. Its body has already reached
            // authenticated terminal verification, so repeating the repository/coordinator path
            // adds DB/reference work without strengthening the security decision.
            val alreadyVerified =
                protectedMessages.count { it.hasVerifiedProtectedBody() }
            if (alreadyVerified > 0) {
                SecureColdStartPerfTrace.increment(
                    "secure_text_verified_reused",
                    alreadyVerified.toLong(),
                )
            }
            if (pinPreview) {
                protectedMessages
                    .asSequence()
                    .filter { it.hasVerifiedProtectedBody() }
                    .forEach { pinVerifiedPreview(it) }
            }
            val messagesToRead =
                protectedMessages.filterNot { it.hasVerifiedProtectedBody() }
            SecureColdStartPerfTrace.increment(
                "secure_text_reads",
                messagesToRead.size.toLong(),
            )

            if (messagesToRead.isNotEmpty()) {
                val readStarted = System.nanoTime()
                val planStarted = System.nanoTime()
                val readPlan =
                    (coordinator as? DatabaseSecureMessagePayloadCoordinator)
                        ?.beginProtectedTextReadPlan(
                            accountUuid,
                            messagesToRead.map { it.uuid },
                        )
                SecureColdStartPerfTrace.stage(
                    "secure_text_read_plan",
                    System.nanoTime() - planStarted,
                )
                if (readPlan != null) {
                    SecureColdStartPerfTrace.increment("secure_text_read_scopes", 1)
                }

                // Busy MUC catch-up can overlap with cache eviction and read-plan lifetime changes.
                // A single transient miss used to leave the resident Message body-less until the
                // conversation was reopened. Keep the first pass batched, then retry only the
                // failed identities once through a fresh per-message lookup/open path. This stays
                // fail-closed: no durable/plaintext fallback is introduced, and a second failure
                // still leaves the protected body unavailable.
                val failedReads = ArrayList<Message>()
                try {
                    messagesToRead.forEach {
                        try {
                            readAndCache(it, readPlan, pinPreview)
                        } catch (_: Exception) {
                            SecureColdStartPerfTrace.increment("secure_text_read_failures", 1)
                            it.clearVerifiedProtectedBody()
                            failedReads.add(it)
                        }
                    }
                } finally {
                    readPlan?.close()
                }

                if (failedReads.isNotEmpty()) {
                    SecureColdStartPerfTrace.increment(
                        "secure_text_read_retry_attempts",
                        failedReads.size.toLong(),
                    )
                    var recovered = 0L
                    var retryFailures = 0L
                    failedReads.forEach {
                        try {
                            // Deliberately bypass the old shared read plan. Re-resolve the durable
                            // relation and open a fresh verified session for this identity.
                            readAndCache(it, readPlan = null, pinPreview = pinPreview)
                            recovered += 1
                        } catch (_: Exception) {
                            retryFailures += 1
                            it.clearVerifiedProtectedBody()
                        }
                    }
                    if (recovered > 0) {
                        SecureColdStartPerfTrace.increment(
                            "secure_text_read_retry_recovered",
                            recovered,
                        )
                    }
                    if (retryFailures > 0) {
                        SecureColdStartPerfTrace.increment(
                            "secure_text_read_retry_failures",
                            retryFailures,
                        )
                    }
                }

                SecureColdStartPerfTrace.stage(
                    "secure_text_read_verify",
                    System.nanoTime() - readStarted,
                )
            }
        }
    }

    /**
     * Search verification keeps plaintext on the short-lived result Message only and does not add
     * those objects to the presentation LRU. This prevents one 300-result search from evicting its
     * own earlier results or unrelated resident conversation messages.
     */
    @JvmOverloads
    fun hydrateSearchPage(
        messages: List<Message>,
        cancelled: BooleanSupplier = BooleanSupplier { false },
    ): SecureMessageSearchHydrationResult {
        if (messages.isEmpty()) {
            return SecureMessageSearchHydrationResult(0, 0, 0, cancelled.getAsBoolean())
        }
        var attempted = 0
        var verified = 0
        var failed = 0
        val byAccount = messages.groupBy { it.conversation.account.uuid }
        byAccount.forEach accountLoop@{ (accountUuid, accountMessages) ->
            if (cancelled.getAsBoolean()) {
                return SecureMessageSearchHydrationResult(attempted, verified, failed, true)
            }
            try {
                databaseBackend.loadSecureMessagePayloadModes(accountUuid, accountMessages)
            } catch (_: Exception) {
                accountMessages.forEach { it.clearVerifiedProtectedBody() }
                attempted += accountMessages.size
                failed += accountMessages.size
                return@accountLoop
            }
            accountMessages
                .asSequence()
                .filter {
                    !it.isRetracted &&
                        it.secureMessagePayloadMode == SecureMessagePayloadMode.PROTECTED
                }
                .forEach {
                    if (cancelled.getAsBoolean()) {
                        return SecureMessageSearchHydrationResult(attempted, verified, failed, true)
                    }
                    attempted += 1
                    try {
                        readForSearch(it)
                        verified += 1
                    } catch (_: Exception) {
                        failed += 1
                        it.clearVerifiedProtectedBody()
                    }
                }
        }
        return SecureMessageSearchHydrationResult(attempted, verified, failed, false)
    }

    /**
     * Returns the current body for an unclassified message. Protected text stays available only while its
     * verified cache entry owns the Message; otherwise it is read and terminally verified again.
     */
    fun resolveForTransport(message: Message): String? = lockPublication(message).use {
        try {
            rejectDurablyRetracted(message)
        } catch (_: IOException) {
            return@use null
        }
        val mode = message.secureMessagePayloadMode
        if (mode == null) return@use message.body
        if (mode != SecureMessagePayloadMode.PROTECTED) return@use null
        if (message.hasVerifiedProtectedBody()) return@use message.body
        try {
            readAndCache(message)
            message.body
        } catch (_: Exception) {
            message.clearVerifiedProtectedBody()
            null
        }
    }

    @Throws(IOException::class)
    fun hydrate(message: Message): Boolean {
        if (message.isRetracted ||
            message.secureMessagePayloadMode != SecureMessagePayloadMode.PROTECTED) {
            return false
        }
        readAndCache(message)
        return true
    }

    fun invalidate(accountUuid: String, messageUuid: String) {
        lockPublication(accountUuid, messageUuid).use {
            invalidateCached { it.accountUuid == accountUuid && it.messageUuid == messageUuid }
        }
    }

    fun invalidateConversation(accountUuid: String, messageUuids: Iterable<String>) {
        messageUuids.forEach { invalidate(accountUuid, it) }
    }

    fun invalidateAccount(accountUuid: String) {
        lockMutationsForCleanup().use {
            invalidateCached { it.accountUuid == accountUuid }
        }
    }

    /** Drops all repository-owned plaintext after High Security retires the active key. */
    fun clearTransientPlaintext() {
        invalidateCached { true }
    }

    private inline fun invalidateCached(matches: (CacheKey) -> Boolean) {
        val affected = synchronized(this) {
            val messages = mutableSetOf<Message>()
            for (entries in listOf(cache, previewCache)) {
                val iterator = entries.entries.iterator()
                while (iterator.hasNext()) {
                    val entry = iterator.next()
                    if (matches(entry.key)) {
                        entry.value.message.get()?.let(messages::add)
                        iterator.remove()
                    }
                }
            }
            messages
        }
        affected.forEach { it.clearVerifiedProtectedBody() }
    }

    private fun encodeForPublication(plaintext: String): ByteArray {
        val startedAt = SystemClock.elapsedRealtime()
        try {
            return SecureTextPayload.encodeUtf8(plaintext).also {
                SecureTextPayload.logStage(it.size, "utf8_encode", startedAt)
            }
        } catch (error: IOException) {
            val payloadBytes = (error as? SecureTextPayloadTooLargeException)?.observedBytes ?: 0
            val category =
                if (error is SecureTextPayloadTooLargeException) "oversize" else "invalid_utf8"
            SecureTextPayload.logStage(payloadBytes, "utf8_encode", startedAt, category)
            throw error
        }
    }

    @Throws(IOException::class)
    private fun readAndCache(
        message: Message,
        readPlan: SecureMessagePayloadReadPlan? = null,
        pinPreview: Boolean = false,
    ): SecureMessagePayloadReference =
        lockPublication(message).use {
            persistenceStage(Stage.SCS_VERIFY) {
                try {
                    readVerified(message, cacheResult = true, readPlan = readPlan, pinPreview = pinPreview)
                } catch (error: Exception) {
                    message.clearVerifiedProtectedBody()
                    throw error
                }
            }
        }

    @Throws(IOException::class)
    private fun readForSearch(message: Message): SecureMessagePayloadReference =
        lockPublication(message).use {
            persistenceStage(Stage.SCS_VERIFY) {
                readVerified(message, cacheResult = false, readPlan = null)
            }
        }

    /**
     * A resident Message may predate an atomic SQLCipher retirement.
     * Consult durable state before using or publishing SCS plaintext.
     */
    @Throws(IOException::class)
    private fun rejectDurablyRetracted(message: Message) {
        val accountUuid = message.conversation.account.uuid
        val messageUuid = message.uuid

        if (message.isRetracted ||
            databaseBackend.isMessageRetracted(accountUuid, messageUuid)) {
            message.markRetracted()
            invalidate(accountUuid, messageUuid)
            throw IOException("Retracted message content is unavailable")
        }
    }

    @Throws(IOException::class)
    private fun readVerified(
        message: Message,
        cacheResult: Boolean,
        readPlan: SecureMessagePayloadReadPlan?,
        pinPreview: Boolean = false,
    ): SecureMessagePayloadReference {
        rejectDurablyRetracted(message)
        val generation = SecureContentCryptoSessionRuntimeV1.presentationGeneration()
        val context = contextOf(message)
        val persistedReference =
            if (readPlan != null) {
                readPlan.referenceFor(context.messageUuid)
                    ?: run {
                        SecureColdStartPerfTrace.increment(
                            "secure_text_failure_plan_reference_missing",
                            1,
                        )
                        throw IOException("Secure protected text payload is unavailable")
                    }
            } else {
                databaseBackend.findSecureMessagePayloadReference(
                    context.accountUuid,
                    context.messageUuid,
                ).also { reference ->
                    if (reference == null) {
                        SecureColdStartPerfTrace.increment(
                            "secure_text_failure_retry_relation_missing",
                            1,
                        )
                    }
                }
            }
        if (persistedReference != null) {
            val key =
                CacheKey(
                    persistedReference.accountUuid,
                    persistedReference.messageUuid,
                    persistedReference.contentId,
                )
            val cached = synchronized(this) { cache[key] ?: previewCache[key] }
            if (cached != null && cached.generation == generation) {
                rejectDurablyRetracted(message)
                if (readPlan != null &&
                    databaseBackend.findSecureMessagePayloadReference(context.accountUuid, context.messageUuid) != persistedReference
                ) {
                    throw IOException("Secure protected text payload has changed")
                }
                applyVerifiedBody(message, cached.text, persistedReference, generation)
                rejectDurablyRetracted(message)
                val refreshedEntry = CacheEntry(cached.text, WeakReference(message), generation)
                synchronized(this) {
                    checkPresentationGeneration(generation)
                    cache[key] = refreshedEntry
                    if (pinPreview) previewCache[key] = refreshedEntry
                }
                return persistedReference
            }
        }
        val session =
            readPlan?.open(context)
                ?: coordinator.openProtectedTextPayload(context)
        val startedAt = SystemClock.elapsedRealtime()
        var payloadBytes = 0
        var plaintextBytes: ByteArray? = null
        try {
            plaintextBytes = session.openPlaintextInputStream().use { input ->
                val output = WipingByteArrayOutputStream(8 * 1024)
                val buffer = ByteArray(8 * 1024)
                try {
                    var total = 0
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count == 0) continue
                        payloadBytes = total + count
                        if (count > SecureTextPayload.MAXIMUM_BYTES - total) {
                            throw IOException("Protected text exceeds bounded text limit")
                        }
                        output.write(buffer, 0, count)
                        total += count
                    }
                    output.toByteArray()
                } finally {
                    buffer.fill(0)
                    output.wipe()
                }
            }
            val bytes = plaintextBytes
                ?: throw IOException("Protected text plaintext is unavailable")
            payloadBytes = bytes.size
            val snapshot = session.verifyTerminal()
            val text = StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
            val reference = SecureMessagePayloadReference(
                context.accountUuid,
                context.messageUuid,
                snapshot.handle.contentId,
                snapshot.metadata.namespace,
            )
            rejectDurablyRetracted(message)
            if ((readPlan != null || persistedReference != reference) &&
                databaseBackend.findSecureMessagePayloadReference(context.accountUuid, context.messageUuid) != reference
            ) {
                throw IOException("Secure protected text payload has changed")
            }
            applyVerifiedBody(message, text, reference, generation)
            rejectDurablyRetracted(message)
            if (cacheResult) {
                val key =
                    CacheKey(
                        reference.accountUuid,
                        reference.messageUuid,
                        reference.contentId,
                    )
                val entry = CacheEntry(text, WeakReference(message), generation)
                synchronized(this) {
                    checkPresentationGeneration(generation)
                    cache[key] = entry
                    if (pinPreview) previewCache[key] = entry
                }
            }
            SecureTextPayload.logStage(payloadBytes, "store_read_verify", startedAt)
            return reference
        } catch (error: Exception) {
            val category = if (error is IOException) "io" else "runtime"
            SecureTextPayload.logStage(payloadBytes, "store_read_verify", startedAt, category)
            throw if (error is IOException) error else IOException(
                "Protected text is unavailable",
                error,
            )
        } finally {
            plaintextBytes?.fill(0)
            try {
                session.close()
            } catch (_: Exception) {
            }
        }
    }

    @Synchronized
    private fun pinVerifiedPreview(message: Message) {
        if (message.isRetracted) return
        val accountUuid = message.conversation.account.uuid
        val cached =
            cache.entries.firstOrNull {
                it.key.accountUuid == accountUuid && it.key.messageUuid == message.uuid
            } ?: previewCache.entries.firstOrNull {
                it.key.accountUuid == accountUuid && it.key.messageUuid == message.uuid
            }
        if (cached != null && SecureContentCryptoSessionRuntimeV1.permitsPublicationGeneration(cached.value.generation)) {
            previewCache[cached.key] =
                CacheEntry(cached.value.text, WeakReference(message), cached.value.generation)
        }
    }

    private fun applyVerifiedBody(
        message: Message,
        text: String,
        reference: SecureMessagePayloadReference,
        generation: Long,
    ) {
        synchronized(message) {
            if (message.isModerated || message.isRetracted) return
            checkPresentationGeneration(generation)
            if (trackEditPresentation) {
                message.setVerifiedEditPresentation(text, reference, generation)
            } else {
                message.setVerifiedProtectedBody(text)
            }
        }
    }

    private fun checkPresentationGeneration(generation: Long) {
        if (!SecureContentCryptoSessionRuntimeV1.permitsPublicationGeneration(generation)) {
            throw IOException("Protected edit presentation was revoked")
        }
    }

    private fun contextOf(message: Message): SecureMessagePayloadContext =
        SecureMessagePayloadContext(
            accountUuid = message.conversation.account.uuid,
            messageUuid = message.uuid,
        )

    private class WipingByteArrayOutputStream(size: Int) : ByteArrayOutputStream(size) {
        fun wipe() {
            buf.fill(0)
            reset()
        }
    }

    companion object {
        const val DEFAULT_CACHE_SIZE = 256
        const val DEFAULT_PREVIEW_CACHE_SIZE = 128
    }
}
