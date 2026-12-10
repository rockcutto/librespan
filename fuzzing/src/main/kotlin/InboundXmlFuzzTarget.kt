package eu.siacs.conversations.xmpp.xml.security.fuzz

import eu.siacs.conversations.xmpp.xml.security.StrictXmlTokenReader
import eu.siacs.conversations.xmpp.xml.security.XmlProtocolException
import eu.siacs.conversations.xmpp.xml.security.XmppXmlLimits
import eu.siacs.conversations.xmpp.xml.security.isLegalXmlText
import org.kxml2.io.KXmlParser
import java.io.InputStreamReader
import java.nio.charset.CodingErrorAction

/**
 * Drives the production [StrictXmlTokenReader] with the standalone kxml2 parser, because the
 * Android platform parser is unavailable on a plain JVM. Any exception other than
 * [XmlProtocolException], and any broken token invariant, is a finding.
 */
internal fun driveStrictReader(data: ByteArray, limits: XmppXmlLimits) {
    val reader = StrictXmlTokenReader(KXmlParser(), limits)

    val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)

    val input = InputStreamReader(data.inputStream(), decoder)

    try {
        input.use {
            reader.setInput(it)

            val stack = ArrayDeque<String>()

            while (true) {
                val tag = reader.readTag() ?: break
                val name = tag.name

                if (tag.isNo()) {
                    check(stack.isNotEmpty()) {
                        "Text outside XML stream"
                    }
                    check(isLegalXmlText(name)) {
                        "Illegal XML character in text"
                    }
                } else if (tag.isStart(name)) {
                    stack.addLast(name)

                    // The stream element plus maxDepth nested levels.
                    check(stack.size <= limits.maxDepth + 1) {
                        "XML depth invariant violated"
                    }

                    // Namespace declarations are budgeted too; xmlns is one synthetic entry.
                    check(
                        tag.attributes.size <=
                            limits.maxAttributesPerElement + 1
                    ) {
                        "XML attribute invariant violated"
                    }

                    for (value in tag.attributes.values) {
                        check(isLegalXmlText(value)) {
                            "Illegal XML character in attribute"
                        }
                    }
                } else if (tag.isEnd(name)) {
                    check(stack.removeLastOrNull() == name) {
                        "XML nesting invariant violated"
                    }
                } else {
                    error("Unexpected XML tag")
                }
            }
        }
    } catch (_: XmlProtocolException) {
        // Expected rejection of invalid or oversized XML.
    }
}

/** Production limits: explores parser and policy behaviour on realistic stanzas. */
object InboundXmlFuzzTarget {

    @JvmStatic
    fun fuzzerTestOneInput(data: ByteArray) {
        driveStrictReader(data, XmppXmlLimits())
    }
}

/** Tiny limits so that small fuzzer inputs reach every budget and ceiling. */
internal val tinyFuzzLimits = XmppXmlLimits(
    maxDepth = 4,
    maxElements = 16,
    maxAttributesPerElement = 4,
    maxAttributes = 24,
    maxTokens = 64,
    maxMarkupChars = 64,
    maxTokenInputChars = 128,
    maxLogicalChars = 256,
    maxFrameInputChars = 512
)

/**
 * Exercises the resource-constraint paths that production-sized limits make unreachable for
 * the small inputs a fuzzer generates.
 */
object InboundXmlTinyLimitsFuzzTarget {

    @JvmStatic
    fun fuzzerTestOneInput(data: ByteArray) {
        driveStrictReader(data, tinyFuzzLimits)
    }
}
