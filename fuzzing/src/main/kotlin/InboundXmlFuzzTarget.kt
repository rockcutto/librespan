package eu.siacs.conversations.xmpp.xml.security.fuzz

import eu.siacs.conversations.xmpp.xml.security.StrictXmlTokenReader
import eu.siacs.conversations.xmpp.xml.security.XmlProtocolException
import org.kxml2.io.KXmlParser
import java.io.InputStreamReader
import java.nio.charset.CodingErrorAction

object InboundXmlFuzzTarget {

    @JvmStatic
    fun fuzzerTestOneInput(data: ByteArray) {

        val reader = StrictXmlTokenReader(KXmlParser())

        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)

        val input = InputStreamReader(
            data.inputStream(),
            decoder
        )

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
                    } else if (tag.isStart(name)) {
                        stack.addLast(name)

                        check(stack.size <= 65) {
                            "XML depth invariant violated"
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
            // Expected rejection of invalid XML.
        }
    }
}
