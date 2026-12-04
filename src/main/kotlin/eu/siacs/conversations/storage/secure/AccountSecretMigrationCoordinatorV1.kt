// Copyright (c) 2026 rockcutto
// SPDX-License-Identifier: MPL-2.0
// Provenance: NATIVE-ANDROID

package eu.siacs.conversations.storage.secure

import android.content.Context
import eu.siacs.conversations.entities.Account
import eu.siacs.conversations.persistance.DatabaseBackend
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

enum class AccountSecretMigrationOutcomeV1 {
    COMMITTED,
    ALREADY_COMMITTED,
    LOCKED_OR_UNAVAILABLE,
    FAILED,
}

internal object AccountSecretAuthorityPolicyV1 {
    fun emptyMaskCanHydrate(privateKeyAlias: String?): Boolean =
        !privateKeyAlias.isNullOrEmpty()
}

object AccountSecretConnectionPolicyV1 {
    @JvmStatic
    fun permitsConnection(outcome: AccountSecretMigrationOutcomeV1): Boolean =
        outcome == AccountSecretMigrationOutcomeV1.COMMITTED ||
            outcome == AccountSecretMigrationOutcomeV1.ALREADY_COMMITTED
}


internal class AccountSecretMigrationCoordinatorV1 @JvmOverloads constructor(
    context: Context,
    private val database: DatabaseBackend,
    private val vault: PersistentAccountSecretVaultV1 =
        PersistentAccountSecretVaultV1(context.applicationContext),
    private val store: AccountSecretMigrationStoreV1 =
        AccountSecretMigrationStoreV1(context.applicationContext),
) {
    fun hydrate(account: Account): AccountSecretMigrationOutcomeV1 {
        if (!database.areMigratedAccountSecretsScrubbed(account.uuid)) {
            account.clearTransientAuthenticationSecrets()
            return AccountSecretMigrationOutcomeV1.FAILED
        }
        val accountUuid = account.uuid
        return when (val read = store.read(accountUuid)) {
            AccountSecretMigrationReadResultV1.Corrupt ->
                if (hydrateKnownAuthSecretsReadOnly(account)) {
                    AccountSecretMigrationOutcomeV1.ALREADY_COMMITTED
                } else {
                    AccountSecretMigrationOutcomeV1.FAILED
                }
            is AccountSecretMigrationReadResultV1.Present ->
                when (read.record.phase) {
                    AccountSecretMigrationPhaseV1.PREPARED ->
                        completePrepared(account, read.record)
                    AccountSecretMigrationPhaseV1.COMMITTED ->
                        if (read.record.expectedMask == 0) {
                            hydrateWithoutMask(account, journalCommitted = true)
                        } else if (hydrateFromVault(account, read.record.expectedMask)) {
                            AccountSecretMigrationOutcomeV1.ALREADY_COMMITTED
                        } else {
                            AccountSecretMigrationOutcomeV1.LOCKED_OR_UNAVAILABLE
                        }
                }
            AccountSecretMigrationReadResultV1.Absent -> hydrateWithoutMask(account, journalCommitted = false)
        }
    }

    private fun hydrateWithoutMask(
        account: Account,
        journalCommitted: Boolean,
    ): AccountSecretMigrationOutcomeV1 {
        if (hydrateKnownAuthSecretsReadOnly(account)) {
            return AccountSecretMigrationOutcomeV1.ALREADY_COMMITTED
        }
        if (AccountSecretAuthorityPolicyV1.emptyMaskCanHydrate(account.getPrivateKeyAlias()) &&
            (journalCommitted || vault.isWriteAvailable(account.uuid))
        ) {
            account.markSecretVaultHydrated()
            return AccountSecretMigrationOutcomeV1.ALREADY_COMMITTED
        }
        return AccountSecretMigrationOutcomeV1.LOCKED_OR_UNAVAILABLE
    }

    private fun completePrepared(
        account: Account,
        record: AccountSecretMigrationRecordV1,
    ): AccountSecretMigrationOutcomeV1 {
        if (!verifyPreparedEvidence(account.uuid, record)) {
            return AccountSecretMigrationOutcomeV1.LOCKED_OR_UNAVAILABLE
        }
        val committed =
            AccountSecretMigrationRecordV1(
                accountUuid = record.accountUuid,
                phase = AccountSecretMigrationPhaseV1.COMMITTED,
                expectedMask = record.expectedMask,
                evidenceValue = record.evidence(),
                updatedAt = System.currentTimeMillis().coerceAtLeast(record.updatedAt),
            )
        if (!store.write(committed)) {
            return AccountSecretMigrationOutcomeV1.FAILED
        }
        account.clearTransientAuthenticationSecrets()
        return if (hydrateFromVault(account, committed.expectedMask)) {
            AccountSecretMigrationOutcomeV1.COMMITTED
        } else {
            AccountSecretMigrationOutcomeV1.LOCKED_OR_UNAVAILABLE
        }
    }

    private fun verifyPreparedEvidence(
        accountUuid: String,
        record: AccountSecretMigrationRecordV1,
    ): Boolean {
        val digest = MessageDigest.getInstance("SHA-256")
        for (secret in Secret.values()) {
            if ((record.expectedMask and secret.bit) == 0) continue
            when (val opened = vault.open(secret.key(accountUuid))) {
                is AccountSecretVaultResultV1.Failure -> return false
                is AccountSecretVaultResultV1.Success -> {
                    val value = opened.value ?: return false
                    val ok =
                        value.use {
                            it.useBytes { bytes ->
                                if (bytes.isEmpty()) {
                                    false
                                } else {
                                    digest.update(
                                        secret.type.wireName.toByteArray(StandardCharsets.UTF_8),
                                    )
                                    digest.update(0.toByte())
                                    digest.update(bytes)
                                    true
                                }
                            }
                        }
                    if (!ok) return false
                }
            }
        }
        val actual = digest.digest()
        val expected = record.evidence()
        return try {
            MessageDigest.isEqual(actual, expected)
        } finally {
            actual.fill(0)
            expected.fill(0)
        }
    }

    /**
     * Read-only recovery for an install where legacy auth fields have already been scrubbed but the
     * migration journal is unavailable. Only successfully decrypted, non-empty known auth records
     * are copied into transient Account fields. No journal/DB/Vault writes happen here.
     */
    private fun hydrateKnownAuthSecretsReadOnly(account: Account): Boolean {
        account.clearTransientAuthenticationSecrets()
        var hydratedAny = false
        for (secret in Secret.values()) {
            when (val opened = vault.open(secret.key(account.uuid))) {
                is AccountSecretVaultResultV1.Failure -> {
                    account.clearTransientAuthenticationSecrets()
                    return false
                }
                is AccountSecretVaultResultV1.Success -> {
                    val value = opened.value ?: continue
                    val text =
                        value.use {
                            it.useBytes { bytes ->
                                if (bytes.isEmpty()) null
                                else String(bytes, StandardCharsets.UTF_8)
                            }
                        } ?: continue
                    secret.apply(account, text)
                    hydratedAny = true
                }
            }
        }
        if (hydratedAny) {
            account.markSecretVaultHydrated()
        }
        return hydratedAny
    }

    private fun hydrateFromVault(
        account: Account,
        expectedMaskOverride: Int? = null,
    ): Boolean {
        val read = store.read(account.uuid)
        val record =
            when (read) {
                is AccountSecretMigrationReadResultV1.Present -> read.record
                else -> return false
            }
        if (record.phase != AccountSecretMigrationPhaseV1.COMMITTED) {
            return false
        }
        val expectedMask = expectedMaskOverride ?: record.expectedMask
        if (expectedMask == 0) {
            account.clearTransientAuthenticationSecrets()
            if (
                AccountSecretAuthorityPolicyV1.emptyMaskCanHydrate(
                    account.getPrivateKeyAlias(),
                )
            ) {
                account.markSecretVaultHydrated()
                return true
            }
            return false
        }
        account.clearTransientAuthenticationSecrets()
        for (secret in Secret.values()) {
            if ((expectedMask and secret.bit) == 0) continue
            when (val opened = vault.open(secret.key(account.uuid))) {
                is AccountSecretVaultResultV1.Failure -> {
                    account.clearTransientAuthenticationSecrets()
                    return false
                }
                is AccountSecretVaultResultV1.Success -> {
                    val value = opened.value ?: run {
                        account.clearTransientAuthenticationSecrets()
                        return false
                    }
                    val text =
                        value.use {
                            it.useBytes { bytes -> String(bytes, StandardCharsets.UTF_8) }
                        }
                    secret.apply(account, text)
                }
            }
        }
        account.markSecretVaultHydrated()
        return true
    }

    private enum class Secret(
        val bit: Int,
        val type: AccountSecretTypeV1,
    ) {
        PASSWORD(1, AccountSecretTypeV1.XMPP_PASSWORD) {
            override fun apply(account: Account, value: String) = account.setPassword(value)
        },
        FAST_TOKEN(2, AccountSecretTypeV1.FAST_TOKEN) {
            override fun apply(account: Account, value: String) = account.setFastTokenValue(value)
        },
        PRE_AUTH(4, AccountSecretTypeV1.PRE_AUTH_REGISTRATION_TOKEN) {
            override fun apply(account: Account, value: String) {
                account.setKey(Account.KEY_PRE_AUTH_REGISTRATION_TOKEN, value)
            }
        };

        fun key(accountUuid: String) =
            AccountSecretKeyV1(accountUuid, type)

        abstract fun apply(account: Account, value: String)
    }
}
