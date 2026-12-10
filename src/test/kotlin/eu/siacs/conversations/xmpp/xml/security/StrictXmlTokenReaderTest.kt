package eu.siacs.conversations.xmpp.xml.security

import android.util.Xml
import eu.siacs.conversations.xml.Tag
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser
import java.io.IOException
import java.io.InputStreamReader
import java.io.Reader
import java.io.StringReader
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.nio.charset.CodingErrorAction

/** Runs the strict reader on the real Android platform parser, as production does. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class StrictXmlTokenReaderTest {

    private val header =
        "<stream:stream xmlns='jabber:client' " +
            "xmlns:stream='http://etherx.jabber.org/streams'>"
    private val footer = "</stream:stream>"

    private fun newReader(
        limits: XmppXmlLimits = XmppXmlLimits(),
        parser: XmlPullParser = Xml.newPullParser()
    ) = StrictXmlTokenReader(parser, limits)

    private fun render(tag: Tag): String = when {
        tag.isNo() -> "T:${tag.name}"
        tag.isStart(tag.name) -> "<${tag.name}>"
        else -> "</${tag.name}>"
    }

    private fun readAll(reader: StrictXmlTokenReader): List<Tag> {
        val tags = ArrayList<Tag>()
        while (true) tags.add(reader.readTag() ?: return tags)
    }

    private fun tags(
        xml: String,
        limits: XmppXmlLimits = XmppXmlLimits()
    ): List<Tag> {
        val reader = newReader(limits)
        reader.setInput(StringReader(xml))
        return readAll(reader)
    }

    private fun rendered(xml: String, limits: XmppXmlLimits = XmppXmlLimits()) =
        tags(xml, limits).map(::render)

    private fun rejection(
        limits: XmppXmlLimits = XmppXmlLimits(),
        xml: String
    ): XmlStreamErrorCondition {
        try {
            tags(xml, limits)
        } catch (e: XmlProtocolException) {
            return e.condition
        }
        fail("expected XmlProtocolException for: ${xml.take(120)}")
        throw AssertionError()
    }

    private fun assertRejected(
        expected: XmlStreamErrorCondition,
        xml: String,
        limits: XmppXmlLimits = XmppXmlLimits()
    ) = assertEquals(expected, rejection(limits, xml))

    // --- accepted input ------------------------------------------------------------------

    @Test
    fun readsStreamAndStanzaTokens() {
        assertEquals(
            listOf(
                "<stream>", "<message>", "<body>", "T:Hello", "</body>",
                "</message>", "</stream>"
            ),
            rendered("$header<message><body>Hello</body></message>$footer")
        )
    }

    @Test
    fun acceptsXmlDeclarationBeforeTheStreamHeader() {
        // RFC 6120 section 11.5 permits it, and servers send it on every stream restart.
        assertEquals(
            listOf("<stream>", "</stream>"),
            rendered("<?xml version='1.0'?>$header$footer")
        )
    }

    @Test
    fun coalescesPredefinedEntitiesNumericReferencesAndCdataIntoOneTextTag() {
        val tags = tags(
            "$header<body>a &amp; b &lt;&#65;&#x42; <![CDATA[<c>]]> d</body>$footer"
        )

        assertEquals(
            listOf("<stream>", "<body>", "T:a & b <AB <c> d", "</body>", "</stream>"),
            tags.map(::render)
        )
    }

    @Test
    fun supplementaryPlaneCharacterReferenceIsAccepted() {
        val tags = tags("$header<body>&#x1F600;</body>$footer")
        assertEquals("T:\uD83D\uDE00", render(tags[2]))
    }

    @Test
    fun keepsNamespaceAndPrefixedAttributes() {
        val tags = tags(
            "$header<message xml:lang='en' to='a@b' xmlns:x='urn:x' x:k='v'/>$footer"
        )
        val message = tags[1]

        assertEquals("en", message.getAttribute("xml:lang"))
        assertEquals("a@b", message.getAttribute("to"))
        assertEquals("v", message.getAttribute("x:k"))
        assertEquals("jabber:client", message.getAttribute("xmlns"))
        assertTrue(tags[0].isStart("stream", "http://etherx.jabber.org/streams"))
    }

    @Test
    fun whitespaceBetweenStanzasIsConsumedSilently() {
        assertEquals(
            listOf("<stream>", "<a>", "</a>", "<b>", "</b>", "</stream>"),
            rendered("$header \n\t<a/>  \r\n <b/> $footer")
        )
    }

    @Test
    fun whitespaceInsideStanzasIsPreserved() {
        val tags = rendered("$header<a> <b/> </a>$footer")
        assertEquals(
            listOf("<stream>", "<a>", "T: ", "<b>", "</b>", "T: ", "</a>", "</stream>"),
            tags
        )
    }

    @Test
    fun differentNamespacesMayShareALocalAttributeName() {
        val xml = "$header<a xmlns:p='urn:p' xmlns:q='urn:q' p:x='1' q:x='2' x='3'/>$footer"
        val a = tags(xml)[1]

        assertEquals("1", a.getAttribute("p:x"))
        assertEquals("2", a.getAttribute("q:x"))
        assertEquals("3", a.getAttribute("x"))
    }

    // --- rejected syntax -----------------------------------------------------------------

    @Test
    fun commentsProcessingInstructionsAndDoctypeAreRestricted() {
        assertRejected(
            XmlStreamErrorCondition.RESTRICTED_XML,
            "$header<message><!-- c --></message>$footer"
        )
        assertRejected(
            XmlStreamErrorCondition.RESTRICTED_XML,
            "$header<message><?pi data?></message>$footer"
        )
        assertRejected(
            XmlStreamErrorCondition.RESTRICTED_XML,
            "<!DOCTYPE stream>$header$footer"
        )
    }

    @Test
    fun entityReferencesOtherThanPredefinedAreRestricted() {
        assertRejected(
            XmlStreamErrorCondition.RESTRICTED_XML,
            "$header<body>&custom;</body>$footer"
        )
    }

    @Test
    fun nonWhitespaceTextAtStreamLevelIsNotWellFormed() {
        assertRejected(XmlStreamErrorCondition.NOT_WELL_FORMED, "$header junk $footer")
        assertRejected(XmlStreamErrorCondition.NOT_WELL_FORMED, "text$header$footer")
        assertRejected(XmlStreamErrorCondition.NOT_WELL_FORMED, "$header &amp; $footer")
    }

    @Test
    fun malformedStructureIsNotWellFormed() {
        val cases = listOf(
            "$header<a></b>$footer",
            "$header<a:b/>$footer",
            "$header<a",
            "$header<a b=1/>$footer",
            "$header<a>",
            "$header<a>&#99999999999;</a>$footer",
            "$header<a>&#xZZ;</a>$footer"
        )

        for (xml in cases) {
            assertRejected(XmlStreamErrorCondition.NOT_WELL_FORMED, xml)
        }
    }

    @Test
    fun duplicateAttributesAreNotWellFormed() {
        assertRejected(
            XmlStreamErrorCondition.NOT_WELL_FORMED,
            "$header<message to='a@x' to='b@x'/>$footer"
        )
        assertRejected(
            XmlStreamErrorCondition.NOT_WELL_FORMED,
            "$header<a xmlns:p='urn:p' xmlns:q='urn:p' p:x='1' q:x='2'/>$footer"
        )
    }

    @Test
    fun restrictedCharactersAreNotWellFormed() {
        val cases = listOf(
            "$header<a>\u0000</a>$footer",
            "$header<a>\u0001</a>$footer",
            "$header<a b='\u0008'/>$footer",
            "$header<a>\uFFFE</a>$footer",
            "$header<a>&#0;</a>$footer",
            "$header<a>&#1;</a>$footer",
            "$header<a>&#xD800;</a>$footer",
            "$header<a>&#xFFFE;</a>$footer",
            "$header<a b='&#0;'/>$footer",
            "$header<a b='&#x1F;'/>$footer"
        )

        for (xml in cases) {
            assertRejected(XmlStreamErrorCondition.NOT_WELL_FORMED, xml)
        }
    }

    /** Jazzer finding 001 (49526e5a91bb6c03): a decoded &#1; inside a namespace declaration. */
    @Test
    fun characterReferencesInNamespaceDeclarationsAreValidated() {
        val cases = listOf(
            // The element's own namespace surfaces as the xmlns attribute of the tag.
            "<s xmlns='a&#1;b'/>",
            "<p:s xmlns:p='a&#1;b'/>",
            "<s xmlns:p='a&#xD800;b' xmlns='ok'/>",
            "$header<a xmlns='a&#0;b'/>$footer",
            // Declarations that no tag exposes are held to the same rule.
            "$header<a xmlns:p='a&#1;b'/>$footer",
            "$header<a><b xmlns:q='&#8;'/></a>$footer"
        )

        for (xml in cases) {
            assertRejected(XmlStreamErrorCondition.NOT_WELL_FORMED, xml)
        }
    }

    @Test
    fun legalCharacterReferencesInNamespaceDeclarationsAreAccepted() {
        val tags = tags("<s xmlns='urn:a&#x1F600;&#9;&amp;b'/>")
        assertEquals("urn:a\uD83D\uDE00\t&b", tags[0].getAttribute("xmlns"))
    }

    @Test
    fun noReturnedStringEverHoldsAnIllegalXmlCharacter() {
        // The invariant the fuzz target asserts for every start tag and text tag.
        val inputs = listOf(
            "<s xmlns='a&#1;b'/>",
            "$header<a b='&#2;' xmlns:p='&#3;'>&#4;</a>$footer",
            "$header<a xmlns='&#x10FFFF;'>&#xFFFD;</a>$footer"
        )

        for (xml in inputs) {
            try {
                for (tag in tags(xml)) {
                    assertTrue(isLegalXmlText(tag.name))
                    tag.attributes.values.forEach { assertTrue(isLegalXmlText(it)) }
                }
            } catch (_: XmlProtocolException) {
                // Rejection is the other acceptable outcome.
            }
        }
    }

    // --- fatal errors stay fatal ---------------------------------------------------------

    @Test
    fun aRejectionIsLatchedAndNeverFollowedByMoreTags() {
        // The parser has already advanced past the offending construct; without the latch a
        // retry returned the rest of the invalid stanza (and, for a duplicate attribute, the
        // rejected element itself).
        val cases = mapOf(
            "$header<message><!-- c --><body>x</body></message>$footer" to
                XmlStreamErrorCondition.RESTRICTED_XML,
            "$header<message><body>&foo;</body></message>$footer" to
                XmlStreamErrorCondition.RESTRICTED_XML,
            "$header<a></b><c/>$footer" to XmlStreamErrorCondition.NOT_WELL_FORMED,
            "$header<a x='1' x='2'/><c/>$footer" to XmlStreamErrorCondition.NOT_WELL_FORMED,
            "$header<a>\u0001</a><c/>$footer" to XmlStreamErrorCondition.NOT_WELL_FORMED
        )

        for ((xml, condition) in cases) {
            val reader = newReader()
            reader.setInput(StringReader(xml))

            try {
                while (reader.readTag() != null) Unit
                fail("expected rejection of $xml")
            } catch (e: XmlProtocolException) {
                assertEquals(condition, e.condition)
            }

            repeat(5) {
                try {
                    val tag = reader.readTag()
                    fail("reader resumed after ${condition.wireName}: ${tag?.name}")
                } catch (e: XmlProtocolException) {
                    assertEquals(condition, e.condition)
                }
            }
        }
    }

    @Test
    fun setInputClearsALatchedRejection() {
        val reader = newReader()
        reader.setInput(StringReader("$header<a><!-- c --></a>$footer"))

        try {
            while (reader.readTag() != null) Unit
            fail("expected rejection")
        } catch (_: XmlProtocolException) {
        }

        reader.setInput(StringReader("$header<a/>$footer"))
        assertEquals(4, readAll(reader).size)
    }

    // --- XML names -----------------------------------------------------------------------

    @Test
    fun namesMustBeNcNamesAndReservedPrefixesStayReserved() {
        val cases = listOf(
            "$header<a:b:c xmlns:a='x'/>$footer",
            "$header<a:3x xmlns:a='x'/>$footer",
            "$header<m xmlns:a='x' a:b:c='1'/>$footer",
            "$header<m xmlns:a='x' a:='1'/>$footer",
            "$header<m xmlns:a='x' a:3x='1'/>$footer",
            "$header<m x\u00D7y='1'/>$footer",
            "$header<m -a='1'/>$footer",
            "$header<m xmlns:xmlns='urn:x'/>$footer",
            "$header<m xmlns:xml='urn:bad'/>$footer",
            "$header<m xmlns:p='http://www.w3.org/XML/1998/namespace'/>$footer",
            "$header<m xmlns='http://www.w3.org/XML/1998/namespace'/>$footer",
            "$header<m xmlns:p='http://www.w3.org/2000/xmlns/'/>$footer"
        )

        for (xml in cases) {
            assertRejected(XmlStreamErrorCondition.NOT_WELL_FORMED, xml)
        }

        val tags = tags(
            "$header<m xmlns:xml='http://www.w3.org/XML/1998/namespace' xml:lang='en' " +
                "\u00E9t\u00E9.x-1='ok'/>$footer"
        )
        assertEquals("en", tags[1].getAttribute("xml:lang"))
        assertEquals("ok", tags[1].getAttribute("\u00E9t\u00E9.x-1"))
    }

    // --- XML declaration -----------------------------------------------------------------

    @Test
    fun xmlOnePointOneIsRefusedSoTheOnePointZeroRulesAreTheOnlyOnes() {
        // The platform parser ignores the declared version and would parse the stream with 1.0
        // rules while the peer believes 1.1 (which also normalizes NEL and LINE SEPARATOR).
        assertRejected(
            XmlStreamErrorCondition.NOT_WELL_FORMED,
            "<?xml version='1.1'?>$header<a/>$footer"
        )
        assertRejected(
            XmlStreamErrorCondition.NOT_WELL_FORMED,
            "<?xml version='1.1'?>$header<a>&#1;</a>$footer"
        )

        // Without a declaration the 1.0 rules apply and NEL / LINE SEPARATOR are not rewritten.
        val tags = tags("$header<a>x\u0085y\u2028z</a>$footer")
        assertEquals("x\u0085y\u2028z", tags[2].name)
    }

    @Test
    fun aDeclaredEncodingOtherThanUtf8IsUnsupported() {
        for (encoding in listOf("UTF-16", "UTF-16LE", "ISO-8859-1", "US-ASCII", "UTF8", "")) {
            assertRejected(
                XmlStreamErrorCondition.UNSUPPORTED_ENCODING,
                "<?xml version='1.0' encoding='$encoding'?>$header<a/>$footer"
            )
        }

        for (encoding in listOf("UTF-8", "utf-8", "Utf-8")) {
            assertEquals(
                4,
                tags("<?xml version='1.0' encoding='$encoding'?>$header<a/>$footer").size
            )
        }
    }

    @Test
    fun theDeclarationIsCheckedForEveryRestartedStream() {
        val reader = newReader()
        reader.setInput(StringReader("<?xml version='1.0'?>$header<a/>$footer"))
        assertEquals(4, readAll(reader).size)

        reader.setInput(StringReader("<?xml version='1.0' encoding='UTF-16'?>$header<a/>$footer"))
        try {
            readAll(reader)
            fail("expected unsupported-encoding on the restarted stream")
        } catch (e: XmlProtocolException) {
            assertEquals(XmlStreamErrorCondition.UNSUPPORTED_ENCODING, e.condition)
        }
    }

    // --- surrogate and control character references ---------------------------------------

    @Test
    fun referencesToSurrogatesAndControlCharactersAreNotWellFormedEverywhere() {
        val references = listOf(
            "&#xD800;", "&#xDBFF;", "&#xDC00;", "&#xDFFF;", "&#xdfff;", "&#55296;", "&#57343;",
            "&#xFFFE;", "&#xFFFF;", "&#0;", "&#8;", "&#xB;", "&#x1F;"
        )

        for (reference in references) {
            assertRejected(XmlStreamErrorCondition.NOT_WELL_FORMED, "$header<a>$reference</a>$footer")
            assertRejected(XmlStreamErrorCondition.NOT_WELL_FORMED, "$header<a k='$reference'/>$footer")
            assertRejected(XmlStreamErrorCondition.NOT_WELL_FORMED, "<s xmlns='u$reference'/>")
        }

        // A pair of surrogate references is two illegal characters, not one legal one.
        assertRejected(XmlStreamErrorCondition.NOT_WELL_FORMED, "$header<a>&#xD83D;&#xDE00;</a>$footer")

        for (reference in listOf("&#xD7FF;", "&#xE000;", "&#xFFFD;", "&#9;", "&#10;", "&#13;")) {
            assertEquals(5, tags("$header<a>$reference</a>$footer").size)
        }
    }

    // --- long names ----------------------------------------------------------------------

    @Test
    fun aLongNameIsOnlyLimitedByTheTagCeilingAndTheDecodedBudget() {
        val name = "a".repeat(500)
        val tags = tags("$header<$name x$name='1'><$name/></$name>$footer")
        assertEquals(name, tags[1].name)
        assertEquals("1", tags[1].getAttribute("x$name"))

        val limit = defaults.maxMarkupChars
        fun element(length: Int) = "$header<" + "n".repeat(length) + "/>$footer"

        // "<NAME/>": the name plus two chars after '<'.
        assertEquals(4, tags(element(limit - 3)).size)
        assertEquals(4, tags(element(limit - 2)).size)
        assertRejected(XmlStreamErrorCondition.RESOURCE_CONSTRAINT, element(limit - 1))
    }

    @Test
    fun tabsNewlinesAndCarriageReturnsAreLegal() {
        val tags = tags("$header<a b='x\ty'>\t\n\r</a>$footer")
        assertEquals(5, tags.size)
    }

    // --- transport errors ----------------------------------------------------------------

    private fun strictUtf8(bytes: ByteArray): Reader = InputStreamReader(
        bytes.inputStream(),
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
    )

    @Test
    fun malformedUtf8IsAnUnsupportedEncodingError() {
        val prefix = "$header<body>".toByteArray()
        val bad = listOf(
            byteArrayOf(0xFF.toByte()),
            byteArrayOf(0xC0.toByte(), 0x80.toByte()),
            byteArrayOf(0xED.toByte(), 0xA0.toByte(), 0x80.toByte()),
            byteArrayOf(0xE2.toByte(), 0x82.toByte())
        )

        for (sequence in bad) {
            val reader = newReader()
            reader.setInput(strictUtf8(prefix + sequence + "</body>$footer".toByteArray()))

            try {
                readAll(reader)
                fail("expected rejection of ${sequence.joinToString()}")
            } catch (e: XmlProtocolException) {
                assertEquals(
                    XmlStreamErrorCondition.UNSUPPORTED_ENCODING,
                    e.condition
                )
            }
        }
    }

    @Test
    fun transportIoExceptionsAreNotMistakenForProtocolErrors() {
        val failing = object : Reader() {
            private var first = true

            override fun read(cbuf: CharArray, off: Int, len: Int): Int {
                if (first) {
                    first = false
                    val text = header
                    text.toCharArray(cbuf, off, 0, text.length)
                    return text.length
                }
                throw IOException("socket reset")
            }

            override fun close() = Unit
        }

        val reader = newReader()
        reader.setInput(failing)
        assertNotNull(reader.readTag())

        try {
            reader.readTag()
            fail("expected IOException")
        } catch (e: XmlProtocolException) {
            fail("transport failure reported as ${e.condition}")
        } catch (e: IOException) {
            assertEquals("socket reset", e.message)
        }
    }

    @Test
    fun platformParserRuntimeExceptionsBecomeTypedRejections() {
        val real = Xml.newPullParser()
        val faulty = Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(XmlPullParser::class.java)
        ) { _, method, args ->
            if (method.name == "nextToken") {
                throw StringIndexOutOfBoundsException("parser defect")
            }
            try {
                method.invoke(real, *(args ?: emptyArray()))
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        } as XmlPullParser

        val reader = newReader(parser = faulty)
        reader.setInput(StringReader(header))

        try {
            reader.readTag()
            fail("expected XmlProtocolException")
        } catch (e: XmlProtocolException) {
            assertEquals(XmlStreamErrorCondition.NOT_WELL_FORMED, e.condition)
            assertNull("parser detail must not leak", e.cause)
        }
    }

    @Test
    fun rejectionMessageNeverCarriesInputContent() {
        try {
            tags("$header<secret-element-name a='secret-value'>junk</wrong>")
            fail("expected XmlProtocolException")
        } catch (e: XmlProtocolException) {
            assertEquals("XMPP XML rejected: not-well-formed", e.message)
        }
    }

    // --- resource budgets ----------------------------------------------------------------

    private val defaults = XmppXmlLimits()

    @Test
    fun nestingDepthBoundary() {
        fun nested(levels: Int) =
            header + "<a>".repeat(levels) + "</a>".repeat(levels) + footer

        val max = defaults.maxDepth
        assertEquals((max - 1) * 2 + 2, rendered(nested(max - 1)).size)
        assertEquals(max * 2 + 2, rendered(nested(max)).size)
        assertRejected(XmlStreamErrorCondition.RESOURCE_CONSTRAINT, nested(max + 1))
    }

    @Test
    fun attributeCountBoundary() {
        fun element(count: Int) = "$header<a " +
            (0 until count).joinToString(" ") { "k$it='v'" } + "/>$footer"

        val max = defaults.maxAttributesPerElement
        assertEquals(max - 1, tags(element(max - 1))[1].attributes.size - 1)
        assertEquals(max, tags(element(max))[1].attributes.size - 1)
        assertRejected(XmlStreamErrorCondition.RESOURCE_CONSTRAINT, element(max + 1))
    }

    @Test
    fun namespaceDeclarationsCountTowardsTheAttributeBudget() {
        val max = defaults.maxAttributesPerElement

        fun element(namespaces: Int) = "$header<a " +
            (0 until max - 28).joinToString(" ") { "k$it='v'" } + " " +
            (0 until namespaces).joinToString(" ") { "xmlns:p$it='urn:$it'" } +
            "/>$footer"

        assertEquals(max - 28 + 1, tags(element(27))[1].attributes.size)
        assertEquals(max - 28 + 1, tags(element(28))[1].attributes.size)
        assertRejected(XmlStreamErrorCondition.RESOURCE_CONSTRAINT, element(29))
    }

    private val tiny = XmppXmlLimits(
        maxElements = 5,
        maxAttributes = 6,
        maxAttributesPerElement = 4,
        maxTokens = 12,
        maxMarkupChars = 200,
        maxTokenInputChars = 300,
        maxLogicalChars = 400,
        maxFrameInputChars = 100_000
    )

    @Test
    fun elementBudgetIsPerStanzaNotPerStream() {
        val stanza = "<m><a/><a/><a/><a/></m>"

        assertEquals(
            2 + 10 * 10,
            rendered(header + stanza.repeat(10) + footer, tiny).size
        )
        assertRejected(
            XmlStreamErrorCondition.RESOURCE_CONSTRAINT,
            "$header<m><a/><a/><a/><a/><a/></m>$footer",
            tiny
        )
    }

    @Test
    fun tokenBudgetIsPerStanzaNotPerStream() {
        val limits = tiny.copy(maxElements = 100, maxTokens = 8)
        val stanza = "<m><a/><a/></m>"

        assertEquals(
            2 + 10 * 6,
            rendered(header + stanza.repeat(10) + footer, limits).size
        )
        assertRejected(
            XmlStreamErrorCondition.RESOURCE_CONSTRAINT,
            "$header<m><a/><a/><a/><a/><a/></m>$footer",
            limits
        )
    }

    private val logical = XmppXmlLimits(
        maxMarkupChars = 120,
        maxTokenInputChars = 200,
        maxLogicalChars = 200,
        maxFrameInputChars = 100_000
    )

    @Test
    fun logicalCharBudgetBoundsDecodedText() {
        rendered("$header<a>${"x".repeat(100)}</a>$footer", logical)

        // Many small tokens keep every token under its own ceiling; only the sum is too large.
        assertRejected(
            XmlStreamErrorCondition.RESOURCE_CONSTRAINT,
            "$header<a>${"<b>${"x".repeat(50)}</b>".repeat(6)}</a>$footer",
            logical
        )
    }

    @Test
    fun entityExpansionIsChargedAtItsDecodedSize() {
        assertRejected(
            XmlStreamErrorCondition.RESOURCE_CONSTRAINT,
            "$header<a>${"&amp;".repeat(300)}</a>$footer",
            logical
        )
    }

    @Test
    fun namespaceUriIsChargedOnceAtItsDeclarationNotPerElement() {
        // 100 elements inheriting a 60 char namespace would cost 6000 if charged per element.
        val uri = "urn:" + "n".repeat(56)
        val xml = "<stream:stream xmlns='$uri' xmlns:stream='http://etherx.jabber.org/streams'>" +
            "<m>" + "<a/>".repeat(100) + "</m></stream:stream>"

        assertEquals(2 + 2 + 200, rendered(xml, logical.copy(maxMarkupChars = 200)).size)
    }

    @Test
    fun totalAttributeBudgetIsEnforcedAcrossASingleStanza() {
        val xml = "$header<m a='1' b='2' c='3'><x a='1' b='2' c='3'/></m>$footer"
        rendered(xml, tiny.copy(maxAttributes = 6))
        assertRejected(
            XmlStreamErrorCondition.RESOURCE_CONSTRAINT,
            xml,
            tiny.copy(maxAttributes = 5)
        )
    }

    @Test
    fun oversizedTextTokenIsRejectedBeforeItIsBuffered() {
        val limits = XmppXmlLimits(
            maxMarkupChars = 200,
            maxTokenInputChars = 1000,
            maxLogicalChars = 1000,
            maxFrameInputChars = 100_000
        )

        rendered("$header<a>${"x".repeat(900)}</a>$footer", limits)
        assertRejected(
            XmlStreamErrorCondition.RESOURCE_CONSTRAINT,
            "$header<a>${"x".repeat(2000)}</a>$footer",
            limits
        )
    }

    // The ceiling is approximate by at most one read-ahead chunk: chars the parser buffered
    // before a stanza boundary are credited back when the boundary resets the frame budget.
    private val framed = XmppXmlLimits(
        maxMarkupChars = 100,
        maxTokenInputChars = 300,
        maxLogicalChars = 400,
        maxFrameInputChars = 400
    )

    // The ceiling is approximate by at most one read-ahead chunk: chars the parser buffered
    // before a stanza boundary are credited back when the boundary resets the frame budget.
    @Test
    fun frameBudgetResetsAtStanzaBoundariesSoLongStreamsSurvive() {
        val stanza = "<message><body>${"x".repeat(200)}</body></message>"

        // 100 stanzas total 22 kB, far past the 400 char frame ceiling.
        assertEquals(
            2 + 100 * 5,
            rendered(header + stanza.repeat(100) + footer, framed).size
        )

        // Syntax-heavy input stays under every counting budget; only raw size is excessive.
        assertRejected(
            XmlStreamErrorCondition.RESOURCE_CONSTRAINT,
            "$header<message>${"<a/>".repeat(250)}</message>$footer",
            framed
        )
    }

    @Test
    fun whitespaceKeepalivesBetweenStanzasNeverExhaustTheFrameBudget() {
        val keepalive = " ".repeat(90) + "<a/>"

        assertEquals(
            2 + 50 * 2,
            rendered(header + keepalive.repeat(50) + footer, framed).size
        )
    }

    @Test
    fun streamLevelWhitespaceRunIsBoundedByTheMarkupCeiling() {
        // Between stanzas nothing but tags and short keepalives is legitimate.
        assertEquals(
            listOf("<stream>", "<a>", "</a>", "</stream>"),
            rendered(header + " ".repeat(100) + "<a/>" + " ".repeat(100) + footer, framed)
        )
        assertRejected(
            XmlStreamErrorCondition.RESOURCE_CONSTRAINT,
            header + " ".repeat(250) + "<a/>" + footer,
            framed
        )
        assertRejected(
            XmlStreamErrorCondition.RESOURCE_CONSTRAINT,
            "$header<a/>" + " ".repeat(250) + footer,
            framed
        )
    }

    @Test
    fun textInsideAStanzaMayExceedTheStreamLevelCeiling() {
        assertEquals(
            5,
            rendered("$header<a>${"x".repeat(250)}</a>$footer", framed).size
        )
    }

    @Test
    fun oversizedStartTagIsRejectedWithoutQuadraticParsing() {
        // 16k namespace declarations plus 16k prefixed attributes cost the platform parser
        // several hundred milliseconds and grow quadratically; the markup ceiling stops it.
        val count = 16_000
        val xml = header + "<a " +
            (0 until count).joinToString(" ") { "xmlns:p$it='u$it'" } + " " +
            (0 until count).joinToString(" ") { "p$it:x='1'" } + "/>" + footer

        assertTrue(xml.length > XmppXmlLimits().maxMarkupChars)
        assertRejected(XmlStreamErrorCondition.RESOURCE_CONSTRAINT, xml)
    }

    @Test
    fun largeLegitimateTextIsNotLimitedByTheMarkupCeiling() {
        val body = "A".repeat(XmppXmlLimits().maxMarkupChars * 4)
        val tags = tags("$header<message><body>$body</body></message>$footer")

        assertEquals(body.length, tags[3].name.length)
    }

    // --- lifecycle -----------------------------------------------------------------------

    @Test
    fun setInputStartsAFreshStreamWithFreshBudgets() {
        val limits = tiny.copy(maxElements = 100, maxTokens = 8)
        val reader = newReader(limits)

        reader.setInput(StringReader("$header<m><a/><a/></m>"))
        assertEquals(5, (0 until 5).count { reader.readTag() != null })

        // Abandon the first stream mid-way and restart, as after SASL success.
        reader.setInput(StringReader("$header<m><a/><a/></m>$footer"))
        assertEquals(8, readAll(reader).size)
    }

    @Test
    fun readTagReturnsNullAtEndOfInput() {
        val reader = newReader()
        reader.setInput(StringReader("$header$footer"))
        readAll(reader)
        assertNull(reader.readTag())
    }

    @Test
    fun streamMayRestartOnTheSameParser() {
        val reader = newReader()

        repeat(3) {
            reader.setInput(StringReader("$header<a/>$footer"))
            assertEquals(4, readAll(reader).size)
        }
    }
}
