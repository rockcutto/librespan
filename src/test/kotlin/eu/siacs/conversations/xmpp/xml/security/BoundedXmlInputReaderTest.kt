package eu.siacs.conversations.xmpp.xml.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.Reader
import java.io.StringReader

class BoundedXmlInputReaderTest {

    private val small = XmppXmlLimits(
        maxMarkupChars = 16,
        maxTokenInputChars = 64,
        maxLogicalChars = 100,
        maxFrameInputChars = 128
    )

    private val big = small.copy(
        maxTokenInputChars = 1000,
        maxLogicalChars = 1000,
        maxFrameInputChars = 1000
    )

    /** Delivers one char per call, so multi-char constructs always straddle read boundaries. */
    private class Trickle(private val text: String) : Reader() {
        private var index = 0

        override fun read(cbuf: CharArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (index >= text.length) return -1
            cbuf[off] = text[index++]
            return 1
        }

        override fun close() = Unit
    }

    private fun drain(reader: Reader): Int {
        val buffer = CharArray(37)
        var total = 0

        while (true) {
            val read = reader.read(buffer, 0, buffer.size)
            if (read < 0) return total
            total += read
        }
    }

    private fun bounded(
        text: String,
        limits: XmppXmlLimits = XmppXmlLimits(),
        trickle: Boolean = true
    ) = BoundedXmlInputReader(
        if (trickle) Trickle(text) else StringReader(text),
        limits
    )

    private fun rejection(block: () -> Unit): XmlStreamErrorCondition {
        try {
            block()
        } catch (e: XmlProtocolException) {
            return e.condition
        }
        fail("expected XmlProtocolException")
        throw AssertionError()
    }

    // --- byte ceilings -------------------------------------------------------------------

    @Test
    fun tokenCeilingAllowsExactlyTheLimitThenRejects() {
        val reader = bounded("x".repeat(65), small, trickle = false)
        val buffer = CharArray(100)

        assertEquals(64, reader.read(buffer, 0, buffer.size))
        assertEquals(
            XmlStreamErrorCondition.RESOURCE_CONSTRAINT,
            rejection { reader.read(buffer, 0, buffer.size) }
        )
    }

    @Test
    fun beginTokenRestoresTokenBudgetButNotFrameBudget() {
        val reader = bounded("x".repeat(128), small, trickle = false)
        val buffer = CharArray(64)

        assertEquals(64, reader.read(buffer, 0, 64))
        reader.beginToken()
        assertEquals(64, reader.read(buffer, 0, 64))

        // The frame budget (128) is exhausted although the token budget was restored.
        reader.beginToken()
        assertEquals(
            XmlStreamErrorCondition.RESOURCE_CONSTRAINT,
            rejection { reader.read(buffer, 0, 64) }
        )
    }

    @Test
    fun resetFrameRestoresFrameBudget() {
        val reader = bounded("x".repeat(256), small, trickle = false)
        val buffer = CharArray(64)

        repeat(2) {
            reader.beginToken()
            assertEquals(64, reader.read(buffer, 0, 64))
        }

        reader.resetFrame()
        reader.beginToken()
        assertEquals(64, reader.read(buffer, 0, 64))
    }

    @Test
    fun readNeverRequestsMoreThanTheRemainingBudgetFromUpstream() {
        val reader = bounded("x".repeat(500), small, trickle = false)

        // A large request is clamped, so the parser can never over-read past the ceiling.
        assertEquals(64, reader.read(CharArray(500), 0, 500))
    }

    @Test
    fun readArgumentsAreValidated() {
        val reader = bounded("abc", trickle = false)
        assertEquals(0, reader.read(CharArray(4), 0, 0))

        try {
            reader.read(CharArray(4), 3, 2)
            fail("expected IndexOutOfBoundsException")
        } catch (_: IndexOutOfBoundsException) {
        }
    }

    // --- single tag ceiling --------------------------------------------------------------

    @Test
    fun tagAtTheMarkupCeilingIsAcceptedAndOneMoreCharIsRejected() {
        val exact = "<" + "a".repeat(15) + ">"
        assertEquals(exact.length, drain(bounded(exact, small)))

        val over = "<" + "a".repeat(16) + ">"
        assertEquals(
            XmlStreamErrorCondition.RESOURCE_CONSTRAINT,
            rejection { drain(bounded(over, small)) }
        )
    }

    @Test
    fun textOutsideTagsIsNotSubjectToTheMarkupCeiling() {
        val xml = "<a>" + "x".repeat(60) + "</a>"
        val limits = big
        assertEquals(xml.length, drain(bounded(xml, limits)))
    }

    @Test
    fun markupCeilingResetsForEveryTag() {
        val tag = "<" + "a".repeat(15) + ">"
        val xml = tag.repeat(8)
        assertEquals(xml.length, drain(bounded(xml, big)))
    }

    @Test
    fun endTagsAreSubjectToTheMarkupCeiling() {
        val over = "</" + "a".repeat(16) + ">"
        assertEquals(
            XmlStreamErrorCondition.RESOURCE_CONSTRAINT,
            rejection { drain(bounded(over, small)) }
        )
    }

    @Test
    fun quotedGreaterThanDoesNotEndTheTag() {
        // The '>' inside the value must not let the scanner believe the tag ended.
        val hidden = "<a b='>>>>>>>>>>>>>>>>>>>>' c='1'>"
        assertEquals(
            XmlStreamErrorCondition.RESOURCE_CONSTRAINT,
            rejection { drain(bounded(hidden, small)) }
        )

        val hiddenDouble = "<a b=\"<>>>>>>>>>>>>>>>>>>>\" c='1'>"
        assertEquals(
            XmlStreamErrorCondition.RESOURCE_CONSTRAINT,
            rejection { drain(bounded(hiddenDouble, small)) }
        )
    }

    @Test
    fun otherQuoteKindInsideAValueDoesNotCloseIt() {
        val xml = "<a b=\"'>>>>>>>>>>>>\">"
        assertEquals(
            XmlStreamErrorCondition.RESOURCE_CONSTRAINT,
            rejection { drain(bounded(xml, small)) }
        )
    }

    @Test
    fun cdataContentIsNotScannedAsMarkupAndEndsAtItsTerminator() {
        val cdata = "<![CDATA[it's \"<b x='" + "y".repeat(100) + "]]>"
        assertEquals(
            cdata.length,
            drain(bounded(cdata, big))
        )

        // After the section the scanner is back in text and limits tags again.
        val after = cdata + "<" + "a".repeat(20) + ">"
        assertEquals(
            XmlStreamErrorCondition.RESOURCE_CONSTRAINT,
            rejection {
                drain(bounded(after, big))
            }
        )
    }

    @Test
    fun cdataTerminatorAfterExtraBracketsStillEndsTheSection() {
        val big = big
        val xml = "<![CDATA[a]]]>" + "<" + "a".repeat(20) + ">"

        assertEquals(
            XmlStreamErrorCondition.RESOURCE_CONSTRAINT,
            rejection { drain(bounded(xml, big)) }
        )
    }

    @Test
    fun cdataTerminatorNeedsTwoBrackets() {
        val big = big
        // "]>" does not close a section, so the long run stays CDATA content.
        val xml = "<![CDATA[a]>" + "<" + "a".repeat(20) + ">]]>"

        assertEquals(xml.length, drain(bounded(xml, big)))
    }

    @Test
    fun commentsAndProcessingInstructionsAreNotCountedAsTags() {
        val big = big
        val comment = "<!-- " + "x".repeat(100) + " -->"
        val pi = "<?pi " + "x".repeat(100) + "?>"

        assertEquals(comment.length, drain(bounded(comment, big)))
        assertEquals(pi.length, drain(bounded(pi, big)))
    }

    // --- XML Char legality ---------------------------------------------------------------

    @Test
    fun xmlCharCheckerMatchesTheXmlOneZeroCharProduction() {
        fun legal(c: Char) = XmlCharChecker().accept(c)

        for (c in listOf('\t', '\n', '\r', ' ', 'a', '\u00E9', '\uD7FF', '\uE000', '\uFFFD')) {
            assertTrue("U+%04X".format(c.code), legal(c))
        }

        val illegal = (0x0..0x8) + 0xB + 0xC + (0xE..0x1F) + 0xFFFE + 0xFFFF
        for (code in illegal) {
            assertFalse("U+%04X".format(code), legal(code.toChar()))
        }

        // A lone low surrogate has no preceding high surrogate.
        assertFalse(legal('\uDC00'))
    }

    @Test
    fun surrogatePairsAreAcceptedWhenSplitAcrossReads() {
        val xml = "<a>\uD83D\uDE00</a>"
        assertEquals(xml.length, drain(bounded(xml)))
    }

    @Test
    fun unpairedSurrogatesAreRejected() {
        for (xml in listOf("<a>\uD83D</a>", "<a>\uDE00</a>", "<a>\uD83D\uD83D</a>")) {
            assertEquals(
                XmlStreamErrorCondition.NOT_WELL_FORMED,
                rejection { drain(bounded(xml)) }
            )
        }
    }

    @Test
    fun restrictedControlCharactersAreRejected() {
        for (c in listOf('\u0000', '\u0001', '\u0008', '\u000B', '\u001F', '\uFFFE', '\uFFFF')) {
            assertEquals(
                "U+%04X".format(c.code),
                XmlStreamErrorCondition.NOT_WELL_FORMED,
                rejection { drain(bounded("<a>$c</a>")) }
            )
        }
    }

    @Test
    fun legalTextHelperChecksWholeStringsAndDanglingSurrogates() {
        assertTrue(isLegalXmlText("plain \t\r\n \uD83D\uDE00"))
        assertFalse(isLegalXmlText("a\u0000b"))
        assertFalse(isLegalXmlText("trailing \uD83D"))
    }

    // --- XML declaration -----------------------------------------------------------------

    private fun declarationOutcome(declaration: String): XmlStreamErrorCondition? =
        try {
            drain(bounded("$declaration<s/>", big))
            null
        } catch (e: XmlProtocolException) {
            e.condition
        }

    @Test
    fun declarationWithVersionOneZeroAndUtf8IsAcceptedWhateverTheReadSize() {
        for (declaration in listOf(
            "<?xml version='1.0'?>",
            "<?xml version=\"1.0\" encoding=\"utf-8\" standalone=\"yes\"?>",
            "<?xml\tversion = '1.0'\r\n encoding='UTF-8' ?>"
        )) {
            // Trickle reads one char at a time, so every state change straddles a read.
            assertEquals(null, declarationOutcome(declaration))
        }
    }

    @Test
    fun otherVersionsAreNotWellFormedAndOtherEncodingsAreUnsupported() {
        for (declaration in listOf(
            "<?xml version='1.1'?>", "<?xml version='2.0'?>", "<?xml version=''?>",
            "<?xml encoding='UTF-8'?>", "<?xml version='1.0' junk?>",
            "<?xml version='1.0' standalone='maybe'?>"
        )) {
            assertEquals(declaration, XmlStreamErrorCondition.NOT_WELL_FORMED, declarationOutcome(declaration))
        }

        for (declaration in listOf(
            "<?xml version='1.0' encoding='UTF-16'?>",
            "<?xml version='1.0' encoding='ISO-8859-1'?>",
            "<?xml version='1.0' encoding=''?>",
            "<?xml version='1.0' encoding='UTF-8x'?>"
        )) {
            assertEquals(declaration, XmlStreamErrorCondition.UNSUPPORTED_ENCODING, declarationOutcome(declaration))
        }
    }

    @Test
    fun anOverlongDeclarationIsRejectedBeforeItIsBuffered() {
        val declaration = "<?xml version='1.0'" + " ".repeat(300) + "?>"
        assertEquals(XmlStreamErrorCondition.NOT_WELL_FORMED, declarationOutcome(declaration))
    }

    @Test
    fun onlyTheFirstCharactersCanBeADeclaration() {
        // Elsewhere the same text is a processing instruction; the parser rejects it, this layer
        // must not interpret it.
        assertEquals(null, declarationOutcome(""))
        val reader = bounded("<s><?xml version='1.1'?></s>", big)
        assertEquals(28, drain(reader))
        assertEquals(null, declarationOutcome("<?xml-stylesheet href='x'?>"))
    }
}
