package eu.siacs.conversations.storage.secure

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SecureMessageSearchIndexCodecTest {
    private val keyA = ByteArray(32) { index -> (index + 1).toByte() }
    private val keyB = ByteArray(32) { index -> (index + 33).toByte() }
    private val codec =
        SecureMessageSearchIndexCodec { accountUuid, input ->
            hmac(if (accountUuid == "account-a") keyA else keyB, input)
        }

    @Test
    fun indexContainsPrefixDigestWithoutPlaintext() {
        val terms = codec.indexTerms("account-a", "Привет World")
        val prefix = codec.prefixQueryTerm("account-a", "при")

        assertNotNull(prefix)
        assertTrue(terms.contains(prefix))
        assertFalse(terms.any { it.contains("привет", ignoreCase = true) })
        assertFalse(terms.any { it.contains("world", ignoreCase = true) })
    }

    @Test
    fun normalizationMakesCaseAndCompatibilityEquivalent() {
        assertEquals(
            codec.prefixQueryTerm("account-a", "WORLD"),
            codec.prefixQueryTerm("account-a", "world"),
        )
        assertEquals(
            codec.exactQueryTerm("account-a", "ＡＢＣ"),
            codec.exactQueryTerm("account-a", "abc"),
        )
    }

    @Test
    fun accountKeysPreventCrossAccountCorrelation() {
        assertNotEquals(
            codec.prefixQueryTerm("account-a", "hello"),
            codec.prefixQueryTerm("account-b", "hello"),
        )
    }

    @Test
    fun oneAndTwoCharacterPrefixesAreExcluded() {
        val terms = codec.indexTerms("account-a", "alpha")
        assertNull(codec.prefixQueryTerm("account-a", "a"))
        assertNull(codec.prefixQueryTerm("account-a", "al"))
        assertTrue(codec.prefixQueryTerms("account-a", "a").isEmpty())
        assertTrue(codec.prefixQueryTerms("account-a", "al").isEmpty())
        assertNotNull(codec.prefixQueryTerm("account-a", "alp"))
        assertTrue(terms.contains(codec.prefixQueryTerm("account-a", "alp")))
    }

    @Test
    fun indexEmitsOnlyThreePlusCharacterPrefixes() {
        val terms = codec.indexTerms("account-a", "hello")
        // 1 coverage marker + 1 exact token + 2 prefixes ("hel", "hell").
        assertEquals(4, terms.size)
        assertTrue(terms.contains(codec.exactQueryTerm("account-a", "hello")))
        assertTrue(terms.contains(codec.prefixQueryTerm("account-a", "hel")))
        assertTrue(terms.contains(codec.prefixQueryTerm("account-a", "hell")))
        assertNull(codec.prefixQueryTerm("account-a", "h"))
        assertNull(codec.prefixQueryTerm("account-a", "he"))
    }

    @Test
    fun shortQueryTermsAreEmptyWithoutThrowing() {
        assertEquals(0, codec.prefixQueryTerms("account-a", "a").size)
        assertEquals(0, codec.prefixQueryTerms("account-a", "ab").size)
        assertEquals(1, codec.prefixQueryTerms("account-a", "abc").size)
    }

    @Test
    fun shortExactTokensRemainIndexed() {
        val terms = codec.indexTerms("account-a", "a and b")
        assertTrue(terms.contains(codec.exactQueryTerm("account-a", "a")))
        assertTrue(terms.contains(codec.exactQueryTerm("account-a", "b")))
    }

    @Test
    fun cyrillicThreeCharacterPrefixIsIndexedAndQueryable() {
        val terms = codec.indexTerms("account-a", "привет")
        val query = codec.prefixQueryTerm("account-a", "при")
        assertNotNull(query)
        assertTrue(terms.contains(query))
        assertNull(codec.prefixQueryTerm("account-a", "пр"))
    }

    @Test
    fun punctuationSeparatedQueryUsesEveryNormalizedToken() {
        val indexed = codec.indexTerms("account-a", "foo bar baz")
        val query = codec.prefixQueryTerms("account-a", "foo-bar")

        assertEquals(2, query.size)
        assertTrue(indexed.containsAll(query))
        assertTrue(codec.matchesQueryGroup("foo bar baz", listOf("foo-bar"), emptyList()))
        assertFalse(codec.matchesQueryGroup("foo baz", listOf("foo-bar"), emptyList()))
    }

    @Test
    fun emailLikeQueryUsesTheSameTokensForIndexAndVerification() {
        val indexed = codec.indexTerms("account-a", "write to Name@example.com")
        val query = codec.prefixQueryTerms("account-a", "name@example.com")

        assertEquals(3, query.size)
        assertTrue(indexed.containsAll(query))
        assertTrue(
            codec.matchesQueryGroup(
                "write to Name@example.com",
                listOf("name@example.com"),
                emptyList(),
            ),
        )
    }

    @Test
    fun tokenlessPlaintextStillProducesCoverageMarker() {
        assertEquals(1, codec.indexTerms("account-a", "---").size)
        assertTrue(codec.prefixQueryTerms("account-a", "---").isEmpty())
        assertFalse(codec.matchesQueryGroup("---", listOf("---"), emptyList()))
    }

    @Test
    fun repairPreservesFullTokenSetAndCoverageMarker() {
        for (text in listOf("---", "Alpha alpha World", "Привет ＡＢＣ", "foo-bar")) {
            assertEquals(codec.indexTerms("account-a", text),
                codec.indexTerms("account-a", text, java.util.function.BooleanSupplier { true }))
        }
    }

    @Test
    fun repairStopsAfterRevocationDuringHmac() {
        var admitted = true
        var calls = 0
        val cancelling = SecureMessageSearchIndexCodec { _, input ->
            calls++
            admitted = false
            hmac(keyA, input)
        }
        val result = runCatching {
            cancelling.indexTerms("account-a", "many distinct words", java.util.function.BooleanSupplier { admitted })
        }
        assertTrue(result.exceptionOrNull() is java.util.concurrent.CancellationException)
        assertEquals(1, calls)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsInvalidHmacOutput() {
        SecureMessageSearchIndexCodec { _, _ -> ByteArray(16) }
            .indexTerms("account-a", "hello")
    }

    private fun hmac(key: ByteArray, input: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(input)
    }
}
