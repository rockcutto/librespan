// Copyright (c) 2026 rockcutto
// SPDX-License-Identifier: MPL-2.0
// Provenance: NATIVE-ANDROID

package eu.siacs.conversations.storage.secure

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.google.common.io.BaseEncoding
import eu.siacs.conversations.services.ContentPersistenceDiagnostics as SearchDiagnostics
import eu.siacs.conversations.services.ContentPersistenceDiagnostics.SearchStage
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import java.util.function.BooleanSupplier
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey

/** Android Keystore backed account-scoped HMAC capability for the secure message blind index. */
class AndroidKeystoreSecureMessageSearchMacProvider : SecureMessageSearchMacProvider {
    private class AccountMacState(val mac: Mac) {
        val use = ReentrantLock(true)
    }

    private val lock = Any()
    private val accountStates = mutableMapOf<String, AccountMacState>()
    private val keyStore: KeyStore by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
    }

    override fun hmacSha256(accountUuid: String, input: ByteArray): ByteArray =
        withAccountMac(accountUuid) { mac -> mac.hmacSha256(input) }

    override fun hmacSha256ForRepair(
        accountUuid: String,
        input: ByteArray,
        admission: BooleanSupplier,
    ): ByteArray = useAccountMac(accountUuid, admission) { mac -> mac.hmacSha256(input) }

    override fun <T> withAccountMac(
        accountUuid: String,
        operation: (SecureMessageSearchMac) -> T,
    ): T = useAccountMac(accountUuid, null, operation)

    private fun <T> useAccountMac(
        accountUuid: String,
        admission: BooleanSupplier?,
        operation: (SecureMessageSearchMac) -> T,
    ): T {
        while (true) {
            checkSearchRepairAdmission(admission)
            val waitStarted = SearchDiagnostics.searchStart()
            val state = try {
                val selected = synchronized(lock) {
                    checkSearchRepairAdmission(admission)
                    accountStates.getOrPut(accountUuid) {
                        val key = loadOrCreateKey(aliasFor(accountUuid))
                        AccountMacState(Mac.getInstance(HMAC_ALGORITHM).apply { init(key) })
                    }
                }
                if (admission == null) {
                    selected.use.lock()
                } else {
                    // Timed, fair acquisition lets a revoked repair stop while a sync caller owns Mac.
                    while (!selected.use.tryLock(50, TimeUnit.MILLISECONDS)) {
                        checkSearchRepairAdmission(admission)
                    }
                }
                selected
            } finally {
                SearchDiagnostics.searchEnd(SearchStage.HMAC_WAIT, waitStarted)
            }
            try {
                // A previous failing caller may have evicted the Mac while this caller waited.
                if (!synchronized(lock) { accountStates[accountUuid] === state }) continue
                checkSearchRepairAdmission(admission)
                return operation(SecureMessageSearchMac { input ->
                    checkSearchRepairAdmission(admission)
                    val started = SearchDiagnostics.searchStart()
                    try {
                        // JCA Mac.doFinal() resets to the state established by init(key).
                        state.mac.doFinal(input)
                    } finally {
                        SearchDiagnostics.searchEnd(SearchStage.HMAC_CALL, started)
                    }
                })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                synchronized(lock) {
                    if (accountStates[accountUuid] === state) accountStates.remove(accountUuid)
                }
                throw error
            } finally {
                state.use.unlock()
            }
        }
    }

    private fun loadOrCreateKey(alias: String): SecretKey {
        val existing = keyStore.getKey(alias, null)
        if (existing is SecretKey) {
            return existing
        }
        val generator =
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                .setDigests(KeyProperties.DIGEST_SHA256)
                .build(),
        )
        return generator.generateKey()
    }

    private fun aliasFor(accountUuid: String): String {
        val digest =
            MessageDigest.getInstance("SHA-256")
                .digest(accountUuid.toByteArray(StandardCharsets.UTF_8))
        return ALIAS_PREFIX + BaseEncoding.base16().lowerCase().encode(digest)
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val HMAC_ALGORITHM = "HmacSHA256"
        private const val ALIAS_PREFIX = "neocont.secure-message-search.v1."
    }
}
