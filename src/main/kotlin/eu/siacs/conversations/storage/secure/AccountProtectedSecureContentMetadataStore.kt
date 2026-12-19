// Copyright (c) 2026 rockcutto
// SPDX-License-Identifier: MPL-2.0
// Provenance: NATIVE-ANDROID

package eu.siacs.conversations.storage.secure

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import com.google.crypto.tink.Aead
import eu.siacs.conversations.services.ContentPersistenceDiagnostics.Stage
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import org.json.JSONArray
import org.json.JSONObject

/**
 * Private v1 metadata persistence.
 *
 * Each serialized record is authenticated and encrypted with account-scoped material. The
 * preference key is only a non-secret digest index; it is not an account/content authorization
 * capability. A malformed, unverifiable, or mismatched record is treated as unavailable.
 */
internal class AccountProtectedSecureContentMetadataStore(
    private val preferences: SharedPreferences,
    private val readAead: (String) -> Aead?,
    private val writeAead: (String) -> Aead,
) : SecureContentMetadataStore {
    constructor(
        context: Context,
        keyMaterialStore: PersistentSecureContentKeyMaterialStore,
    ) : this(
        context.applicationContext.getSharedPreferences(
            PREFERENCES_NAME,
            Context.MODE_PRIVATE,
        ),
        keyMaterialStore::metadataAeadForRead,
        keyMaterialStore::metadataAeadForWrite,
    )

    private val authenticatedCache = SecureContentAuthenticatedMetadataCache()
    private val messageRelationIndex = SecureContentMessageRelationIndex()
    private var fullSnapshotLoaded = false
    private var cacheGeneration = 0L
    internal class SnapshotRevoked : IOException("Secure metadata snapshot was revoked")

    // Guarded by this store's monitor. Only durable publications are tracked.
    // A scan retains at most the last change per identity, including deletions.
    private class Scan {
        val changes = LinkedHashMap<Pair<String, String>, SecureContentMetadataRecord?>()
    }

    private val scans = HashSet<Scan>()

    private fun notePublication(record: SecureContentMetadataRecord, deleted: Boolean = false) {
        if (scans.isEmpty()) return
        val identity = record.accountUuid to record.contentId
        for (scan in scans) scan.changes[identity] = if (deleted) null else record
    }

    // Every editor ultimately writes the same Android preference file. Keep the write and any
    // rollback ordered so another editor cannot commit the failed editor's in-memory values.
    // Readers never take this lock.
    private val metadataWriter = ReentrantLock()
    // SharedPreferences exposes changes in memory before commit reports its disk result.
    // Readers continue to use the previous durable image until publication succeeds.
    private val committing = HashMap<String, Any?>()

    private fun stableValue(key: String): Any? =
        when {
            committing.containsKey(key) -> committing[key]
            key == RELATION_INDEX_VERSION_KEY -> preferences.getInt(key, 0)
            else -> preferences.getString(key, null)
        }

    private fun stableString(key: String): String? = stableValue(key) as? String

    private fun stableEntries(): Map<String, *> = preferences.all.toMutableMap().apply {
        committing.forEach { (key, old) ->
            if (old == null) remove(key) else put(key, old)
        }
    }

    /**
     * Best-effort publication for recoverable intermediate states (ALLOCATED, WRITING,
     * READY_TO_COMMIT, FAILED, ABORTED). [SharedPreferences.Editor.apply] updates the in-memory
     * image immediately and defers the disk write; the later durable COMMITTED [commit] flushes the
     * accumulated state in a single write. An interrupted best-effort write is recovered from the
     * recovery journal or the incomplete marker, so no rollback is performed here and the caller is
     * not blocked on a synchronous fsync.
     */
    private fun applyBestEffort(
        editor: SharedPreferences.Editor,
        publish: () -> Unit,
    ): Boolean =
        try {
            synchronized(this) {
                editor.apply()
                publish()
            }
            true
        } catch (_: RuntimeException) {
            false
        }

    private inline fun commit(
        editor: SharedPreferences.Editor,
        keys: Collection<String>,
        publish: () -> Unit = {},
    ): Boolean {
        val (generation, before) = synchronized(this) {
            cacheGeneration to keys.associateWith(::stableValue).also { committing.putAll(it) }
        }
        var durable = false
        var restored = false
        try {
            persistenceStage(Stage.SCS_METADATA_PREFS_COMMIT) {
                durable = editor.commit()
            }
            return durable
        } finally {
            // commit(false) still modified the preference object's in-memory map. Restore the
            // exact prior values while the writer still owns these record/relation keys.
            try {
                if (!durable) {
                    restored = try {
                        val rollback = preferences.edit()
                        before.forEach { (key, value) ->
                            when (value) {
                                is String -> rollback.putString(key, value)
                                is Int -> rollback.putInt(key, value)
                                else -> rollback.remove(key)
                            }
                        }
                        rollback.commit()
                    } catch (_: RuntimeException) {
                        false
                    }
                }
            } finally {
                synchronized(this) {
                    if (durable) {
                        if (generation == cacheGeneration) publish() else resetAuthenticatedState()
                    }
                    if (durable || restored) {
                        before.keys.forEach { committing.remove(it) }
                    } else {
                        // The previous disk image is unconfirmed. Keep the stable-value overlay
                        // and discard authenticated caches rather than exposing ambiguous values.
                        resetAuthenticatedState()
                    }
                }
            }
        }
    }

    private fun changedKeys(accountUuid: String, contentId: String, messageUuid: String? = null): List<String> =
        listOfNotNull(
            recordKey(accountUuid, contentId),
            incompleteKey(accountUuid, contentId),
            messageUuid?.let { relationKey(accountUuid, it) },
        )

    /**
     * Drops process-local authenticated metadata after a crypto-epoch transition.
     *
     * This deliberately does not scan persistent metadata. Exact content lookups authenticate
     * records lazily; callers that explicitly enumerate by account/message pay for a full snapshot.
     */
    @Synchronized
    internal fun resetAuthenticatedState() {
        cacheGeneration++
        scans.forEach { it.changes.clear() }
        scans.clear()
        authenticatedCache.rebuild(emptyList())
        messageRelationIndex.rebuild(emptyList())
        fullSnapshotLoaded = false
    }

    internal fun reloadAuthenticatedSnapshot() {
        withFullSnapshot(force = true) { Unit }
    }

    private fun <T> withFullSnapshot(force: Boolean = false, read: () -> T): T {
        val scan = Scan()
        val entries = synchronized(this) {
            if (!force && fullSnapshotLoaded) return read()
            stableEntries().also { scans.add(scan) }
        }
        try {
            // Decrypt outside both the publication monitor and the writer lock.
            val scanStarted = System.nanoTime()
            val records = readAllAuthenticatedRecords(entries)
            SecureColdStartPerfTrace.stage("store_metadata_scan", System.nanoTime() - scanStarted)
            SecureColdStartPerfTrace.increment("store_metadata_records", records.size.toLong())
            val indexDuration: Long
            val result = synchronized(this) {
                // resetAuthenticatedState detaches all scans of the previous epoch.
                if (!scans.remove(scan)) throw SnapshotRevoked()
                authenticatedCache.rebuild(records)
                for ((identity, current) in scan.changes) {
                    if (current == null) authenticatedCache.remove(identity.first, identity.second)
                    else authenticatedCache.put(current)
                }
                val indexStarted = System.nanoTime()
                messageRelationIndex.rebuild(
                    if (scan.changes.isEmpty()) records else authenticatedCache.allRecords(),
                )
                indexDuration = System.nanoTime() - indexStarted
                fullSnapshotLoaded = true
                read()
            }
            SecureColdStartPerfTrace.stage("store_message_index_rebuild", indexDuration)
            return result
        } finally {
            synchronized(this) { scans.remove(scan) }
        }
    }

    override fun create(
        metadata: SecureContentMetadata,
        storageLocator: String?,
    ): SecureContentMetadataRecord {
        val now = System.currentTimeMillis()
        val normalized = metadata.copy(createdAt = metadata.createdAt.takeIf { it > 0L } ?: now)
        val record = SecureContentMetadataRecord(normalized, storageLocator, now)
        val key = recordKey(record.accountUuid, record.contentId)
        val before = snapshot(key)
        check(before.second == null) { "Secure content identity is already allocated" }
        val editor = editorFor(record)
        return metadataWriter.withLock {
            check(before == snapshot(key)) {
                "Secure content identity is already allocated"
            }
            check(record.messageUuid?.let {
                updateRelationEditor(editor, record.accountUuid, it, record.contentId, add = true)
            } != false) { "Secure media relation index is unreadable" }
            val publish = {
                authenticatedCache.put(record)
                notePublication(record)
                messageRelationIndex.add(record)
            }
            // An initial-text reservation starts directly in WRITING and must be durable before the
            // SQL publication journal is written. A media allocation (ALLOCATED) is recovered from
            // its incomplete marker and may be published best-effort.
            if (record.metadata.state == SecureContentState.WRITING) {
                check(commit(editor, changedKeys(record.accountUuid, record.contentId, record.messageUuid)) {
                    publish()
                }) { "Unable to persist secure content metadata" }
            } else {
                check(applyBestEffort(editor, publish)) { "Unable to persist secure content metadata" }
            }
            record
        }
    }

    /**
     * Exact lookup stays O(1) with respect to total Secure Content size.
     *
     * The deterministic preference key lets us authenticate only the requested record instead of
     * eagerly decrypting every metadata entry at process start.
     */
    override fun find(accountUuid: String, contentId: String): SecureContentMetadataRecord? {
        val readScope = SecureContentMetadataAeadReadScope(::aeadForRead)
        return try {
            findInternal(accountUuid, contentId, readScope)
        } finally {
            SecureColdStartPerfTrace.increment(
                "store_metadata_exact_aead_resolves",
                readScope.resolveCount.toLong(),
            )
        }
    }

    /**
     * Bounded account/page lookup scope. It reuses the account metadata AEAD only for the lifetime
     * of the current read plan and never builds a global metadata snapshot.
     */
    internal fun beginReadScope(accountUuid: String): MetadataReadScope {
        require(accountUuid.isNotBlank()) { "accountUuid must not be blank" }
        return MetadataReadScope(
            accountUuid,
            SecureContentMetadataAeadReadScope(::aeadForRead),
        )
    }

    internal fun findForRecovery(accountUuid: String, contentId: String): SecureContentMetadataRecord? {
        val key = recordKey(accountUuid, contentId)
        val before = snapshot(key)
        val record = find(accountUuid, contentId)
        synchronized(this) {
            if (committing.containsKey(key) || before != snapshot(key) || record == null && before.second != null) {
                throw IOException("Protected content metadata is unreadable")
            }
        }
        return record
    }

    private fun snapshot(key: String): Pair<Long, String?> =
        synchronized(this) { cacheGeneration to stableString(key) }

    private fun findInternal(
        accountUuid: String,
        contentId: String,
        readScope: SecureContentMetadataAeadReadScope,
        expectedGeneration: Long? = null,
    ): SecureContentMetadataRecord? {
        val key = recordKey(accountUuid, contentId)
        val before = synchronized(this) {
            if (expectedGeneration != null && expectedGeneration != cacheGeneration) throw SnapshotRevoked()
            authenticatedCache.find(accountUuid, contentId)?.let { return it }
            snapshot(key)
        }
        val encoded = before.second ?: return null
        val record = decodePreferenceRecord(key, encoded, readScope)
            ?.takeIf { it.accountUuid == accountUuid && it.contentId == contentId }
            ?: return null
        return synchronized(this) {
            if (before != snapshot(key)) return@synchronized null
            authenticatedCache.put(record)
            messageRelationIndex.add(record)
            record
        }
    }

    internal inner class MetadataReadScope(
        private val accountUuid: String,
        private val readScope: SecureContentMetadataAeadReadScope,
    ) : AutoCloseable {
        private var closed = false
        private var reads = 0
        private val generation = synchronized(this@AccountProtectedSecureContentMetadataStore) {
            cacheGeneration
        }

        fun find(contentId: String): SecureContentMetadataRecord? =
            synchronized(this@MetadataReadScope) {
                check(!closed) { "Secure metadata read scope is closed" }
                reads++
                findInternal(accountUuid, contentId, readScope)
            }

        fun byMessage(messageUuid: String): List<SecureContentMetadataRecord> =
            synchronized(this@MetadataReadScope) {
                check(!closed) { "Secure metadata read scope is closed" }
                // Until the service's one-time migration completes, a missing relation
                // is inconclusive. Reuse the authenticated snapshot for legacy stores.
                val legacy = synchronized(this@AccountProtectedSecureContentMetadataStore) {
                    if (generation != cacheGeneration) throw SnapshotRevoked()
                    (stableValue(RELATION_INDEX_VERSION_KEY) as Int) < RELATION_INDEX_VERSION
                }
                if (legacy) {
                    return@synchronized withFullSnapshot {
                        if (generation != cacheGeneration) throw SnapshotRevoked()
                        messageRelationIndex.contentIds(accountUuid, messageUuid).map { id ->
                            authenticatedCache.find(accountUuid, id)
                                ?.takeIf { it.messageUuid == messageUuid }
                                ?: throw IOException("Secure media relation metadata is unreadable")
                        }
                    }
                }
                findRelated(accountUuid, messageUuid, readScope, generation)
            }

        override fun close() {
            synchronized(this@MetadataReadScope) {
                if (closed) return
                SecureColdStartPerfTrace.increment(
                    "store_metadata_scoped_reads",
                    reads.toLong(),
                )
                SecureColdStartPerfTrace.increment(
                    "store_metadata_scoped_aead_resolves",
                    readScope.resolveCount.toLong(),
                )
                SecureColdStartPerfTrace.increment(
                    "store_metadata_scoped_accounts_resolved",
                    readScope.resolvedAccountCount.toLong(),
                )
                closed = true
            }
        }
    }

    override fun findByMessageUuid(
        accountUuid: String,
        messageUuid: String,
    ): List<SecureContentMetadataRecord> {
        val readScope = SecureContentMetadataAeadReadScope(::aeadForRead)
        return try {
            findRelated(accountUuid, messageUuid, readScope)
        } finally {
            SecureColdStartPerfTrace.increment("store_relation_aead_resolves", readScope.resolveCount.toLong())
        }
    }

    private fun findRelated(
        accountUuid: String,
        messageUuid: String,
        readScope: SecureContentMetadataAeadReadScope,
        expectedGeneration: Long? = null,
    ): List<SecureContentMetadataRecord> {
        val contentIds = synchronized(this) {
            val persistedCandidates =
                readRelationCandidates(accountUuid, messageUuid)
                    ?: throw IOException("Secure media relation index is unreadable")
            when {
                persistedCandidates.isNotEmpty() -> persistedCandidates.toList()
                fullSnapshotLoaded -> messageRelationIndex.contentIds(accountUuid, messageUuid)
                else -> emptyList()
            }
        }
        if (contentIds.isEmpty()) return emptyList()

        return try {
            contentIds.map { contentId ->
                findInternal(accountUuid, contentId, readScope, expectedGeneration)
                    ?.takeIf { it.messageUuid == messageUuid }
                    ?: throw IOException("Secure media relation metadata is unreadable")
            }
        } finally {
            SecureColdStartPerfTrace.increment(
                "store_relation_candidates",
                contentIds.size.toLong(),
            )
        }
    }

    override fun findByAccount(accountUuid: String): List<SecureContentMetadataRecord> =
        withFullSnapshot { authenticatedCache.findByAccount(accountUuid) }

    // updateState only transitions into WRITING (the no-journal recovery anchor), COMMITTED (the
    // publication barrier) or terminal FAILED/ABORTED tombstones. Each must stay durable so a crash
    // never leaves the object in an ambiguous, non-recoverable state. The recoverable
    // READY_TO_COMMIT intermediate is the only best-effort transition and is set by prepareCommit.
    override fun updateState(
        accountUuid: String,
        contentId: String,
        state: SecureContentState,
    ): Boolean = update(
        accountUuid,
        contentId,
        durable = true,
    ) { current ->
        current.copy(metadata = current.metadata.copy(state = state), updatedAt = System.currentTimeMillis())
    }

    override fun updateStorageLocator(
        accountUuid: String,
        contentId: String,
        storageLocator: String?,
    ): Boolean = update(accountUuid, contentId) { current ->
        current.copy(storageLocator = storageLocator, updatedAt = System.currentTimeMillis())
    }

    /** The recovery journal already contains the locator when this atomic edit is made. */
    internal fun prepareCommit(accountUuid: String, contentId: String, locator: String): Boolean =
        update(accountUuid, contentId) { current ->
            current.copy(
                metadata = current.metadata.copy(state = SecureContentState.READY_TO_COMMIT),
                storageLocator = locator,
                updatedAt = System.currentTimeMillis(),
            )
        }

    private fun update(
        accountUuid: String,
        contentId: String,
        durable: Boolean = false,
        transform: (SecureContentMetadataRecord) -> SecureContentMetadataRecord,
    ): Boolean {
        val key = recordKey(accountUuid, contentId)
        val before = snapshot(key)
        val current = find(accountUuid, contentId) ?: return false
        val updated = transform(current)
        return try {
            val editor = editorFor(updated)
            metadataWriter.withLock {
                if (before != snapshot(key)) return false
                val publish = {
                    authenticatedCache.put(updated)
                    notePublication(updated)
                }
                if (durable) {
                    commit(editor, changedKeys(accountUuid, contentId), publish)
                } else {
                    applyBestEffort(editor, publish)
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    override fun deleteMetadata(accountUuid: String, contentId: String): Boolean {
        val key = recordKey(accountUuid, contentId)
        val before = snapshot(key)
        val existing = find(accountUuid, contentId) ?: return false
        return metadataWriter.withLock {
            if (before != snapshot(key)) return false
            val editor = preferences.edit().remove(key).remove(incompleteKey(accountUuid, contentId))
            existing.messageUuid?.let {
                updateRelationEditor(editor, accountUuid, it, contentId, add = false)
            }
            commit(editor, changedKeys(accountUuid, contentId, existing.messageUuid)) {
                authenticatedCache.remove(accountUuid, contentId)
                messageRelationIndex.remove(existing)
                notePublication(existing, deleted = true)
            }
        }
    }

    /**
     * One-time compatibility maintenance for stores created before the persistent relation
     * accelerator existed. The scan is intentionally never part of normal lookup/cold start.
     *
     * Returned relation candidates remain non-authoritative: every consumer still authenticates
     * the exact metadata record selected by contentId.
     */
    internal fun backfillMessageRelationIndexIfNeeded(): Boolean = metadataWriter.withLock {
        val indexVersion = synchronized(this) { stableValue(RELATION_INDEX_VERSION_KEY) as Int }
        if (indexVersion >= RELATION_INDEX_VERSION) {
            return false
        }

        val records = readAllAuthenticatedRecords(synchronized(this) { stableEntries() }, traceCounters = false)
        val relations = LinkedHashMap<String, LinkedHashSet<String>>()
        records.forEach { record ->
            val messageUuid = record.messageUuid ?: return@forEach
            relations
                .getOrPut(relationKey(record.accountUuid, messageUuid)) { LinkedHashSet() }
                .add(record.contentId)
        }

        val editor = preferences.edit()
        val keys = preferences.all.keys
            .filter { it.startsWith(RELATION_PREFIX) || it.startsWith(INCOMPLETE_PREFIX) }
            .toMutableSet()
        keys.forEach { editor.remove(it) }
        relations.forEach { (key, ids) ->
            keys.add(key)
            editor.putString(key, encodeContentIds(ids))
        }
        records
            .filter { it.metadata.state.isIncompleteForRecovery() }
            .forEach { record ->
                val key = incompleteKey(record.accountUuid, record.contentId)
                keys.add(key)
                editor.putString(key, encodeIncompleteRoute(record.accountUuid, record.contentId))
            }
        editor.putInt(RELATION_INDEX_VERSION_KEY, RELATION_INDEX_VERSION)
        keys.add(RELATION_INDEX_VERSION_KEY)
        check(commit(editor, keys)) { "Unable to persist Secure Content relation index" }
        return true
    }

    /**
     * Small startup recovery inventory. Only objects whose write lifecycle was non-terminal when
     * the process stopped are listed; committed history is never enumerated here.
     */
    internal fun incompleteRecords(
        createdBeforeExclusive: Long? = null,
    ): List<SecureContentMetadataRecord> {
        val readScope = SecureContentMetadataAeadReadScope(::aeadForRead)
        val records = ArrayList<SecureContentMetadataRecord>()
        try {
            synchronized(this) { stableEntries() }
                .filterKeys { it.startsWith(INCOMPLETE_PREFIX) }
                .forEach { (key, raw) ->
                    val route = decodeIncompleteRoute(raw as? String) ?: return@forEach
                    if (incompleteKey(route.first, route.second) != key) return@forEach
                    val record = findInternal(route.first, route.second, readScope)
                        ?: return@forEach
                    if (record.metadata.state.isIncompleteForRecovery() &&
                        (createdBeforeExclusive == null ||
                            record.createdAt < createdBeforeExclusive)
                    ) {
                        records.add(record)
                    }
                }
        } finally {
            SecureColdStartPerfTrace.increment(
                "store_incomplete_aead_resolves",
                readScope.resolveCount.toLong(),
            )
        }
        return records
    }

    /**
     * Explicit full enumeration only. Normal startup/recovery and exact content reads must not call
     * this method because its cost grows with the entire Secure Content store.
     */
    internal fun allRecords(): List<SecureContentMetadataRecord> =
        withFullSnapshot { authenticatedCache.allRecords() }

    private fun readAllAuthenticatedRecords(
        entries: Map<String, *>,
        traceCounters: Boolean = true,
    ): List<SecureContentMetadataRecord> {
        val readScope = SecureContentMetadataAeadReadScope(::aeadForRead)
        val records = entries.entries.mapNotNull { (key, value) ->
            if (!key.startsWith(RECORD_PREFIX) || value !is String) null
            else decodePreferenceRecord(key, value, readScope)
        }
        if (traceCounters) {
            SecureColdStartPerfTrace.increment(
                "store_metadata_aead_resolves",
                readScope.resolveCount.toLong(),
            )
            SecureColdStartPerfTrace.increment(
                "store_metadata_accounts_resolved",
                readScope.resolvedAccountCount.toLong(),
            )
        }
        return records
    }

    private fun decodePreferenceRecord(
        preferenceKey: String,
        encoded: String,
        readScope: SecureContentMetadataAeadReadScope,
    ): SecureContentMetadataRecord? {
        return try {
            val ciphertext = Base64.decode(encoded, Base64.NO_WRAP)
            val preliminary = JSONObject(String(ciphertext, StandardCharsets.ISO_8859_1))
            // The opaque index alone is deliberately insufficient: select the AEAD only after
            // reading the account from authenticated plaintext is impossible. Therefore records
            // contain an independently protected routing header in the preference key.
            val accountUuid = preliminary.optString(ROUTING_ACCOUNT, "")
            val contentId = preliminary.optString(ROUTING_CONTENT, "")
            if (accountUuid.isBlank() || contentId.isBlank() ||
                recordKey(accountUuid, contentId) != preferenceKey
            ) {
                return null
            }
            val plaintext = readScope.forAccount(accountUuid)?.decrypt(
                Base64.decode(preliminary.optString(ROUTING_PAYLOAD, ""), Base64.NO_WRAP),
                SecureContentAssociatedData.forMetadata(accountUuid, contentId),
            ) ?: return null
            decodeRecord(JSONObject(String(plaintext, StandardCharsets.UTF_8)))
                .takeIf {
                    it.accountUuid == accountUuid &&
                        it.contentId == contentId
                }
        } catch (_: Exception) {
            null
        }
    }

    private fun editorFor(record: SecureContentMetadataRecord): SharedPreferences.Editor =
        preferences.edit()
            .putString(recordKey(record.accountUuid, record.contentId), encodeRecordEnvelope(record))
            .also { updateIncompleteEditor(it, record) }

    private fun encodeRecordEnvelope(record: SecureContentMetadataRecord): String {
        val accountUuid = record.accountUuid
        val contentId = record.contentId
        val plaintext = encodeRecord(record).toString().toByteArray(StandardCharsets.UTF_8)
        val protected = aeadForWrite(accountUuid).encrypt(
            plaintext,
            SecureContentAssociatedData.forMetadata(accountUuid, contentId),
        )
        // This routing header is deliberately non-authoritative. Its values are re-bound by
        // AEAD associated data and the canonical digest key before a record is accepted.
        val envelope = JSONObject()
            .put(ROUTING_ACCOUNT, accountUuid)
            .put(ROUTING_CONTENT, contentId)
            .put(ROUTING_PAYLOAD, Base64.encodeToString(protected, Base64.NO_WRAP))
        return Base64.encodeToString(
            envelope.toString().toByteArray(StandardCharsets.ISO_8859_1),
            Base64.NO_WRAP,
        )
    }

    private fun updateIncompleteEditor(
        editor: SharedPreferences.Editor,
        record: SecureContentMetadataRecord,
    ) {
        val key = incompleteKey(record.accountUuid, record.contentId)
        if (record.metadata.state.isIncompleteForRecovery()) {
            editor.putString(
                key,
                encodeIncompleteRoute(record.accountUuid, record.contentId),
            )
        } else {
            editor.remove(key)
        }
    }

    /**
     * Persistent relation data is only a routing accelerator. A malformed value is therefore
     * treated as unavailable and never trusted to authorize or disambiguate a Store object.
     */
    private fun readRelationCandidates(
        accountUuid: String,
        messageUuid: String,
    ): LinkedHashSet<String>? {
        val raw = synchronized(this) { stableString(relationKey(accountUuid, messageUuid)) }
            ?: return LinkedHashSet()
        return try {
            val array = JSONArray(raw)
            val result = LinkedHashSet<String>()
            for (index in 0 until array.length()) {
                val contentId = array.optString(index, "")
                if (contentId.isBlank()) return null
                result.add(contentId)
            }
            result
        } catch (_: Exception) {
            null
        }
    }

    private fun updateRelationEditor(
        editor: SharedPreferences.Editor,
        accountUuid: String,
        messageUuid: String,
        contentId: String,
        add: Boolean,
    ): Boolean {
        val ids = readRelationCandidates(accountUuid, messageUuid) ?: return false
        if (add) {
            ids.add(contentId)
        } else {
            ids.remove(contentId)
        }
        val key = relationKey(accountUuid, messageUuid)
        if (ids.isEmpty()) {
            editor.remove(key)
        } else {
            editor.putString(key, encodeContentIds(ids))
        }
        return true
    }

    private fun encodeContentIds(ids: Iterable<String>): String =
        JSONArray().apply { ids.forEach { contentId -> put(contentId) } }.toString()

    private fun encodeIncompleteRoute(accountUuid: String, contentId: String): String =
        JSONObject()
            .put(ROUTING_ACCOUNT, accountUuid)
            .put(ROUTING_CONTENT, contentId)
            .toString()

    private fun decodeIncompleteRoute(raw: String?): Pair<String, String>? {
        if (raw == null) return null
        return try {
            val json = JSONObject(raw)
            val accountUuid = json.optString(ROUTING_ACCOUNT, "")
            val contentId = json.optString(ROUTING_CONTENT, "")
            if (accountUuid.isBlank() || contentId.isBlank()) null
            else Pair(accountUuid, contentId)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Reads/recovery resolve existing account material only. Routing values originate outside the
     * authenticated record payload and therefore must never trigger key-material creation.
     */
    private fun aeadForRead(accountUuid: String): Aead? =
        readAead(accountUuid)

    /** Allocation/write is the only metadata path permitted to create account material. */
    private fun aeadForWrite(accountUuid: String): Aead =
        writeAead(accountUuid)

    private fun encodeRecord(record: SecureContentMetadataRecord): JSONObject =
        JSONObject()
            .put("accountUuid", record.accountUuid)
            .put("contentId", record.contentId)
            .put("namespace", record.namespace)
            .put("messageUuid", record.messageUuid ?: JSONObject.NULL)
            .put("mimeType", record.metadata.mimeType ?: JSONObject.NULL)
            .put("fileName", record.metadata.fileName ?: JSONObject.NULL)
            .put("sizeBytes", record.metadata.sizeBytes ?: JSONObject.NULL)
            .put("state", record.metadata.state.persistedValue)
            .put("cryptoVersion", record.metadata.cryptoVersion ?: JSONObject.NULL)
            .put("createdAt", record.createdAt)
            .put("storageLocator", record.storageLocator ?: JSONObject.NULL)
            .put("updatedAt", record.updatedAt)

    private fun decodeRecord(json: JSONObject): SecureContentMetadataRecord {
        val metadata = SecureContentMetadata(
            accountUuid = json.getString("accountUuid"),
            contentId = json.getString("contentId"),
            namespace = json.getString("namespace"),
            messageUuid = json.optStringOrNull("messageUuid"),
            mimeType = json.optStringOrNull("mimeType"),
            fileName = json.optStringOrNull("fileName"),
            sizeBytes = json.optLongOrNull("sizeBytes"),
            state = SecureContentState.fromPersistedValue(json.getString("state")),
            cryptoVersion = json.optIntOrNull("cryptoVersion"),
            createdAt = json.getLong("createdAt"),
        )
        return SecureContentMetadataRecord(
            metadata = metadata,
            storageLocator = json.optStringOrNull("storageLocator"),
            updatedAt = json.getLong("updatedAt"),
        )
    }

    private fun JSONObject.optStringOrNull(name: String): String? =
        if (!has(name) || isNull(name)) null else getString(name)

    private fun JSONObject.optLongOrNull(name: String): Long? =
        if (isNull(name)) null else getLong(name)

    private fun JSONObject.optIntOrNull(name: String): Int? =
        if (isNull(name)) null else getInt(name)

    private fun recordKey(accountUuid: String, contentId: String): String =
        RECORD_PREFIX + digest(
            SecureContentAssociatedData.forMetadata(accountUuid, contentId),
        )

    private fun relationKey(accountUuid: String, messageUuid: String): String =
        RELATION_PREFIX + digest(
            ("relation-v1\u0000" + accountUuid + "\u0000" + messageUuid)
                .toByteArray(StandardCharsets.UTF_8),
        )

    private fun incompleteKey(accountUuid: String, contentId: String): String =
        INCOMPLETE_PREFIX + digest(
            SecureContentAssociatedData.forMetadata(accountUuid, contentId),
        )

    private fun SecureContentState.isIncompleteForRecovery(): Boolean =
        this != SecureContentState.COMMITTED &&
            this != SecureContentState.ABORTED &&
            this != SecureContentState.FAILED

    private fun digest(value: ByteArray): String =
        Base64.encodeToString(
            MessageDigest.getInstance("SHA-256").digest(value),
            Base64.NO_WRAP or Base64.URL_SAFE,
        )

    private companion object {
        const val PREFERENCES_NAME = "secure_content_metadata_v1"
        const val RECORD_PREFIX = "record."
        const val RELATION_PREFIX = "relation."
        const val INCOMPLETE_PREFIX = "incomplete."
        const val RELATION_INDEX_VERSION_KEY = "relation_index_version"
        const val RELATION_INDEX_VERSION = 1
        const val ROUTING_ACCOUNT = "account"
        const val ROUTING_CONTENT = "content"
        const val ROUTING_PAYLOAD = "payload"
    }
}
