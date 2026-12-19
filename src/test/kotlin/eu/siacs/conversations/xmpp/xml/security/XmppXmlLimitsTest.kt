package eu.siacs.conversations.xmpp.xml.security

import android.util.Xml
import eu.siacs.conversations.xml.Tag
import eu.siacs.conversations.xmpp.xml.security.testchunks.ChunkPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.Reader
import java.io.StringReader

/**
 * Pins the production resource limits: values, internal consistency, and behaviour at
 * limit - 1, limit and limit + 1 on the Android platform parser.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class XmppXmlLimitsTest {

    private val d = XmppXmlLimits()

    // Parser read-ahead window; input ceilings are exact on the reader and this loose on a stanza.
    private val window = 8192

    private val header =
        "<stream:stream xmlns='jabber:client' " +
            "xmlns:stream='http://etherx.jabber.org/streams'>"
    private val footer = "</stream:stream>"

    private fun readAll(xml: String, limits: XmppXmlLimits = d): List<Tag> {
        val reader = StrictXmlTokenReader(Xml.newPullParser(), limits)
        reader.setInput(StringReader(xml))
        val tags = ArrayList<Tag>()
        while (true) tags.add(reader.readTag() ?: return tags)
    }

    private fun accepts(xml: String, limits: XmppXmlLimits = d) {
        readAll(xml, limits)
    }

    private fun rejects(xml: String, limits: XmppXmlLimits = d) {
        try {
            readAll(xml, limits)
        } catch (e: XmlProtocolException) {
            assertEquals(XmlStreamErrorCondition.RESOURCE_CONSTRAINT, e.condition)
            return
        }
        fail("expected resource-constraint")
    }

    private fun stanza(body: String) = "$header<message>$body</message>$footer"

    // --- the configured values -----------------------------------------------------------

    @Test
    fun productionValues() {
        assertEquals(64, d.maxDepth)
        assertEquals(32_768, d.maxElements)
        assertEquals(128, d.maxAttributesPerElement)
        assertEquals(65_536, d.maxAttributes)
        assertEquals(262_144, d.maxTokens)
        assertEquals(64 * 1024, d.maxMarkupChars)
        assertEquals(1_048_576, d.maxTokenInputChars)
        assertEquals(1_572_864, d.maxLogicalChars)
        assertEquals(2_097_152, d.maxFrameInputChars)
    }

    @Test
    fun sizeLimitsAreOrderedSoNoCeilingIsUnreachable() {
        assertTrue(d.maxMarkupChars <= d.maxTokenInputChars)
        assertTrue(d.maxTokenInputChars <= d.maxLogicalChars)
        assertTrue(d.maxLogicalChars <= d.maxFrameInputChars)
        assertTrue(d.maxAttributesPerElement <= d.maxAttributes)
    }

    @Test
    fun inconsistentLimitsAreRefused() {
        val bad = listOf<() -> XmppXmlLimits>(
            { d.copy(maxMarkupChars = d.maxTokenInputChars + 1) },
            { d.copy(maxTokenInputChars = d.maxLogicalChars + 1) },
            { d.copy(maxLogicalChars = d.maxFrameInputChars + 1) },
            { d.copy(maxAttributes = d.maxAttributesPerElement - 1) },
            { d.copy(maxDepth = 0) },
            { d.copy(maxElements = 0) },
            { d.copy(maxTokens = 0) },
            { d.copy(maxAttributesPerElement = 0) },
            { d.copy(maxMarkupChars = 0) }
        )

        for (build in bad) {
            try {
                build()
                fail("inconsistent limits accepted")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun wireByteBoundIsThreeBytesPerChar() {
        // Documented in XmppXmlLimits: 3 UTF-8 bytes cover any BMP char, 2 chars cover 4 bytes.
        assertEquals(6_291_456L, 3L * d.maxFrameInputChars)
    }

    // --- exact reader ceilings -----------------------------------------------------------

    /** Reads char by char so the budget arithmetic is exact. */
    private class Endless : Reader() {
        override fun read(cbuf: CharArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            cbuf[off] = 'x'
            return 1
        }

        override fun close() = Unit
    }

    private fun expectResourceConstraint(block: () -> Unit) {
        try {
            block()
        } catch (e: XmlProtocolException) {
            assertEquals(XmlStreamErrorCondition.RESOURCE_CONSTRAINT, e.condition)
            return
        }
        fail("expected resource-constraint")
    }

    @Test
    fun tokenCeilingIsExactAtMinusOneExactAndPlusOne() {
        val reader = BoundedXmlInputReader(Endless(), d)
        val one = CharArray(1)

        reader.beginToken()
        repeat(d.maxTokenInputChars - 1) { assertEquals(1, reader.read(one, 0, 1)) }
        assertEquals(1, reader.read(one, 0, 1)) // exactly the limit
        expectResourceConstraint { reader.read(one, 0, 1) } // limit + 1
    }

    @Test
    fun frameCeilingIsExactAtMinusOneExactAndPlusOne() {
        val reader = BoundedXmlInputReader(Endless(), d)
        val one = CharArray(1)
        var read = 0

        // A fresh token budget every 100k chars keeps only the frame ceiling in play.
        fun next() {
            if (read % 100_000 == 0) reader.beginToken()
            assertEquals(1, reader.read(one, 0, 1))
            read++
        }

        repeat(d.maxFrameInputChars - 1) { next() }
        next() // exactly the limit
        reader.beginToken()
        expectResourceConstraint { reader.read(one, 0, 1) } // limit + 1

        reader.resetFrame() // stanza boundary
        reader.beginToken()
        assertEquals(1, reader.read(one, 0, 1))
    }

    @Test
    fun markupCeilingIsExactAtMinusOneExactAndPlusOne() {
        fun tag(charsAfterLessThan: Int) =
            "<" + "a".repeat(charsAfterLessThan - 1) + ">"

        for (length in listOf(d.maxMarkupChars - 1, d.maxMarkupChars)) {
            val reader = BoundedXmlInputReader(StringReader(tag(length)), d)
            val buffer = CharArray(8192)
            while (reader.read(buffer, 0, buffer.size) >= 0) Unit
        }

        val reader = BoundedXmlInputReader(StringReader(tag(d.maxMarkupChars + 1)), d)
        expectResourceConstraint {
            val buffer = CharArray(8192)
            while (reader.read(buffer, 0, buffer.size) >= 0) Unit
        }
    }

    // --- stanza level, default limits ----------------------------------------------------

    @Test
    fun startTagAtTheMarkupCeiling() {
        // "<m x='" + value + "'/>": 8 chars of syntax after '<' besides the value.
        fun message(valueLength: Int) =
            "$header<m x='${"v".repeat(valueLength)}'/>$footer"

        val exact = d.maxMarkupChars - 8
        accepts(message(exact - 1))
        accepts(message(exact))
        rejects(message(exact + 1))
    }

    @Test
    fun startTagAtTheMarkupCeilingIsAcceptedWhateverTheReadSize() {
        // Regression: with one char per read the stream-level token budget was one char short
        // of "<" plus maxMarkupChars, so a tag exactly at the ceiling was rejected.
        fun message(valueLength: Int) =
            "$header<m x='${"v".repeat(valueLength)}'/>$footer"

        val exact = d.maxMarkupChars - 8

        for (plan in listOf(
            ChunkPlan.fixed(1),
            ChunkPlan.fixed(7),
            ChunkPlan.fixed(8192),
            ChunkPlan.WHOLE
        )) {
            for ((length, accepted) in listOf(exact - 1 to true, exact to true, exact + 1 to false)) {
                val reader = StrictXmlTokenReader(Xml.newPullParser(), d)
                reader.setInput(
                    eu.siacs.conversations.xmpp.xml.security.testchunks.FragmentingReader(message(length), plan)
                )

                try {
                    while (reader.readTag() != null) Unit
                    assertTrue("$plan length=$length must be rejected", accepted)
                } catch (e: XmlProtocolException) {
                    assertTrue("$plan length=$length rejected: ${e.condition}", !accepted)
                    assertEquals(XmlStreamErrorCondition.RESOURCE_CONSTRAINT, e.condition)
                }
            }
        }
    }

    @Test
    fun textTokenAtTheTokenCeiling() {
        // Parser read-ahead credits at most one chunk, so bracket the limit by that window.
        accepts(stanza("x".repeat(d.maxTokenInputChars - window)))
        accepts(stanza("x".repeat(1_000_000))) // a ~750 kB base64 payload
        rejects(stanza("x".repeat(d.maxTokenInputChars + window + 1)))
    }

    @Test
    fun logicalTextAcrossSeveralTokens() {
        // Each token is under its ceiling and the raw input is under the frame ceiling; only
        // the cumulative decoded size can reject.
        val half = 700_000
        accepts(stanza("x".repeat(half) + "&amp;" + "y".repeat(half)))
        rejects(stanza("x".repeat(half + 100_000) + "&amp;" + "y".repeat(half + 100_000)))
    }

    @Test
    fun frameCeilingIsIndependentOfLogicalAndTokenBudgets() {
        // 200k entities cost 1M raw chars but only 200k decoded chars and 200k tokens.
        fun body(tail: Int) =
            "&amp;".repeat(200_000) + "x".repeat(900_000) + "&amp;" + "y".repeat(tail)

        val under = stanza(body(50_000))
        assertTrue(under.length - header.length - footer.length < d.maxFrameInputChars)
        accepts(under)

        val over = stanza(body(300_000))
        assertTrue(over.length - header.length - footer.length > d.maxFrameInputChars + window)
        rejects(over)
    }

    @Test
    fun frameBudgetResetsAtEveryStanzaBoundary() {
        val first = "<message>${"x".repeat(700_000)}&amp;${"y".repeat(700_000)}</message>"
        val stream = header + first.repeat(4) + footer

        assertTrue(stream.length > 2 * d.maxFrameInputChars)
        assertEquals(14, readAll(stream).size) // stream start, 4 x (start, text, end), stream end
    }

    @Test
    fun elementCountAtMinusOneExactAndPlusOne() {
        fun message(elements: Int) = "$header<m>${"<a/>".repeat(elements - 1)}</m>$footer"

        accepts(message(d.maxElements - 1))
        accepts(message(d.maxElements))
        rejects(message(d.maxElements + 1))
    }

    @Test
    fun totalAttributesAtMinusOneExactAndPlusOne() {
        fun message(attributes: Int): String {
            val xml = StringBuilder("$header<m>")
            var left = attributes
            while (left > 0) {
                val count = minOf(left, d.maxAttributesPerElement)
                xml.append("<a ")
                for (i in 0 until count) xml.append("k$i='v' ")
                xml.append("/>")
                left -= count
            }
            return xml.append("</m>$footer").toString()
        }

        accepts(message(d.maxAttributes - 1))
        accepts(message(d.maxAttributes))
        rejects(message(d.maxAttributes + 1))
    }

    @Test
    fun tokenCountAtMinusOneExactAndPlusOne() {
        // <m> and </m> are 2 tokens; every entity is one more.
        fun message(entities: Int) = "$header<m>${"&amp;".repeat(entities)}</m>$footer"

        accepts(message(d.maxTokens - 3))
        accepts(message(d.maxTokens - 2))
        rejects(message(d.maxTokens - 1))
    }

    @Test
    fun countersResetAtTheNextStanzaAndAfterAStreamRestart() {
        val full = "<m>${"&amp;".repeat(d.maxTokens - 2)}</m>"
        val reader = StrictXmlTokenReader(Xml.newPullParser(), d)

        // Three stanzas at exactly the token ceiling, then the closing stream tag.
        reader.setInput(StringReader(header + full.repeat(3) + footer))
        var tags = 0
        while (reader.readTag() != null) tags++
        // stream start, 3 x (start, coalesced text, end), stream end
        assertEquals(11, tags)

        // Restart on the same parser: nothing is carried over from the previous stream.
        reader.setInput(StringReader(header + full + footer))
        tags = 0
        while (reader.readTag() != null) tags++
        assertEquals(5, tags)
    }

    // --- stream level --------------------------------------------------------------------

    @Test
    fun streamLevelWhitespaceIsBoundedByTheMarkupCeiling() {
        accepts(header + " ".repeat(60_000) + "<a/>" + " ".repeat(60_000) + footer)
        rejects(header + " ".repeat(d.maxMarkupChars + window + 1) + "<a/>" + footer)
        rejects("$header<a/>" + " ".repeat(d.maxMarkupChars + window + 1) + footer)
    }

    @Test
    fun nestingDepthAtMinusOneExactAndPlusOne() {
        fun nested(levels: Int) =
            header + "<a>".repeat(levels) + "</a>".repeat(levels) + footer

        accepts(nested(d.maxDepth - 1))
        accepts(nested(d.maxDepth))
        rejects(nested(d.maxDepth + 1))
    }

    // --- tiny configuration --------------------------------------------------------------

    @Test
    fun tinyConfigurationEnforcesEveryCounterAtTheBoundary() {
        val tiny = XmppXmlLimits(
            maxDepth = 3,
            maxElements = 6,
            maxAttributesPerElement = 3,
            maxAttributes = 5,
            maxTokens = 20,
            maxMarkupChars = 100,
            maxTokenInputChars = 120,
            maxLogicalChars = 200,
            maxFrameInputChars = 400
        )

        // depth
        accepts("$header<a><b><c/></b></a>$footer", tiny)
        rejects("$header<a><b><c><d/></c></b></a>$footer", tiny)
        // elements
        accepts("$header<m><a/><a/><a/><a/><a/></m>$footer", tiny)
        rejects("$header<m><a/><a/><a/><a/><a/><a/></m>$footer", tiny)
        // attributes per element
        accepts("$header<m a='1' b='2' c='3'/>$footer", tiny)
        rejects("$header<m a='1' b='2' c='3' d='4'/>$footer", tiny)
        // attributes per stanza
        accepts("$header<m a='1' b='2' c='3'><x a='1' b='2'/></m>$footer", tiny)
        rejects("$header<m a='1' b='2' c='3'><x a='1' b='2' c='3'/></m>$footer", tiny)
        // tokens: <m>, </m> and 17 entities = 19; 18 entities = 20 is the limit, 19 is over
        accepts("$header<m>${"&amp;".repeat(17)}</m>$footer", tiny)
        accepts("$header<m>${"&amp;".repeat(18)}</m>$footer", tiny)
        rejects("$header<m>${"&amp;".repeat(19)}</m>$footer", tiny)
        // markup: the stream header itself needs 85 of the 100 chars
        accepts("$header<m k='${"v".repeat(60)}'/>$footer", tiny)
        rejects("$header<m k='${"v".repeat(100)}'/>$footer", tiny)
        // logical
        accepts("$header<m>${"x".repeat(100)}</m>$footer", tiny)
        rejects("$header<m>${"x".repeat(100)}&amp;${"y".repeat(100)}</m>$footer", tiny)
    }
}
