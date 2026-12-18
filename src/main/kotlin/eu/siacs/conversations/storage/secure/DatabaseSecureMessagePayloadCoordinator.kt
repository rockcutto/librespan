package eu.siacs.conversations.storage.secure

import eu.siacs.conversations.services.ContentPersistenceDiagnostics.Stage
import android.util.Log
import android.os.Looper
import eu.siacs.conversations.security.cryptolock.SecureContentCryptoSessionRuntimeV1
import eu.siacs.conversations.entities.Account
import eu.siacs.conversations.entities.Conversation
import eu.siacs.conversations.entities.Message
import eu.siacs.conversations.services.MamDiagnostics.Reason
import eu.siacs.conversations.entities.OwnEditOpening
import im.conversations.android.xmpp.model.correction.Replace
import im.conversations.android.xmpp.model.stanza.Message as Packet
import im.conversations.android.xmpp.model.unique.OriginId
import eu.siacs.conversations.Config
import eu.siacs.conversations.persistance.FirstArchivedEdit
import eu.siacs.conversations.persistance.LocalRevisionReplay
import eu.siacs.conversations.persistance.DatabaseBackend
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.function.BooleanSupplier
import eu.siacs.conversations.services.ContentPersistenceDiagnostics as SearchDiagnostics
import eu.siacs.conversations.services.ContentPersistenceDiagnostics.SearchStage

/**
 * Database-backed coordinator for future protected message payloads.
 *
 * It is deliberately unreferenced by the legacy parser/generator/UI. The coordinator creates a
 * Store-private object and records non-plaintext publication evidence before Store commit. A
 * Message DB relation is published only after that exact object is COMMITTED.
 */
class DatabaseSecureMessagePayloadCoordinator @JvmOverloads constructor(
    private val store: SecureContentStore,
    private val databaseBackend: DatabaseBackend,
    private val searchCoordinator: SecureMessageSearchCoordinator? = null,
    private val onInitialSearchIndexDeferred: Runnable? = null,
) : SecureMessagePayloadCoordinator {

    // Separate from locks used by the public read/cache and privacy paths.
    private val editFinalizationLock = Any()
    private val activeTypedPublications = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private val mediaCoordinator = SecureMessageMediaCoordinator(store)

    internal fun <T> withPublicationKeyScope(accountUuid: String, work: () -> T): T {
        val runtime = store as? RuntimeSecureContentStore
        return if (runtime == null) work() else runtime.withPublicationKeyScope(accountUuid, work)
    }

    @Synchronized
    override fun beginWrite(context: SecureMessagePayloadContext): SecureMessagePayloadWriteSession =
        beginWriteInternal(
            context,
            outgoingTextModeTracked = false,
            previousReference = null,
        )

    @Synchronized
    override fun beginOutgoingTextWrite(
        context: SecureOutgoingTextPayloadContext,
    ): SecureMessagePayloadWriteSession {
        require(
            databaseBackend.isOutgoingTextMessageForAccount(
                context.accountUuid,
                context.messageUuid,
            ),
        ) {
            "Secure outgoing text payload requires a persisted account-owned outgoing text message"
        }
        check(
            databaseBackend.claimSecureMessagePayloadMode(
                context.accountUuid,
                context.messageUuid,
                SecureMessagePayloadMode.PENDING,
            ),
        ) {
            "Secure outgoing text payload already has a protected classification"
        }
        return try {
            beginWriteInternal(
                context.asPayloadContext(),
                outgoingTextModeTracked = true,
                previousReference = null,
            )
        } catch (error: Exception) {
            databaseBackend.updateSecureMessagePayloadMode(
                context.accountUuid,
                context.messageUuid,
                SecureMessagePayloadMode.UNAVAILABLE,
            )
            throw error
        }
    }

    override fun beginProtectedTextWrite(
        context: SecureMessagePayloadContext,
    ): SecureMessagePayloadWriteSession {
        require(databaseBackend.isTextMessageForAccount(context.accountUuid, context.messageUuid)) {
            "Secure protected text payload requires an account-owned text message"
        }
        val mode = databaseBackend.getSecureMessagePayloadMode(
            context.accountUuid,
            context.messageUuid,
        )
        check(mode == SecureMessagePayloadMode.PENDING || mode == SecureMessagePayloadMode.PROTECTED) {
            "Secure protected text payload is not durably selected"
        }
        val previous = databaseBackend.findSecureMessagePayloadReference(
            context.accountUuid,
            context.messageUuid,
        )
        check((mode == SecureMessagePayloadMode.PENDING) == (previous == null)) {
            "Secure protected text classification conflicts with its relation"
        }
        return beginWriteInternal(
            context,
            outgoingTextModeTracked = true,
            previousReference = previous,
            initialProtectedText = mode == SecureMessagePayloadMode.PENDING,
        )
    }

    @Synchronized
    override fun outgoingTextPayloadMode(
        context: SecureOutgoingTextPayloadContext,
    ): SecureMessagePayloadMode? {
        if (!databaseBackend.isOutgoingTextMessageForAccount(
                context.accountUuid,
                context.messageUuid,
            )
        ) {
            return null
        }
        return databaseBackend.getSecureMessagePayloadMode(
            context.accountUuid,
            context.messageUuid,
        )
    }

    @Synchronized
    override fun protectedTextPayloadMode(
        context: SecureMessagePayloadContext,
    ): SecureMessagePayloadMode? {
        if (!databaseBackend.isTextMessageForAccount(context.accountUuid, context.messageUuid)) {
            return null
        }
        return databaseBackend.getSecureMessagePayloadMode(
            context.accountUuid,
            context.messageUuid,
        )
    }

    internal fun recoverIncomingEdit(context: SecureMessagePayloadContext) {
        for (journal in databaseBackend.getSecureMessagePayloadPublications(context.accountUuid, context.messageUuid)) {
            if (journal.publicationId.startsWith("incoming-muc/")) completePublicationRecovery(journal)
        }
    }

    internal fun beginIncomingEdit(context: SecureMessagePayloadContext, expected: SecureMessagePayloadReference,
                                  accept: (SecureMessagePayloadReference) -> Boolean): SecureMessagePayloadWriteSession {
        require(expected.accountUuid == context.accountUuid && expected.messageUuid == context.messageUuid)
        check(databaseBackend.getSecureMessagePayloadPublications(context.accountUuid, context.messageUuid).isEmpty())
        check(databaseBackend.findSecureMessagePayloadReference(context.accountUuid, context.messageUuid) == expected)
        return beginWriteInternal(context, true, expected, incomingAcceptance = accept)
    }

    /** Dormant worker entry. The caller must already have admitted this exact MUC event. */
    internal fun beginFirstArchivedEdit(
        previous: SecureMessagePayloadReference,
        edit: FirstArchivedEdit,
    ): SecureMessagePayloadWriteSession {
        requireLocalWorker()
        val context = SecureMessagePayloadContext(previous.accountUuid, previous.messageUuid)
        return beginWriteInternal(context, outgoingTextModeTracked = true, previousReference = previous, edit = edit)
    }

    private fun requireLocalWorker() {
        check(databaseBackend.supportsLocalRevisions()) { "Local revision writer is disabled" }
        check(Looper.myLooper() != Looper.getMainLooper()) { "Local revision requires a worker" }
    }

    private fun privacyGeneration() = SecureContentCryptoSessionRuntimeV1.presentationGeneration()

    private fun requirePublicationAccess(generation: Long) {
        if (!SecureContentCryptoSessionRuntimeV1.permitsPublicationGeneration(generation)) {
            throw IOException("Protected content access was revoked")
        }
    }

    /** Birth and PREPARED are inserted together. No caller supplies an existing Message UUID. */
    internal fun beginOwnOriginal(room: Conversation): SecureMessagePayloadWriteSession =
        beginOwnOriginal(Message(room, "", Message.ENCRYPTION_NONE))

    private fun beginOwnOriginal(fresh: Message): SecureMessagePayloadWriteSession {
        requireLocalWorker()
        val room = fresh.conversation as Conversation
        require(room.mode == Conversation.MODE_MULTI && room.accountUuid == room.account.uuid)
        require(!fresh.hasProtectedTextPayload() && !fresh.edited() &&
            fresh.wireUuid == fresh.uuid && fresh.remoteMsgId == null)
        val context = SecureMessagePayloadContext(room.accountUuid, fresh.uuid)
        return beginWriteInternal(context, true, null, creatingLocalRow = true) { publication ->
            databaseBackend.prepareLocalRevision(publication, room.uuid, room.jid.asBareJid().toString(), OwnEditOpening.authorKey(room.account), fresh)
        }
    }

    internal fun beginOwnRevision(base: OwnEditOpening.Base): SecureMessagePayloadWriteSession {
        requireLocalWorker()
        requirePublicationAccess(base.generation())
        val prev = base.previous()
        return beginWriteInternal(SecureMessagePayloadContext(prev.accountUuid, prev.messageUuid),
            true, prev, generation = base.generation()) { publication ->
            databaseBackend.prepareLocalRevision(publication, base.conversation(), base.room(), base.author(), null)
        }
    }

    /** An accepted edit must not be retried as a fresh write if post-commit work failed. */
    class AcceptedEditNeedsFinalization(cause: Exception) :
        IOException("Accepted SCS edit awaits finalization", cause)

    @Throws(IOException::class)
    fun publishOwnOriginal(message: Message): SecureMessagePayloadReference =
        publishOwnText(message.bodyForSecurePublication) { beginOwnOriginal(message) }

    @Throws(IOException::class)
    fun publishOwnRevision(base: OwnEditOpening.Base, body: String): SecureMessagePayloadReference =
        publishOwnText(body) { beginOwnRevision(base) }

    private fun publishOwnText(body: String, begin: () -> SecureMessagePayloadWriteSession): SecureMessagePayloadReference {
        val bytes = SecureTextPayload.encodeUtf8(body)
        try {
            val writer = begin()
            try {
                writer.openPlaintextOutputStream().use { it.write(bytes) }
            } catch (failure: Exception) {
                try {
                    writer.abort()
                } catch (abortFailure: Exception) {
                    failure.addSuppressed(abortFailure)
                }
                throw failure
            }
            return writer.commitAndPublish()
        } finally {
            bytes.fill(0)
        }
    }

    /** Assign the durable wire ID to an exclusively owned, generated packet. */
    fun prepareOwnTransmission(room: Conversation, ref: SecureMessagePayloadReference,
        packet: Packet): Boolean {
        requireLocalWorker()
        val bare = room.jid.asBareJid()
        if (room.mode != Conversation.MODE_MULTI || room.account.uuid != ref.accountUuid ||
            packet.type != Packet.Type.GROUPCHAT ||
            packet.to != bare || packet.from != room.account.jid || !LocalRevisionEcho.plainCorrection(packet) ||
            packet.getOnlyExtension(Replace::class.java)?.id != ref.messageUuid)
            return false
        val origins = packet.getExtensions(OriginId::class.java)
        val body = packet.body ?: return false
        if (origins.size > 1 || body.count != 1 || body.content.isNullOrEmpty()) return false
        val author = OwnEditOpening.authorKey(room.account)
        val wire = databaseBackend.pendingLocalEditWireId(ref, room.uuid, bare.toString(), author) ?: return false
        if (matchesLocalBody(ref, body.content) != true ||
            wire != databaseBackend.pendingLocalEditWireId(ref, room.uuid, bare.toString(), author)) return false
        packet.id = wire
        origins.singleOrNull()?.setAttribute("id", wire)
        return true
    }

    /** Rebuild a correction exclusively from its accepted SCS object on the send worker. */
    @Throws(IOException::class)
    fun readPendingOwnRevision(room: Conversation, ref: SecureMessagePayloadReference, generation: Long): String? =
        readOwnRevision(room, ref, generation, pendingOnly = true)

    @Throws(IOException::class)
    fun readCurrentOwnRevision(room: Conversation, ref: SecureMessagePayloadReference, generation: Long): String? =
        readOwnRevision(room, ref, generation, pendingOnly = false)

    private fun readOwnRevision(
        room: Conversation, ref: SecureMessagePayloadReference, generation: Long, pendingOnly: Boolean,
    ): String? {
        requireLocalWorker()
        requirePublicationAccess(generation)
        val author = OwnEditOpening.authorKey(room.account)
        val bare = room.jid.asBareJid().toString()
        val wire = if (pendingOnly) databaseBackend.pendingLocalEditWireId(ref, room.uuid, bare, author)
            else databaseBackend.currentLocalWireId(ref, room.uuid, bare, author)
        if (wire == null) return null
        return open(ref).use { session ->
            val bytes = ByteArray(MAXIMUM_TEXT_BYTES + 1)
            try {
                val count = session.openPlaintextInputStream().use { input ->
                    var read = 0
                    while (read < bytes.size) {
                        requirePublicationAccess(generation)
                        val next = input.read(bytes, read, bytes.size - read)
                        if (next < 0) break
                        if (next == 0) throw IOException("Protected edit read did not progress")
                        read += next
                    }
                    read
                }
                if (count > MAXIMUM_TEXT_BYTES) throw IOException("Protected edit exceeds limit")
                val verified = session.verifyTerminal()
                if (verified.accountUuid != ref.accountUuid || verified.messageUuid != ref.messageUuid ||
                    verified.contentId != ref.contentId || verified.namespace != ref.namespace ||
                    verified.state != SecureContentState.COMMITTED) return null
                requirePublicationAccess(generation)
                StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes, 0, count)).toString()
            } finally {
                bytes.fill(0)
            }
        }
    }

    /** Admit the exact current revision on the worker before handing it to transport. */
    @Throws(IOException::class)
    fun submitOwnTransmission(room: Conversation, ref: SecureMessagePayloadReference, packet: Packet,
                              generation: Long, submit: java.util.function.BooleanSupplier): Boolean {
        requireLocalWorker()
        val ready = synchronized(editFinalizationLock) {
            requirePublicationAccess(generation)
            prepareOwnTransmission(room, ref, packet)
        }
        return ready && SecureContentCryptoSessionRuntimeV1.permitsPublicationGeneration(generation) &&
            submit.asBoolean
    }

    /** Match a groupchat delivery admitted by the parser on the current stream. */
    @JvmOverloads
    fun bindOwnReflection(account: Account, room: Conversation, packet: Packet, mamArchiveId: String? = null,
                          ownsStream: java.util.function.BooleanSupplier = java.util.function.BooleanSupplier { true }): LocalRevisionReplay {
        requireLocalWorker()
        val generation = privacyGeneration()
        val admission = java.util.function.BooleanSupplier {
            ownsStream.asBoolean && SecureContentCryptoSessionRuntimeV1.permitsPublicationGeneration(generation)
        }
        if (!admission.asBoolean) return LocalRevisionReplay.UNAVAILABLE
        val echo = LocalRevisionEcho.from(account, room, packet, mamArchiveId) ?: return LocalRevisionReplay.INELIGIBLE
        val roomJid = room.jid.asBareJid().toString()
        val author = OwnEditOpening.authorKey(account)
        val initial = databaseBackend.inspectLocalEcho(account.uuid, room.uuid, roomJid, author,
            echo.target, echo.wire, echo.archive, null, mamArchiveId != null, admission)
        val verifyStale = initial.outcome() == LocalRevisionReplay.VERIFY_STALE
        if (!verifyStale && initial.outcome() != LocalRevisionReplay.VERIFY) return initial.outcome()
        val ref = requireNotNull(initial.reference())
        val matches = try {
            if (verifyStale) {
                val head = store.find(ref.accountUuid, ref.contentId)
                if (head == null || head.messageUuid != ref.messageUuid || head.namespace != ref.namespace ||
                    head.accountUuid != ref.accountUuid || head.contentId != ref.contentId ||
                    head.state != SecureContentState.COMMITTED) null else verifyCommittedText(head)
            } else {
                matchesLocalBody(ref, echo.body)
            }
        } catch (_: SecureTextPayloadTooLargeException) {
            false
        } catch (_: IOException) {
            null
        }
        if (matches != true) {
            // The head or retirement may have changed while opening the Store object.
            val current = databaseBackend.inspectLocalEcho(account.uuid, room.uuid, roomJid, author,
                echo.target, echo.wire, echo.archive, null, mamArchiveId != null, admission).outcome()
            if (current != LocalRevisionReplay.VERIFY && current != LocalRevisionReplay.VERIFY_STALE) return current
            return if (matches == null) LocalRevisionReplay.UNAVAILABLE else LocalRevisionReplay.CONFLICT
        }
        return databaseBackend.inspectLocalEcho(account.uuid, room.uuid, roomJid, author,
            echo.target, echo.wire, echo.archive, ref, mamArchiveId != null, admission).outcome()
    }

    private fun matchesLocalBody(ref: SecureMessagePayloadReference, text: String): Boolean? {
        val snapshot = store.find(ref.accountUuid, ref.contentId) ?: return null
        if (snapshot.accountUuid != ref.accountUuid || snapshot.contentId != ref.contentId ||
            snapshot.messageUuid != ref.messageUuid || snapshot.namespace != ref.namespace ||
            snapshot.state != SecureContentState.COMMITTED) return null
        val expected = SecureTextPayload.encodeUtf8(text)
        try {
            return verifyCommittedText(snapshot, expected)
        } finally {
            expected.fill(0)
        }
    }

    private fun beginWriteInternal(
        context: SecureMessagePayloadContext,
        outgoingTextModeTracked: Boolean,
        previousReference: SecureMessagePayloadReference?,
        edit: FirstArchivedEdit? = null,
        initialProtectedText: Boolean = false,
        creatingLocalRow: Boolean = false,
        generation: Long = privacyGeneration(),
        incomingAcceptance: ((SecureMessagePayloadReference) -> Boolean)? = null,
        prepareLocal: ((SecureMessagePayloadPublicationRecord) -> Boolean)? = null,
    ): SecureMessagePayloadWriteSession {
        require(creatingLocalRow || databaseBackend.hasMessageForAccount(context.accountUuid, context.messageUuid)) {
            "Secure message payload requires a persisted account-owned message"
        }
        val metadata = SecureContentMetadata(
            accountUuid = context.accountUuid,
            contentId = UUID.randomUUID().toString(),
            namespace = context.namespace,
            messageUuid = context.messageUuid,
        )
        val now = System.currentTimeMillis()
        val publication = SecureMessagePayloadPublicationRecord(
            publicationId = (if (incomingAcceptance == null) "" else "incoming-muc/") + UUID.randomUUID().toString(),
            accountUuid = context.accountUuid,
            messageUuid = context.messageUuid,
            contentId = metadata.contentId,
            namespace = context.namespace,
            phase = SecureMessagePayloadPublicationPhase.PREPARED,
            createdAt = now,
            updatedAt = now,
            previousContentId = previousReference?.contentId,
            hasEditIntent = edit != null || prepareLocal != null,
        )
        // A typed attempt is discoverable even if the process dies during Store allocation.
        if (publication.hasEditIntent) {
            activeTypedPublications.add(publication.publicationId)
        }
        val handle: SecureContentHandle
        val storeWriter: SecureContentWriteSession
        try {
            if (publication.hasEditIntent) {
                requirePublicationAccess(generation)
                val prepared = prepareLocal?.invoke(publication)
                    ?: databaseBackend.prepareFirstArchivedEdit(publication, requireNotNull(edit))
                if (!prepared) throw IOException("Unable to persist secure edit evidence")
            }
            requirePublicationAccess(generation)
            if (incomingAcceptance != null && !databaseBackend.createSecureMessagePayloadPublication(publication)) {
                throw IOException("Unable to prepare incoming correction")
            }
            if (initialProtectedText && store is RuntimeSecureContentStore) {
                check(previousReference == null && !publication.hasEditIntent && incomingAcceptance == null)
                storeWriter = store.beginInitialTextWrite(metadata)
                handle = storeWriter.handle
            } else {
                handle = store.allocate(metadata)
                storeWriter = try {
                    store.beginWrite(handle)
                } catch (error: Exception) {
                    if (!publication.hasEditIntent) store.delete(handle)
                    throw error
                }
            }
            if (incomingAcceptance == null && !publication.hasEditIntent) {
                val journaled = persistenceStage(Stage.SCS_JOURNAL_WRITE) {
                    databaseBackend.createSecureMessagePayloadPublication(publication)
                }
                if (!journaled) {
                    storeWriter.abort()
                    throw IOException("Unable to persist secure message publication evidence")
                }
            }
        } catch (error: Exception) {
            activeTypedPublications.remove(publication.publicationId)
            throw error
        }
        return WriteSession(
            context = context,
            handle = handle,
            storeWriter = storeWriter,
            publication = publication,
            outgoingTextModeTracked = outgoingTextModeTracked,
            previousReference = previousReference,
            generation = generation,
            incomingAcceptance = incomingAcceptance,
        )
    }

    @Synchronized
    override fun openOutgoingTextPayload(
        context: SecureOutgoingTextPayloadContext,
    ): SecureMessagePayloadReadSession {
        if (!databaseBackend.isOutgoingTextMessageForAccount(
                context.accountUuid,
                context.messageUuid,
            ) ||
            databaseBackend.getSecureMessagePayloadMode(
                context.accountUuid,
                context.messageUuid,
            ) != SecureMessagePayloadMode.PROTECTED
        ) {
            throw IOException("Secure outgoing text payload is unavailable")
        }
        return open(context.accountUuid, context.messageUuid)
    }

    override fun openProtectedTextPayload(
        context: SecureMessagePayloadContext,
    ): SecureMessagePayloadReadSession =
        openProtectedTextPayloadInternal(context, scopedStore = null)

    internal fun beginProtectedTextReadPlan(
        accountUuid: String,
        messageUuids: Collection<String>,
    ): SecureMessagePayloadReadPlan {
        require(accountUuid.isNotBlank()) { "accountUuid must not be blank" }
        val requested =
            messageUuids
                .asSequence()
                .filter { it.isNotBlank() }
                .distinct()
                .toList()
        require(requested.size <= MAX_PROTECTED_TEXT_READ_PLAN_MESSAGES) {
            "Secure protected text read plan exceeds bounded page size"
        }

        val validated =
            try {
                databaseBackend.getValidatedProtectedTextPayloadReferences(
                    accountUuid,
                    requested,
                ).toMutableList()
            } catch (error: Exception) {
                throw IOException("Secure protected text read plan is unavailable", error)
            }
        val requestedSet = requested.toHashSet()
        val publicationBlocked =
            try {
                databaseBackend.getSecureMessagePayloadPublications()
                    .asSequence()
                    .filter {
                        it.accountUuid == accountUuid &&
                            it.messageUuid in requestedSet
                    }
                    .map { it.messageUuid }
                    .toHashSet()
            } catch (error: Exception) {
                throw IOException("Secure protected text read plan is unavailable", error)
            }
        val retirementBlocked =
            try {
                databaseBackend.getSecureMessagePayloadRetirements()
                    .asSequence()
                    .filter {
                        it.accountUuid == accountUuid &&
                            it.messageUuid in requestedSet
                    }
                    .map { Pair(it.messageUuid, it.contentId) }
                    .toHashSet()
            } catch (error: Exception) {
                throw IOException("Secure protected text read plan is unavailable", error)
            }

        val initiallyValidatedMessageUuids =
            validated.asSequence().map { it.messageUuid }.toHashSet()
        requested
            .asSequence()
            .filter { it !in initiallyValidatedMessageUuids }
            .filter { it !in publicationBlocked }
            .filter { messageUuid ->
                retirementBlocked.none { blocked -> blocked.first == messageUuid }
            }
            .forEach { messageUuid ->
                repairMissingProtectedReference(accountUuid, messageUuid)?.let(validated::add)
            }

        val validatedMessageUuids =
            validated
                .asSequence()
                .filter {
                    it.accountUuid == accountUuid &&
                        it.messageUuid in requestedSet &&
                        it.namespace == SecureMessagePayloadContext.NAMESPACE
                }
                .map { it.messageUuid }
                .toHashSet()
        val missingRelationOrMode =
            requested.count { messageUuid -> messageUuid !in validatedMessageUuids }
        if (missingRelationOrMode > 0) {
            SecureColdStartPerfTrace.increment(
                "secure_text_plan_missing_relation_or_mode",
                missingRelationOrMode.toLong(),
            )
        }
        val publicationBlockedMessages = publicationBlocked.intersect(requestedSet)
        if (publicationBlockedMessages.isNotEmpty()) {
            SecureColdStartPerfTrace.increment(
                "secure_text_plan_publication_blocked",
                publicationBlockedMessages.size.toLong(),
            )
        }
        val retirementBlockedMessages =
            retirementBlocked.asSequence().map { it.first }.toSet().intersect(requestedSet)
        if (retirementBlockedMessages.isNotEmpty()) {
            SecureColdStartPerfTrace.increment(
                "secure_text_plan_retirement_blocked",
                retirementBlockedMessages.size.toLong(),
            )
        }

        val referencesByMessage = LinkedHashMap<String, SecureMessagePayloadReference>()
        val conflicts = HashSet<String>()
        validated.forEach { reference ->
            if (reference.accountUuid != accountUuid ||
                reference.messageUuid !in requestedSet ||
                reference.namespace != SecureMessagePayloadContext.NAMESPACE
            ) {
                return@forEach
            }
            if (reference.messageUuid in publicationBlocked ||
                Pair(reference.messageUuid, reference.contentId) in retirementBlocked
            ) {
                return@forEach
            }
            val previous = referencesByMessage.putIfAbsent(reference.messageUuid, reference)
            if (previous != null && previous != reference) {
                conflicts.add(reference.messageUuid)
            }
        }
        conflicts.forEach(referencesByMessage::remove)
        if (conflicts.isNotEmpty()) {
            SecureColdStartPerfTrace.increment(
                "secure_text_plan_conflicts",
                conflicts.size.toLong(),
            )
        }

        SecureColdStartPerfTrace.increment("secure_text_read_plan_requested", requested.size.toLong())
        SecureColdStartPerfTrace.increment(
            "secure_text_read_plan_validated",
            referencesByMessage.size.toLong(),
        )
        SecureColdStartPerfTrace.increment(
            "secure_text_read_plan_blocked",
            (requested.size - referencesByMessage.size).toLong(),
        )

        val scopedStore =
            (store as? RuntimeSecureContentStore)?.beginReadScope(accountUuid)
        return object : SecureMessagePayloadReadPlan {
            private var closed = false

            override fun referenceFor(messageUuid: String): SecureMessagePayloadReference? =
                synchronized(this) {
                    if (closed) null else referencesByMessage[messageUuid]
                }

            override fun open(
                context: SecureMessagePayloadContext,
            ): SecureMessagePayloadReadSession =
                synchronized(this) {
                    check(!closed) { "Secure message payload read plan is closed" }
                    if (context.accountUuid != accountUuid) {
                        throw IOException("Secure protected text payload is unavailable")
                    }
                    val reference =
                        referencesByMessage[context.messageUuid]
                            ?: throw IOException("Secure protected text payload is unavailable")
                    openValidatedReference(reference, scopedStore)
                }

            override fun close() {
                synchronized(this) {
                    if (!closed) {
                        scopedStore?.close()
                        referencesByMessage.clear()
                        closed = true
                    }
                }
            }
        }
    }

    private fun openProtectedTextPayloadInternal(
        context: SecureMessagePayloadContext,
        scopedStore: SecureContentScopedRead?,
    ): SecureMessagePayloadReadSession {
        if (!databaseBackend.isTextMessageForAccount(context.accountUuid, context.messageUuid) ||
            databaseBackend.getSecureMessagePayloadMode(
                context.accountUuid,
                context.messageUuid,
            ) != SecureMessagePayloadMode.PROTECTED
        ) {
            throw IOException("Secure protected text payload is unavailable")
        }
        return openInternal(context.accountUuid, context.messageUuid, scopedStore)
    }

    override fun open(reference: SecureMessagePayloadReference): SecureContentReadSession =
        openReferenceInternal(reference, scopedStore = null)

    private fun openReferenceInternal(
        reference: SecureMessagePayloadReference,
        scopedStore: SecureContentScopedRead?,
    ): SecureContentReadSession {
        val hasUnresolvedOperation = try {
            databaseBackend.getSecureMessagePayloadPublications().any {
                it.accountUuid == reference.accountUuid &&
                    it.messageUuid == reference.messageUuid
            } || databaseBackend.getSecureMessagePayloadRetirements().any {
                it.accountUuid == reference.accountUuid &&
                    it.messageUuid == reference.messageUuid &&
                    it.contentId == reference.contentId
            }
        } catch (error: Exception) {
            throw IOException("Secure message payload is unavailable", error)
        }
        if (hasUnresolvedOperation) {
            throw IOException("Secure message payload is unavailable")
        }
        val persisted = databaseBackend.findSecureMessagePayloadReference(
            reference.accountUuid,
            reference.messageUuid,
        ) ?: throw IOException("Secure message payload is unavailable")
        if (persisted != reference) {
            throw IOException("Secure message payload is unavailable")
        }
        return openValidatedReference(reference, scopedStore)
    }

    private fun openValidatedReference(
        reference: SecureMessagePayloadReference,
        scopedStore: SecureContentScopedRead?,
    ): SecureContentReadSession {
        val objectSnapshot =
            if (scopedStore != null) {
                scopedStore.find(reference.contentId)
            } else {
                store.find(reference.accountUuid, reference.contentId)
            }
        if (objectSnapshot == null) {
            SecureColdStartPerfTrace.increment("secure_text_open_metadata_missing", 1)
            throw IOException("Secure message payload is unavailable")
        }
        if (objectSnapshot.namespace != reference.namespace ||
            objectSnapshot.messageUuid != reference.messageUuid
        ) {
            SecureColdStartPerfTrace.increment("secure_text_open_relation_mismatch", 1)
            throw IOException("Secure message payload is unavailable")
        }
        if (objectSnapshot.state != SecureContentState.COMMITTED) {
            SecureColdStartPerfTrace.increment("secure_text_open_state_unavailable", 1)
            throw IOException("Secure message payload is unavailable")
        }
        return try {
            scopedStore?.open(objectSnapshot.handle.contentId)
                ?: store.open(objectSnapshot.handle)
        } catch (error: IOException) {
            SecureColdStartPerfTrace.increment("secure_text_open_session_failure", 1)
            throw error
        }
    }

    override fun open(
        accountUuid: String,
        messageUuid: String,
    ): SecureMessagePayloadReadSession =
        openInternal(accountUuid, messageUuid, scopedStore = null)

    private fun openInternal(
        accountUuid: String,
        messageUuid: String,
        scopedStore: SecureContentScopedRead?,
    ): SecureMessagePayloadReadSession {
        if (accountUuid.isBlank() || messageUuid.isBlank()) {
            throw IOException("Secure message payload is unavailable")
        }
        val reference =
            databaseBackend.findSecureMessagePayloadReference(accountUuid, messageUuid)
                ?: repairMissingProtectedReference(accountUuid, messageUuid)
                ?: run {
                    SecureColdStartPerfTrace.increment("secure_text_open_relation_missing", 1)
                    throw IOException("Secure message payload is unavailable")
                }
        return openReferenceInternal(reference, scopedStore)
    }

    /**
     * Repairs only a missing durable message -> content relation.
     *
     * The Store relation index supplies candidates, never authority. A repair is published only
     * after the exact authenticated Store object is uniquely identified as COMMITTED, uses the
     * protected-text namespace, and is bound to the same account/message. Ambiguity and unresolved
     * publication/retirement evidence remain fail-closed.
     */
    private fun repairMissingProtectedReference(
        accountUuid: String,
        messageUuid: String,
    ): SecureMessagePayloadReference? {
        if (accountUuid.isBlank() || messageUuid.isBlank()) return null
        if (!databaseBackend.isTextMessageForAccount(accountUuid, messageUuid) ||
            databaseBackend.getSecureMessagePayloadMode(accountUuid, messageUuid) !=
                SecureMessagePayloadMode.PROTECTED
        ) {
            SecureColdStartPerfTrace.increment("secure_text_relation_repair_not_protected", 1)
            return null
        }

        val unresolved =
            try {
                databaseBackend.getSecureMessagePayloadPublications().any {
                    it.accountUuid == accountUuid && it.messageUuid == messageUuid
                } || databaseBackend.getSecureMessagePayloadRetirements().any {
                    it.accountUuid == accountUuid && it.messageUuid == messageUuid
                }
            } catch (_: Exception) {
                SecureColdStartPerfTrace.increment("secure_text_relation_repair_evidence_error", 1)
                return null
            }
        if (unresolved) {
            SecureColdStartPerfTrace.increment("secure_text_relation_repair_blocked", 1)
            return null
        }

        var candidates =
            try {
                store.findByMessage(accountUuid, messageUuid)
                    .filter {
                        it.accountUuid == accountUuid &&
                            it.messageUuid == messageUuid &&
                            it.namespace == SecureMessagePayloadContext.NAMESPACE &&
                            it.state == SecureContentState.COMMITTED
                    }
            } catch (_: Exception) {
                SecureColdStartPerfTrace.increment("secure_text_relation_repair_store_error", 1)
                return null
            }

        if (candidates.isEmpty()) {
            val legacyCandidate =
                try {
                    databaseBackend.findByMessageUuid(accountUuid, messageUuid).singleOrNull()
                } catch (_: Exception) {
                    null
                }
            if (legacyCandidate != null) {
                val authenticated =
                    store.find(accountUuid, legacyCandidate.contentId)
                        ?.takeIf {
                            it.accountUuid == accountUuid &&
                                it.messageUuid == messageUuid &&
                                it.namespace == SecureMessagePayloadContext.NAMESPACE &&
                                it.state == SecureContentState.COMMITTED
                        }
                if (authenticated != null) {
                    candidates = listOf(authenticated)
                    SecureColdStartPerfTrace.increment(
                        "secure_text_relation_repair_legacy_candidate",
                        1,
                    )
                }
            }
        }

        if (candidates.isEmpty()) {
            SecureColdStartPerfTrace.increment("secure_text_relation_repair_no_candidate", 1)
            return null
        }
        if (candidates.size != 1) {
            SecureColdStartPerfTrace.increment("secure_text_relation_repair_ambiguous", 1)
            return null
        }

        val candidate = candidates.single()
        val repaired =
            SecureMessagePayloadReference(
                accountUuid = accountUuid,
                messageUuid = messageUuid,
                contentId = candidate.contentId,
                namespace = SecureMessagePayloadContext.NAMESPACE,
            )

        val current = databaseBackend.findSecureMessagePayloadReference(accountUuid, messageUuid)
        if (current != null) {
            return current.takeIf { it == repaired }
        }
        if (!databaseBackend.linkSecureMessagePayloadReference(repaired)) {
            val concurrent =
                databaseBackend.findSecureMessagePayloadReference(accountUuid, messageUuid)
            if (concurrent != repaired) {
                SecureColdStartPerfTrace.increment("secure_text_relation_repair_link_failed", 1)
                return null
            }
        }

        SecureColdStartPerfTrace.increment("secure_text_relation_repairs", 1)
        return repaired
    }

    /** The repository holds the message publication lock while resolving this journal. */
    internal fun recoverMamOriginal(
        replay: Message,
        journal: SecureMessagePayloadPublicationRecord,
        expected: ByteArray,
        smSlot: String?,
        ownsStream: java.util.function.BooleanSupplier,
    ): Reason? {
        val generation = privacyGeneration()
        if (!ownsStream.asBoolean || !SecureContentCryptoSessionRuntimeV1.permitsPublicationGeneration(generation)) {
            return Reason.SCS_UNAVAILABLE
        }
        val runtime = store as? RuntimeSecureContentStore
        if (journal.hasEditIntent || journal.previousContentId != null ||
            journal.namespace != SecureMessagePayloadContext.NAMESPACE
        ) return Reason.SCS_JOURNAL_CONFLICT

        fun snapshot(): SecureContentObject? =
            if (runtime != null) runtime.findForPublicationRecovery(journal.accountUuid, journal.contentId)
            else store.find(journal.accountUuid, journal.contentId)

        val candidate = try {
            snapshot()
        } catch (_: Exception) {
            return Reason.SCS_STORE_UNRESOLVED
        }
        if (candidate != null && (candidate.accountUuid != journal.accountUuid ||
                candidate.contentId != journal.contentId || candidate.messageUuid != journal.messageUuid ||
                candidate.namespace != journal.namespace)
        ) return Reason.SCS_JOURNAL_CONFLICT

        if (candidate?.state == SecureContentState.COMMITTED) {
            try {
                if (!databaseBackend.canResolveMamProtectedOriginalPublication(replay, journal, false, smSlot)) {
                    return Reason.SCS_JOURNAL_CONFLICT
                }
            } catch (_: RuntimeException) {
                return Reason.SCS_RESERVATION_WRITE
            }
            try {
                if (!verifyCommittedText(candidate, expected)) return Reason.SCS_REPLAY_MISMATCH
            } catch (_: Exception) {
                return Reason.SCS_PAYLOAD_VERIFY
            }
            if (!ownsStream.asBoolean || !SecureContentCryptoSessionRuntimeV1.permitsPublicationGeneration(generation)) {
                return Reason.SCS_UNAVAILABLE
            }
            try {
                if (!databaseBackend.resolveMamProtectedOriginalPublication(replay, journal, false, smSlot)) {
                    return Reason.SCS_JOURNAL_CONFLICT
                }
                val reference = SecureMessagePayloadReference(
                    journal.accountUuid, journal.messageUuid, journal.contentId, journal.namespace,
                )
                val deferred = shouldDeferInitialSearchIndex(journal, trackedText = true)
                if (deferred) decodeIndexPlaintext(expected) else indexPublishedPlaintext(reference, expected)
                check(promoteOutgoingTextModeIfTracked(journal))
                retirePublicationEvidence(journal)
                if (deferred) notifyInitialSearchIndexDeferred()
            } catch (_: Exception) {
                return Reason.SCS_JOURNAL_FINALIZE
            }
            return null
        }

        if (candidate != null && candidate.state != SecureContentState.ABORTED &&
            candidate.state != SecureContentState.FAILED
        ) return Reason.SCS_STORE_UNRESOLVED
        // Only the runtime's strict lookup distinguishes absence from unreadable metadata.
        if (runtime == null) return Reason.SCS_STORE_UNRESOLVED
        try {
            if (!databaseBackend.canResolveMamProtectedOriginalPublication(replay, journal, true, smSlot)) {
                return Reason.SCS_JOURNAL_CONFLICT
            }
            if (!ownsStream.asBoolean || !SecureContentCryptoSessionRuntimeV1.permitsPublicationGeneration(generation)) {
                return Reason.SCS_UNAVAILABLE
            }
            if (candidate != null) {
                runtime.delete(journal.accountUuid, journal.contentId)
                if (snapshot() != null) return Reason.SCS_JOURNAL_CLEANUP
            }
            if (!databaseBackend.resolveMamProtectedOriginalPublication(replay, journal, true, smSlot)) {
                return Reason.SCS_JOURNAL_CONFLICT
            }
        } catch (_: Exception) {
            return Reason.SCS_JOURNAL_CLEANUP
        }
        return null
    }

    override fun recoverInterruptedPublications() = coordinatorMonitor(this) {
        val publications = persistenceStage(Stage.SCS_RECOVERY_SCAN) {
            databaseBackend.getSecureMessagePayloadPublications()
        }
        publications.forEach { publication ->
            // Typed rows are handled by the startup/unlock worker with strict Store checks.
            if (publication.hasEditIntent) return@forEach
            try {
                persistenceStage(Stage.SCS_RECOVER_PUBLICATION) {
                    completePublicationRecovery(publication)
                }
            } catch (_: Exception) {
                databaseBackend.updateSecureMessagePayloadPublication(
                    publication.publicationId,
                    SecureMessagePayloadPublicationPhase.FAILED,
                )
            }
        }
    }

    /**
     * Called by the startup/unlock worker after Store initialization. Retain evidence on
     * transient failures, including locked keys, unreadable metadata and unresolved journals.
     */
    fun recoverInterruptedEditPublications() {
        check(Looper.myLooper() != Looper.getMainLooper()) { "Edit recovery requires a worker" }
        if (!databaseBackend.supportsLocalRevisions()) return
        val runtime = store as? RuntimeSecureContentStore ?: return
        synchronized(editFinalizationLock) {
            for (publication in databaseBackend.getSecureMessagePayloadPublications()) {
                if (!publication.hasEditIntent || publication.publicationId in activeTypedPublications) continue
                try {
                    recoverTypedPublication(runtime, publication)
                } catch (_: Exception) {
                    // Each row remains durable for another pass. Other accounts can still recover.
                }
            }
        }
    }

    private fun recoverTypedPublication(runtime: RuntimeSecureContentStore,
                                        publication: SecureMessagePayloadPublicationRecord) {
        val current = databaseBackend.findSecureMessagePayloadReference(publication.accountUuid, publication.messageUuid)
        val linked = publication.phase == SecureMessagePayloadPublicationPhase.MESSAGE_LINKED ||
            publication.phase == SecureMessagePayloadPublicationPhase.FINALIZED
        if (linked && current?.contentId == publication.contentId) {
            completePublicationRecovery(publication)
            return
        }
        // Store commit alone is not authorization to switch the current relation after restart.
        // FAILED fences the unlinked candidate across crash/retry until cleanup is durable.
        if (!databaseBackend.canRetirePublicationObject(publication, publication.contentId)) return
        if (linked) {
            publication.previousContentId?.let { retireTypedObject(runtime, publication, it) }
        }
        check(databaseBackend.updateSecureMessagePayloadPublication(publication.publicationId,
            SecureMessagePayloadPublicationPhase.FAILED))
        retireTypedObject(runtime, publication, publication.contentId)
        check(databaseBackend.discardFailedEditPublication(publication))
    }

    private fun retireTypedObject(runtime: RuntimeSecureContentStore,
                                  publication: SecureMessagePayloadPublicationRecord, contentId: String) {
        check(databaseBackend.canRetirePublicationObject(publication, contentId))
        val objectSnapshot = runtime.findForPublicationRecovery(publication.accountUuid, contentId) ?: return
        check(objectSnapshot.accountUuid == publication.accountUuid &&
            objectSnapshot.contentId == contentId && objectSnapshot.messageUuid == publication.messageUuid &&
            objectSnapshot.namespace == publication.namespace)
        runtime.delete(publication.accountUuid, contentId)
        check(runtime.findForPublicationRecovery(publication.accountUuid, contentId) == null)
    }

    /** Complete one committed typed attempt on the publication worker. */
    internal fun finishCommittedEdit(publication: SecureMessagePayloadPublicationRecord, generation: Long? = null,
                                     onAccepted: () -> Unit = {}) {
        require(publication.hasEditIntent)
        check(Looper.myLooper() != Looper.getMainLooper()) { "Edit recovery requires a worker" }
        synchronized(editFinalizationLock) {
            val durable = databaseBackend.getSecureMessagePayloadPublications()
                .singleOrNull { it.publicationId == publication.publicationId }
            check(durable != null && durable.hasEditIntent &&
                durable.accountUuid == publication.accountUuid && durable.messageUuid == publication.messageUuid &&
                durable.contentId == publication.contentId && durable.previousContentId == publication.previousContentId &&
                durable.namespace == publication.namespace) { "Edit publication evidence changed" }
            check(generation != null || durable.phase == SecureMessagePayloadPublicationPhase.MESSAGE_LINKED ||
                durable.phase == SecureMessagePayloadPublicationPhase.FINALIZED)
            completePublicationRecovery(durable, generation ?: privacyGeneration(), onAccepted)
        }
    }

    private fun discardIncomingCandidate(publication: SecureMessagePayloadPublicationRecord) {
        check(databaseBackend.canRetirePublicationObject(publication, publication.contentId))
        val runtime = store as? RuntimeSecureContentStore ?: return
        val candidate = runtime.findForPublicationRecovery(publication.accountUuid, publication.contentId)
        if (candidate != null) {
            check(candidate.messageUuid == publication.messageUuid && candidate.namespace == publication.namespace)
            runtime.delete(publication.accountUuid, publication.contentId)
            check(runtime.findForPublicationRecovery(publication.accountUuid, publication.contentId) == null)
        }
        check(databaseBackend.deleteSecureMessagePayloadPublication(publication.publicationId))
    }

    private fun verifyCommittedText(snapshot: SecureContentObject, expected: ByteArray? = null): Boolean =
        persistenceStage(Stage.SCS_VERIFY) {
            store.open(snapshot.handle).use { session ->
                val buffer = ByteArray(8192)
                try {
                    var total = 0
                    var matches = true
                    session.openPlaintextInputStream().use { input ->
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            if (count == 0 || count > MAXIMUM_TEXT_BYTES - total) {
                                throw IOException("Invalid committed protected payload")
                            }
                            if (matches && expected != null && (count > expected.size - total ||
                                    (0 until count).any { buffer[it] != expected[total + it] })) {
                                matches = false
                            }
                            total += count
                        }
                    }
                    val terminal = session.verifyTerminal()
                    if (terminal.handle != snapshot.handle || terminal.messageUuid != snapshot.messageUuid ||
                        terminal.namespace != snapshot.namespace || terminal.state != SecureContentState.COMMITTED) {
                        throw IOException("Committed protected payload terminal identity changed")
                    }
                    expected == null || (matches && expected.size == total)
                } finally {
                    buffer.fill(0)
                }
            }
        }

    private fun completePublicationRecovery(
        publication: SecureMessagePayloadPublicationRecord,
        generation: Long = privacyGeneration(),
        onAccepted: () -> Unit = {},
    ) {
        if (publication.publicationId.startsWith("incoming-muc/") &&
            databaseBackend.findSecureMessagePayloadReference(publication.accountUuid, publication.messageUuid)?.contentId != publication.contentId) {
            discardIncomingCandidate(publication)
            return
        }
        if (publication.hasEditIntent) requirePublicationAccess(generation)
        check(
            databaseBackend.hasMessageForAccount(
                publication.accountUuid,
                publication.messageUuid,
            ),
        ) {
            "Secure message publication owner is unavailable"
        }
        val newReference = SecureMessagePayloadReference(
            publication.accountUuid,
            publication.messageUuid,
            publication.contentId,
            publication.namespace,
        )
        val objectSnapshot = store.find(publication.accountUuid, publication.contentId)
            ?.takeIf {
                it.state == SecureContentState.COMMITTED &&
                    it.namespace == publication.namespace &&
                    it.messageUuid == publication.messageUuid
            }
            ?: error("Secure message publication object is unavailable")
        check(objectSnapshot.handle.contentId == newReference.contentId)

        val current = databaseBackend.findSecureMessagePayloadReference(
            publication.accountUuid,
            publication.messageUuid,
        )
        val previous = publication.previousContentId?.let {
            SecureMessagePayloadReference(
                publication.accountUuid,
                publication.messageUuid,
                it,
                publication.namespace,
            )
        }
        val linked = when {
            publication.hasEditIntent -> {
                check(current == previous || current == newReference)
                check(objectSnapshot.accountUuid == publication.accountUuid)
                if (previous != null && current == previous) {
                    val old = store.find(previous.accountUuid, previous.contentId)
                    check(old != null && old.accountUuid == previous.accountUuid &&
                        old.contentId == previous.contentId && old.messageUuid == previous.messageUuid &&
                        old.namespace == previous.namespace && old.state == SecureContentState.COMMITTED)
                    verifyCommittedText(old)
                }
                verifyCommittedText(objectSnapshot)
                requirePublicationAccess(generation)
                databaseBackend.acceptCommittedEdit(publication.publicationId, newReference) {
                    SecureContentCryptoSessionRuntimeV1.permitsPublicationGeneration(generation)
                }
            }
            current == newReference -> true
            previous == null && current == null ->
                databaseBackend.linkSecureMessagePayloadReference(newReference)
            previous != null && current == previous ->
                databaseBackend.replaceSecureMessagePayloadReference(previous, newReference)
            else -> false
        }
        check(linked) { "Secure message publication relation conflicts with recovery evidence" }
        if (publication.hasEditIntent) onAccepted()
        if (!publication.hasEditIntent) {
            check(
                databaseBackend.updateSecureMessagePayloadPublication(
                    publication.publicationId,
                    SecureMessagePayloadPublicationPhase.MESSAGE_LINKED,
                ),
            )
        }
        if (publication.hasEditIntent) requirePublicationAccess(generation)
        val deferred = shouldDeferInitialSearchIndex(publication, trackedText = true) &&
            databaseBackend.getSecureMessagePayloadMode(publication.accountUuid, publication.messageUuid)
                .let { it == SecureMessagePayloadMode.PENDING || it == SecureMessagePayloadMode.PROTECTED } &&
            databaseBackend.isTextMessageForAccount(publication.accountUuid, publication.messageUuid)
        if (deferred) {
            // Recovery must still read and terminally verify the committed payload, including UTF-8.
            withVerifiedIndexPlaintext(newReference, null) { bytes -> decodeIndexPlaintext(bytes) }
        } else {
            indexCommittedPayload(newReference)
        }
        check(promoteOutgoingTextModeIfTracked(publication))
        if (previous != null && publication.hasEditIntent && store is RuntimeSecureContentStore) {
            retireTypedObject(store, publication, previous.contentId)
        } else if (previous != null) {
            store.find(previous.accountUuid, previous.contentId)?.let { old ->
                check(
                    old.namespace == previous.namespace &&
                        old.messageUuid == previous.messageUuid
                ) {
                    "Secure message replacement conflicts with previous Store object"
                }
                store.delete(previous.accountUuid, previous.contentId)
            }
            check(store.find(previous.accountUuid, previous.contentId) == null) {
                "Previous secure message payload remains available"
            }
        }
        retirePublicationEvidence(publication)
        if (deferred) notifyInitialSearchIndexDeferred()
    }

    private fun retirePublicationEvidence(publication: SecureMessagePayloadPublicationRecord) {
        check(
            databaseBackend.updateSecureMessagePayloadPublication(
                publication.publicationId,
                SecureMessagePayloadPublicationPhase.FINALIZED,
            ),
        )
        check(databaseBackend.deleteSecureMessagePayloadPublication(publication.publicationId))
    }

    /**
     * Existing service deletion call sites already route through this coordinator before removing
     * Message ownership. Retire message-owned media first so those call sites become a unified
     * crypto-first gate without exposing Store details to the service.
     */
    @Synchronized
    override fun retire(
        accountUuid: String,
        messageUuid: String,
    ) {
        if (accountUuid.isBlank() || messageUuid.isBlank()) return
        if (databaseBackend.supportsLocalRevisions()) {
            check(Looper.myLooper() != Looper.getMainLooper()) { "Edit retirement requires a worker" }
        }
        mediaCoordinator.retire(accountUuid, messageUuid)
        if (databaseBackend.supportsLocalRevisions()) {
            synchronized(editFinalizationLock) {
                databaseBackend.cancelUnlinkedEditPublication(accountUuid, messageUuid)
                databaseBackend.findSecureMessagePayloadReference(accountUuid, messageUuid)?.let(::retirePayloadReference)
            }
            return
        }
        val reference = databaseBackend.findSecureMessagePayloadReference(accountUuid, messageUuid)
            ?: return
        retire(reference)
    }

    /**
     * Capture every account-owned Message UUID before the service bulk-deletes the conversation.
     * Media retirement happens before payload relation retirement; any failure propagates so the
     * existing service gate leaves all owner rows intact for retry/recovery.
     */
    @Synchronized
    override fun retireAllForConversation(
        accountUuid: String,
        conversationUuid: String,
    ) {
        if (accountUuid.isBlank() || conversationUuid.isBlank()) return
        val messageIds = databaseBackend.getMessageUuidsForConversation(accountUuid, conversationUuid).distinct()
        if (databaseBackend.supportsLocalRevisions()) {
            messageIds.forEach { retire(accountUuid, it) }
            return
        }
        messageIds.forEach { messageUuid -> mediaCoordinator.retire(accountUuid, messageUuid) }
        databaseBackend.getSecureMessagePayloadReferencesForConversation(
            accountUuid,
            conversationUuid,
        ).forEach(::retire)
    }

    @Synchronized
    override fun retire(reference: SecureMessagePayloadReference) {
        if (databaseBackend.supportsLocalRevisions()) {
            check(Looper.myLooper() != Looper.getMainLooper()) { "Edit retirement requires a worker" }
            synchronized(editFinalizationLock) {
                databaseBackend.cancelUnlinkedEditPublication(reference.accountUuid, reference.messageUuid)
                retirePayloadReference(reference)
            }
        } else {
            retirePayloadReference(reference)
        }
    }

    private fun retirePayloadReference(reference: SecureMessagePayloadReference) {
        val persisted = databaseBackend.findSecureMessagePayloadReference(
            reference.accountUuid,
            reference.messageUuid,
        ) ?: return
        if (persisted != reference) {
            throw IOException("Secure message payload is unavailable")
        }
        val now = System.currentTimeMillis()
        val retirement = SecureMessagePayloadRetirementRecord(
            retirementId = UUID.randomUUID().toString(),
            accountUuid = reference.accountUuid,
            messageUuid = reference.messageUuid,
            contentId = reference.contentId,
            namespace = reference.namespace,
            phase = SecureMessagePayloadRetirementPhase.PREPARED,
            createdAt = now,
            updatedAt = now,
        )
        check(databaseBackend.createSecureMessagePayloadRetirement(retirement)) {
            "Unable to persist secure message retirement evidence"
        }
        try {
            completeRetirement(retirement)
        } catch (error: Exception) {
            databaseBackend.updateSecureMessagePayloadRetirement(
                retirement.retirementId,
                SecureMessagePayloadRetirementPhase.FAILED,
            )
            throw if (error is IOException) error else IOException(
                "Unable to retire secure message payload",
                error,
            )
        }
    }

    @Synchronized
    override fun recoverInterruptedRetirements() {
        if (databaseBackend.supportsLocalRevisions()) {
            check(Looper.myLooper() != Looper.getMainLooper()) { "Edit retirement recovery requires a worker" }
            synchronized(editFinalizationLock) { recoverPayloadRetirements() }
        } else {
            recoverPayloadRetirements()
        }
    }

    private fun recoverPayloadRetirements() {
        databaseBackend.getSecureMessagePayloadRetirements().forEach { retirement ->
            try {
                completeRetirement(retirement)
            } catch (_: Exception) {
                databaseBackend.updateSecureMessagePayloadRetirement(
                    retirement.retirementId,
                    SecureMessagePayloadRetirementPhase.FAILED,
                )
            }
        }
    }

    // Process-local scan progress only. Missing coverage in the database remains authoritative.
    private val searchRepairCursors = ConcurrentHashMap<String, String>()

    override fun repairSearchIndexBatch(
        accountUuid: String,
        limit: Int,
    ): SecureMessageSearchRepairResult =
        repairSearchIndexBatch(accountUuid, limit, BooleanSupplier { true }, this)

    fun repairSearchIndexBatch(
        accountUuid: String,
        limit: Int,
        admission: BooleanSupplier,
        publicationGate: Any,
    ): SecureMessageSearchRepairResult {
        require(accountUuid.isNotBlank())
        require(limit in 1..MAXIMUM_SEARCH_REPAIR_BATCH)
        val search = searchCoordinator ?: return SecureMessageSearchRepairResult(0, 0, 0)
        val generation = privacyGeneration()
        val permitted = BooleanSupplier {
            !Thread.currentThread().isInterrupted && admission.asBoolean &&
                SecureContentCryptoSessionRuntimeV1.permitsPublicationGeneration(generation)
        }
        if (!permitted.asBoolean) return SecureMessageSearchRepairResult(0, 0, 0)
        if (eu.siacs.conversations.services.SecureSearchRepairPressure.pending()) {
            SearchDiagnostics.searchCount(SearchStage.REPAIR_PRIORITY_YIELD, 1)
            return SecureMessageSearchRepairResult(0, 0, 0, retry = true)
        }
        val candidates = search.findUnindexedProtectedPayloads(
            accountUuid, limit, searchRepairCursors[accountUuid] ?: "",
        )
        SearchDiagnostics.searchCount(SearchStage.REPAIR_SELECTED, candidates.size)
        var repaired = 0
        var rejected = 0
        var failed = 0
        var attempted = 0
        var yielded = false
        val batchStarted = System.nanoTime()
        for (reference in candidates) {
            if (!permitted.asBoolean) break
            // Do not start another message after the slice budget. A single message is never
            // truncated: its complete token set is either committed or left missing.
            if (attempted > 0 && System.nanoTime() - batchStarted >= 2_000_000_000L) break
            try {
                eu.siacs.conversations.services.SecureSearchRepairPressure.checkYield()
                val conversation = search.repairConversationUuid(reference)
                    ?: throw IOException("Secure search repair owner unavailable")
                eu.siacs.conversations.services.SecureSearchRepairPressure.checkYield()
                val tokens = withVerifiedIndexPlaintext(reference, permitted) { bytes ->
                    search.prepareRepairTerms(reference, decodeIndexPlaintext(bytes), permitted)
                }
                // Do not make retraction wait on a potentially large SQL insert. The gate
                // admits preparation of the write only; the transaction rechecks owner,
                // exact reference, tombstones, publication and retirement evidence.
                // Account cleanup still drains this whole batch via the preparation lock.
                synchronized(publicationGate) { checkSearchRepairAdmission(permitted) }
                val written = search.publishMissingIndex(reference, conversation, tokens, permitted, generation)
                if (written && !SecureContentCryptoSessionRuntimeV1.permitsPublicationGeneration(generation)) {
                    SearchDiagnostics.searchCount(SearchStage.REPAIR_COMMIT_OBSERVED_REVOKED, 1)
                }
                if (written) repaired++ else rejected++
            } catch (_: eu.siacs.conversations.services.SecureSearchRepairPressure.Yield) {
                // Rollback has completed before this exception arrives. Do not advance the
                // cursor, count a failure, or consume this durable repair obligation.
                SearchDiagnostics.searchCount(SearchStage.REPAIR_PRIORITY_YIELD, 1)
                yielded = true
                break
            } catch (_: CancellationException) {
                rejected++
                break
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                rejected++
                break
            } catch (_: Exception) {
                failed++ // No account, message, token, exception message or payload in diagnostics.
            }
            attempted++
            searchRepairCursors[accountUuid] = reference.messageUuid
        }
        val stillPermitted = permitted.asBoolean
        val more = stillPermitted && !yielded && (attempted < candidates.size || candidates.size == limit)
        // At end of a sweep, recheck durable debt from the beginning. Earlier failed rows
        // must not disappear merely because the last cursor page succeeded or was empty.
        // A cancelled sweep retains its cursor; resume scans on a later availability event.
        val retry = if (yielded) stillPermitted else if (stillPermitted && !more) {
            searchRepairCursors.remove(accountUuid)
            search.findUnindexedProtectedPayloads(accountUuid, 1, "").isNotEmpty()
        } else false
        SearchDiagnostics.searchCount(SearchStage.REPAIR_WRITTEN, repaired)
        SearchDiagnostics.searchCount(SearchStage.REPAIR_REJECTED, rejected)
        SearchDiagnostics.searchCount(SearchStage.REPAIR_FAILED, failed)
        return SecureMessageSearchRepairResult(candidates.size, repaired, failed, rejected, more, retry)
    }

    private fun completeRetirement(retirement: SecureMessagePayloadRetirementRecord) {
        val expected = SecureMessagePayloadReference(
            accountUuid = retirement.accountUuid,
            messageUuid = retirement.messageUuid,
            contentId = retirement.contentId,
            namespace = retirement.namespace,
        )
        val strictStore = (store as? RuntimeSecureContentStore)?.takeIf { databaseBackend.supportsLocalRevisions() }
        val objectSnapshot = if (strictStore == null) store.find(retirement.accountUuid, retirement.contentId)
            else strictStore.findForPublicationRecovery(retirement.accountUuid, retirement.contentId)
        if (objectSnapshot != null) {
            if (objectSnapshot.namespace != retirement.namespace ||
                objectSnapshot.messageUuid != retirement.messageUuid
            ) {
                throw IOException("Secure message retirement evidence conflicts with Store object")
            }
            store.delete(retirement.accountUuid, retirement.contentId)
            val remains = if (strictStore == null) store.find(retirement.accountUuid, retirement.contentId)
                else strictStore.findForPublicationRecovery(retirement.accountUuid, retirement.contentId)
            if (remains != null) {
                throw IOException("Secure message payload remains available after retirement")
            }
        }
        searchCoordinator?.deleteMessage(retirement.accountUuid, retirement.messageUuid)
        check(
            databaseBackend.updateSecureMessagePayloadRetirement(
                retirement.retirementId,
                SecureMessagePayloadRetirementPhase.STORE_RETIRED,
            ),
        ) {
            "Unable to advance secure message retirement evidence"
        }

        val persisted = databaseBackend.findSecureMessagePayloadReference(
            retirement.accountUuid,
            retirement.messageUuid,
        )
        when {
            persisted == null -> Unit
            persisted == expected -> check(
                databaseBackend.deleteSecureMessagePayloadReference(
                    retirement.accountUuid,
                    retirement.messageUuid,
                ),
            ) {
                "Unable to retire secure message payload relation"
            }

            else -> throw IOException("Secure message retirement evidence conflicts with relation")
        }
        check(
            databaseBackend.updateSecureMessagePayloadRetirement(
                retirement.retirementId,
                SecureMessagePayloadRetirementPhase.REFERENCE_RETIRED,
            ),
        ) {
            "Unable to record secure message payload relation retirement"
        }
        check(
            databaseBackend.updateSecureMessagePayloadRetirement(
                retirement.retirementId,
                SecureMessagePayloadRetirementPhase.FINALIZED,
            ),
        ) {
            "Unable to finalize secure message payload retirement"
        }
        check(databaseBackend.deleteSecureMessagePayloadRetirement(retirement.retirementId)) {
            "Unable to retire secure message retirement evidence"
        }
    }

    /** Only first, classified text publications can be reconstructed by the missing-index scan. */
    private fun shouldDeferInitialSearchIndex(
        publication: SecureMessagePayloadPublicationRecord,
        trackedText: Boolean,
    ): Boolean = Config.SCS_ASYNC_INITIAL_SEARCH_INDEX && searchCoordinator != null && trackedText &&
        !publication.hasEditIntent && publication.previousContentId == null &&
        !publication.publicationId.startsWith("incoming-muc/")

    /** Called only after classification and publication evidence are durably finalized. */
    private fun notifyInitialSearchIndexDeferred() {
        SearchDiagnostics.searchCount(SearchStage.INITIAL_DEFERRED, 1)
        try {
            // Signal only: the worker discovers exact missing references in SQL, not in this callback.
            onInitialSearchIndexDeferred?.run()
        } catch (_: RuntimeException) {
            // A lost wake cannot invalidate a committed message. Startup/periodic scans recover debt.
            SearchDiagnostics.searchCount(SearchStage.INITIAL_WAKE_FAILED, 1)
        }
    }

    /** Exceptional recovery path: runtime plaintext is unavailable after process death. */
    private fun indexCommittedPayload(reference: SecureMessagePayloadReference) {
        if (searchCoordinator == null) return
        withVerifiedIndexPlaintext(reference, null) { bytes -> indexPublishedPlaintext(reference, bytes) }
    }

    private fun <T> withVerifiedIndexPlaintext(
        reference: SecureMessagePayloadReference,
        admission: BooleanSupplier?,
        consume: (ByteArray) -> T,
    ): T {
        checkSearchRepairAdmission(admission)
        val readStarted = if (admission == null) 0L else SearchDiagnostics.searchStart()
        var readMeasured = false
        var plaintextBytes: ByteArray? = null
        try {
            val snapshot = store.find(reference.accountUuid, reference.contentId)
                ?.takeIf {
                    it.state == SecureContentState.COMMITTED &&
                        it.namespace == reference.namespace &&
                        it.messageUuid == reference.messageUuid
                }
                ?: throw IOException("Secure message payload is unavailable for indexing")
            checkSearchRepairAdmission(admission)
            val session = store.open(snapshot.handle)
            try {
                plaintextBytes = session.openPlaintextInputStream().use { input ->
                    val output = WipingByteArrayOutputStream(8 * 1024)
                    val buffer = ByteArray(8 * 1024)
                    try {
                        var total = 0
                        while (true) {
                            checkSearchRepairAdmission(admission)
                            val count = input.read(buffer)
                            if (count < 0) break
                            if (count == 0) continue
                            if (count > MAXIMUM_TEXT_BYTES - total) {
                                throw IOException("Secure message payload exceeds text limit")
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
                session.verifyTerminal()
                checkSearchRepairAdmission(admission)
            } finally {
                session.close()
            }
            SearchDiagnostics.searchEnd(SearchStage.REPAIR_READ_VERIFY, readStarted)
            readMeasured = true
            checkSearchRepairAdmission(admission)
            return consume(plaintextBytes ?: throw IOException("Secure message payload plaintext unavailable"))
        } finally {
            if (!readMeasured) SearchDiagnostics.searchEnd(SearchStage.REPAIR_READ_VERIFY, readStarted)
            plaintextBytes?.fill(0)
        }
    }

    /** Normal publication path: indexes only after Store commit and durable relation publication. */
    private fun indexPublishedPlaintext(
        reference: SecureMessagePayloadReference,
        plaintextUtf8: ByteArray,
    ) {
        val search = searchCoordinator ?: return
        if (databaseBackend.isMamCorrectionPayload(reference.accountUuid, reference.messageUuid)) return
        search.replaceMessage(reference.accountUuid, reference.messageUuid, decodeIndexPlaintext(plaintextUtf8))
    }

    private fun decodeIndexPlaintext(plaintextUtf8: ByteArray): String {
        if (plaintextUtf8.size > MAXIMUM_TEXT_BYTES) {
            throw IOException("Secure message payload exceeds text limit")
        }
        return StandardCharsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(plaintextUtf8))
            .toString()
    }

    private fun promoteOutgoingTextModeIfTracked(
        publication: SecureMessagePayloadPublicationRecord,
    ): Boolean = when (
        databaseBackend.getSecureMessagePayloadMode(
            publication.accountUuid,
            publication.messageUuid,
        )
    ) {
        null, SecureMessagePayloadMode.PROTECTED -> true
        SecureMessagePayloadMode.PENDING -> databaseBackend.updateSecureMessagePayloadMode(
            publication.accountUuid,
            publication.messageUuid,
            SecureMessagePayloadMode.PROTECTED,
        )
        SecureMessagePayloadMode.UNAVAILABLE -> false
    }

    private class WipingByteArrayOutputStream(size: Int) : ByteArrayOutputStream(size) {
        fun wipe() {
            buf.fill(0)
            reset()
        }
    }

    private companion object {
        const val MAXIMUM_TEXT_BYTES: Int = 256 * 1024
        const val MAX_PROTECTED_TEXT_READ_PLAN_MESSAGES: Int = 512
        const val MAXIMUM_SEARCH_REPAIR_BATCH: Int = 50
    }

    private inner class WriteSession(
        override val context: SecureMessagePayloadContext,
        private val handle: SecureContentHandle,
        private val storeWriter: SecureContentWriteSession,
        private val publication: SecureMessagePayloadPublicationRecord,
        private val outgoingTextModeTracked: Boolean,
        private val previousReference: SecureMessagePayloadReference?,
        private val generation: Long,
        private val incomingAcceptance: ((SecureMessagePayloadReference) -> Boolean)?,
    ) : SecureMessagePayloadWriteSession {
        private var terminal = false

        override fun openPlaintextOutputStream(): OutputStream {
            check(!terminal) { "Secure message payload writer is terminal" }
            if (publication.hasEditIntent) {
                check(Looper.myLooper() != Looper.getMainLooper()) { "Edit publication requires a worker" }
                requirePublicationAccess(generation)
            }
            val stream = storeWriter.openPlaintextOutputStream()
            if (!publication.hasEditIntent) return stream
            return object : java.io.FilterOutputStream(stream) {
                override fun write(value: Int) {
                    requirePublicationAccess(generation)
                    out.write(value)
                }

                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                    requirePublicationAccess(generation)
                    out.write(bytes, offset, length)
                }
            }
        }

        override fun commitAndPublish(): SecureMessagePayloadReference =
            commitAndPublishInternal(null)

        override fun commitAndPublish(
            indexPlaintextUtf8: ByteArray,
        ): SecureMessagePayloadReference = commitAndPublishInternal(indexPlaintextUtf8)

        private fun commitAndPublishInternal(
            indexPlaintextUtf8: ByteArray?,
        ): SecureMessagePayloadReference {
            check(!terminal) { "Secure message payload writer is terminal" }
            if (publication.hasEditIntent) {
                check(Looper.myLooper() != Looper.getMainLooper()) { "Edit publication requires a worker" }
            }
            // Typed publication admission belongs inside the cleanup boundary.
            if (!publication.hasEditIntent) requirePublicationAccess(generation)
            val untypedTransaction = if (publication.hasEditIntent) null else
                persistenceStage(Stage.SCS_PREPARE_COMMIT) { storeWriter.finishAndBeginCommit() }
            var transaction = untypedTransaction
            var storeCommitted = false
            var accepted = false
            try {
                requirePublicationAccess(generation)
                val activeTransaction = untypedTransaction ?:
                    persistenceStage(Stage.SCS_PREPARE_COMMIT) { storeWriter.finishAndBeginCommit() }
                transaction = activeTransaction
                persistenceStage(Stage.SCS_STORE_COMMIT) { activeTransaction.commit() }
                storeCommitted = true
                check(
                    publication.hasEditIntent || databaseBackend.updateSecureMessagePayloadPublication(
                        publication.publicationId,
                        SecureMessagePayloadPublicationPhase.STORE_COMMITTED,
                    ),
                ) {
                    "Unable to advance secure message publication evidence"
                }
                val reference = SecureMessagePayloadReference(
                    accountUuid = context.accountUuid,
                    messageUuid = context.messageUuid,
                    contentId = handle.contentId,
                    namespace = context.namespace,
                )
                if (publication.hasEditIntent) {
                    finishCommittedEdit(publication, generation) { accepted = true }
                    terminal = true
                    return reference
                }
                requirePublicationAccess(generation)
                val linked = if (incomingAcceptance != null) {
                    incomingAcceptance.invoke(reference)
                } else if (previousReference == null) {
                    databaseBackend.linkSecureMessagePayloadReference(reference)
                } else {
                    databaseBackend.replaceSecureMessagePayloadReference(
                        previousReference,
                        reference,
                    )
                }
                check(linked) {
                    "Unable to publish secure message payload relation"
                }
                check(
                    databaseBackend.updateSecureMessagePayloadPublication(
                        publication.publicationId,
                        SecureMessagePayloadPublicationPhase.MESSAGE_LINKED,
                    ),
                ) {
                    "Unable to record secure message payload relation"
                }
                val deferred = shouldDeferInitialSearchIndex(publication, outgoingTextModeTracked)
                if (deferred) {
                    // Preserve existing input validation and the no-buffer path's terminal verification.
                    // The repository's post-publication read/verification remains unchanged.
                    if (indexPlaintextUtf8 == null) {
                        withVerifiedIndexPlaintext(reference, null) { bytes -> decodeIndexPlaintext(bytes) }
                    } else {
                        decodeIndexPlaintext(indexPlaintextUtf8)
                    }
                } else if (indexPlaintextUtf8 == null) {
                    indexCommittedPayload(reference)
                } else {
                    indexPublishedPlaintext(reference, indexPlaintextUtf8)
                }
                if (outgoingTextModeTracked) {
                    check(promoteOutgoingTextModeIfTracked(publication)) {
                        "Unable to publish secure outgoing text payload classification"
                    }
                }
                if (previousReference != null) {
                    store.delete(previousReference.accountUuid, previousReference.contentId)
                    check(
                        store.find(previousReference.accountUuid, previousReference.contentId) == null,
                    ) {
                        "Previous secure message payload remains available"
                    }
                }
                check(
                    databaseBackend.updateSecureMessagePayloadPublication(
                        publication.publicationId,
                        SecureMessagePayloadPublicationPhase.FINALIZED,
                    ),
                ) {
                    "Unable to finalize secure message publication"
                }
                check(databaseBackend.deleteSecureMessagePayloadPublication(publication.publicationId)) {
                    "Unable to retire secure message publication evidence"
                }
                terminal = true
                if (deferred) notifyInitialSearchIndexDeferred()
                return reference
            } catch (error: Exception) {
                terminal = true
                if (incomingAcceptance != null && storeCommitted &&
                    databaseBackend.findSecureMessagePayloadReference(context.accountUuid, context.messageUuid)?.contentId != handle.contentId) {
                    try {
                        discardIncomingCandidate(publication)
                    } catch (cleanup: Exception) {
                        error.addSuppressed(cleanup)
                    }
                }
                if (accepted) throw AcceptedEditNeedsFinalization(error)
                if (!storeCommitted) {
                    try {
                        if (transaction == null) storeWriter.abort() else transaction.abort()
                    } catch (_: Exception) {
                    }
                    databaseBackend.updateSecureMessagePayloadPublication(
                        publication.publicationId,
                        SecureMessagePayloadPublicationPhase.FAILED,
                    )
                    if (!publication.hasEditIntent && outgoingTextModeTracked && previousReference == null) {
                        databaseBackend.updateSecureMessagePayloadMode(
                            context.accountUuid,
                            context.messageUuid,
                            SecureMessagePayloadMode.UNAVAILABLE,
                        )
                    }
                }
                throw error
            } finally {
                if (publication.hasEditIntent) activeTypedPublications.remove(publication.publicationId)
            }
        }

        override fun abort() {
            if (terminal) return
            if (publication.hasEditIntent) {
                check(Looper.myLooper() != Looper.getMainLooper()) { "Edit publication requires a worker" }
            }
            var storeAborted = false
            try {
                storeWriter.abort()
                storeAborted = store.find(handle.accountUuid, handle.contentId)
                    ?.state == SecureContentState.ABORTED
            } finally {
                try {
                    databaseBackend.updateSecureMessagePayloadPublication(
                        publication.publicationId,
                        SecureMessagePayloadPublicationPhase.FAILED,
                    )
                    if (storeAborted && !publication.hasEditIntent) {
                        databaseBackend.deleteSecureMessagePayloadPublication(publication.publicationId)
                    }
                    if (!publication.hasEditIntent && outgoingTextModeTracked && previousReference == null) {
                        databaseBackend.updateSecureMessagePayloadMode(
                            context.accountUuid,
                            context.messageUuid,
                            SecureMessagePayloadMode.UNAVAILABLE,
                        )
                    }
                } finally {
                    terminal = true
                    if (publication.hasEditIntent) activeTypedPublications.remove(publication.publicationId)
                }
            }
        }
    }
}
