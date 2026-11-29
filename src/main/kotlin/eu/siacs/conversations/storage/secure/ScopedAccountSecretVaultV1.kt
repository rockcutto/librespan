// Copyright (c) 2026 rockcutto
// SPDX-License-Identifier: MPL-2.0
// Provenance: NATIVE-ANDROID

package eu.siacs.conversations.storage.secure

import android.content.Context
import java.nio.charset.StandardCharsets

/** Typed failure; only bounded reason codes are supplied, never identities or secret data. */
class OmemoSessionVaultException(val reason: String) :
    IllegalStateException("OMEMO session vault unavailable ($reason)")

object ScopedAccountSecretVaultV1 {
    @JvmStatic
    fun storeString(context: Context, accountUuid: String, type: String, scopeId: String, value: String?): Boolean {
        val secretType =
            try { AccountSecretTypeV1.valueOf(type) } catch (_: Exception) { return false }
        val key = AccountSecretKeyV1(accountUuid, secretType, scopeId)
        if (value.isNullOrEmpty()) {
            return when (PersistentAccountSecretVaultV1(context.applicationContext).delete(key)) {
                is AccountSecretVaultResultV1.Success -> true
                is AccountSecretVaultResultV1.Failure -> false
            }
        }
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        return try {
            val vault = PersistentAccountSecretVaultV1(context.applicationContext)
            when (vault.put(key, bytes)) {
                is AccountSecretVaultResultV1.Failure -> false
                is AccountSecretVaultResultV1.Success -> readString(context, accountUuid, type, scopeId) == value
            }
        } finally {
            bytes.fill(0)
        }
    }

    @JvmStatic
    fun readString(context: Context, accountUuid: String, type: String, scopeId: String): String? {
        val secretType =
            try { AccountSecretTypeV1.valueOf(type) } catch (_: Exception) { return null }
        val key = AccountSecretKeyV1(accountUuid, secretType, scopeId)
        return when (val opened = PersistentAccountSecretVaultV1(context.applicationContext).open(key)) {
            is AccountSecretVaultResultV1.Failure -> null
            is AccountSecretVaultResultV1.Success ->
                opened.value?.use { value -> value.useBytes { String(it, StandardCharsets.UTF_8) } }
        }
    }

    /** An unreadable record must not become an empty composer that deletes it on stop. */
    @JvmStatic
    fun readDraft(context: Context, accountUuid: String, conversationUuid: String): String? {
        val key = AccountSecretKeyV1(accountUuid, AccountSecretTypeV1.DRAFT_TEXT, conversationUuid)
        return when (val opened = PersistentAccountSecretVaultV1(context.applicationContext).open(key)) {
            is AccountSecretVaultResultV1.Failure -> throw IllegalStateException("Draft vault unavailable")
            is AccountSecretVaultResultV1.Success ->
                opened.value?.use { value -> value.useBytes { String(it, StandardCharsets.UTF_8) } }
        }
    }

    @JvmStatic
    fun storeBytes(context: Context, accountUuid: String, type: String, scopeId: String, value: ByteArray?): Boolean {
        val secretType =
            try { AccountSecretTypeV1.valueOf(type) } catch (_: Exception) { return false }
        val key = AccountSecretKeyV1(accountUuid, secretType, scopeId)
        if (value == null || value.isEmpty()) {
            return when (PersistentAccountSecretVaultV1(context.applicationContext).delete(key)) {
                is AccountSecretVaultResultV1.Success -> true
                is AccountSecretVaultResultV1.Failure -> false
            }
        }
        return when (PersistentAccountSecretVaultV1(context.applicationContext).put(key, value)) {
            is AccountSecretVaultResultV1.Failure -> false
            is AccountSecretVaultResultV1.Success -> {
                val opened = readBytes(context, accountUuid, type, scopeId)
                try {
                    opened != null && java.security.MessageDigest.isEqual(value, opened)
                } finally {
                    opened?.fill(0)
                }
            }
        }
    }

    /** Strict Signal read: only an actually absent record becomes null. */
    @JvmStatic
    fun readOmemoSession(context: Context, accountUuid: String, scopeId: String): ByteArray? {
        try {
            val key = AccountSecretKeyV1(accountUuid, AccountSecretTypeV1.OMEMO_SESSION, scopeId)
            return when (val result = PersistentAccountSecretVaultV1(context.applicationContext).open(key)) {
                is AccountSecretVaultResultV1.Failure ->
                    throw OmemoSessionVaultException("READ_${result.reason.name}")
                is AccountSecretVaultResultV1.Success ->
                    result.value?.use { secret -> secret.useBytes { it.copyOf() } }
            }
        } catch (failure: OmemoSessionVaultException) {
            throw failure
        } catch (_: RuntimeException) {
            throw OmemoSessionVaultException("READ_EXCEPTION")
        }
    }

    /** Check ciphertext persistence and index publication; failures abort this operation only. */
    @JvmStatic
    fun storeOmemoSession(context: Context, accountUuid: String, scopeId: String,
                          value: ByteArray, publishIndex: Runnable) {
        val mutation = OmemoSessionWriteGuard.mutation(accountUuid)
        var succeeded = false
        try {
            val key = AccountSecretKeyV1(accountUuid, AccountSecretTypeV1.OMEMO_SESSION, scopeId)
            val vault = PersistentAccountSecretVaultV1(context.applicationContext)
            vault.beforeRecordWrite = { mutation.beforeWrite() }
            when (val result = vault.put(key, value)) {
                is AccountSecretVaultResultV1.Failure ->
                    throw OmemoSessionVaultException("WRITE_${result.reason.name}")
                is AccountSecretVaultResultV1.Success -> Unit
            }
            when (val opened = vault.open(key)) {
                is AccountSecretVaultResultV1.Failure ->
                    throw OmemoSessionVaultException("VERIFY_${opened.reason.name}")
                is AccountSecretVaultResultV1.Success -> {
                    val verified = opened.value?.use { secret ->
                        secret.useBytes { java.security.MessageDigest.isEqual(value, it) }
                    } ?: false
                    if (!verified) throw OmemoSessionVaultException("VERIFY_MISMATCH")
                }
            }
            try {
                publishIndex.run()
            } catch (failure: OmemoSessionVaultException) {
                throw failure
            } catch (_: RuntimeException) {
                throw OmemoSessionVaultException("INDEX_WRITE_FAILED")
            }
            succeeded = true
        } catch (failure: OmemoSessionVaultException) {
            throw failure
        } catch (_: RuntimeException) {
            throw OmemoSessionVaultException(if (mutation.writeStarted)
                "WRITE_OUTCOME_UNCERTAIN" else "STORAGE_EXCEPTION")
        } finally {
            mutation.finish(succeeded)
        }
    }

    @JvmStatic
    fun readBytes(context: Context, accountUuid: String, type: String, scopeId: String): ByteArray? {
        val secretType =
            try { AccountSecretTypeV1.valueOf(type) } catch (_: Exception) { return null }
        val key = AccountSecretKeyV1(accountUuid, secretType, scopeId)
        return when (val opened = PersistentAccountSecretVaultV1(context.applicationContext).open(key)) {
            is AccountSecretVaultResultV1.Failure -> null
            is AccountSecretVaultResultV1.Success ->
                opened.value?.use { value -> value.useBytes { it.copyOf() } }
        }
    }

    @JvmStatic
    fun isAvailable(context: Context, accountUuid: String): Boolean =
        try {
            // Migration/generation needs write authority, not merely a pre-existing read envelope.
            // ROOT_V1 or ACTIVE High Security may create account material; LOCKED cannot.
            PersistentSecureContentKeyMaterialStore(context.applicationContext)
                .accountSecretAeadForWrite(accountUuid)
            true
        } catch (_: Exception) {
            false
        }
}
