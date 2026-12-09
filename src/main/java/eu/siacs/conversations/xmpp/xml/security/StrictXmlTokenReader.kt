package eu.siacs.conversations.xmpp.xml.security

import eu.siacs.conversations.xml.Tag
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import java.io.IOException
import java.io.Reader
import java.nio.charset.CharacterCodingException

class StrictXmlTokenReader internal constructor(
    private val parser: XmlPullParser,
    private val limits: XmppXmlLimits
) {
    constructor(parser: XmlPullParser) :
        this(parser, XmppXmlLimits())

    private val budget = XmppXmlBudget(limits)
    private lateinit var boundedInput: BoundedXmlInputReader
    private var pending = -1

    init {
        parser.setFeature(
            XmlPullParser.FEATURE_PROCESS_NAMESPACES, true
        )
        parser.setFeature(
            XmlPullParser.FEATURE_PROCESS_DOCDECL, false
        )

        check(parser.getFeature(
            XmlPullParser.FEATURE_PROCESS_NAMESPACES
        ))
        check(!parser.getFeature(
            XmlPullParser.FEATURE_PROCESS_DOCDECL
        ))
    }

    @Throws(XmlPullParserException::class)
    fun setInput(reader: Reader) {
        reset()
        boundedInput = BoundedXmlInputReader(reader, limits)
        parser.setInput(boundedInput)
    }

    fun reset() {
        pending = -1
        budget.reset()
    }

    private fun reject(
        condition: XmlStreamErrorCondition
    ): Nothing {
        throw XmlProtocolException(condition)
    }

    private fun nextChecked(): Int {
        boundedInput.beginToken()
        val event = parser.nextToken()

        when (event) {
            XmlPullParser.COMMENT,
            XmlPullParser.PROCESSING_INSTRUCTION,
            XmlPullParser.DOCDECL ->
                reject(XmlStreamErrorCondition.RESTRICTED_XML)
        }

        if (event == XmlPullParser.START_TAG) {
            budget.startElement(parser.depth)
        }

        budget.token()

        if (event == XmlPullParser.END_TAG &&
            parser.depth <= 2
        ) {
            boundedInput.resetFrame()
        }

        return event
    }

    private fun nextEvent(): Int {
        if (pending != -1) {
            val event = pending
            pending = -1
            return event
        }

        return nextChecked()
    }

    private fun isText(event: Int): Boolean =
        when (event) {
            XmlPullParser.TEXT,
            XmlPullParser.CDSECT,
            XmlPullParser.ENTITY_REF,
            XmlPullParser.IGNORABLE_WHITESPACE -> true
            else -> false
        }

    private fun textFor(event: Int): String {
        if (event == XmlPullParser.ENTITY_REF) {
            val name = parser.name.orEmpty()

            val allowed = when (name) {
                "amp", "lt", "gt", "quot", "apos" -> true
                else -> name.startsWith("#")
            }

            if (!allowed) {
                reject(XmlStreamErrorCondition.RESTRICTED_XML)
            }

            val text = parser.text
                ?: reject(XmlStreamErrorCondition.NOT_WELL_FORMED)
            budget.addChars(text.length)
            return text
        }

        val text = parser.text.orEmpty()
        budget.addChars(text.length)
        return text
    }

    // Preserve next() text coalescing without a second XML tree.
    private fun readText(event: Int): String {
        val first = textFor(event)
        var joined: StringBuilder? = null

        while (true) {
            val next = nextChecked()

            if (!isText(next)) {
                pending = next
                return joined?.toString() ?: first
            }

            val part = textFor(next)

            if (part.isNotEmpty()) {
                val buffer = joined
                    ?: StringBuilder(first).also { joined = it }
                buffer.append(part)
            }
        }
    }


    private fun startTag(): Tag {
        val depth = parser.depth
        val nsStart = parser.getNamespaceCount(depth - 1)
        val nsEnd = parser.getNamespaceCount(depth)

        budget.attributes(
            parser.attributeCount,
            nsEnd - nsStart
        )

        for (i in nsStart until nsEnd) {
            budget.addChars(
                parser.getNamespacePrefix(i)?.length ?: 0
            )
            budget.addChars(
                parser.getNamespaceUri(i)?.length ?: 0
            )
        }

        val elementName = parser.name
        budget.addChars(elementName.length)
        budget.addChars(parser.prefix?.length ?: 0)

        val tag = Tag.start(elementName)

        for (i in 0 until parser.attributeCount) {
            val prefix = parser.getAttributePrefix(i)
            val localName = parser.getAttributeName(i)
            val value = parser.getAttributeValue(i)

            budget.addChars(localName.length)
            budget.addChars(prefix?.length ?: 0)
            budget.addChars(value.length)

            val name = if (prefix.isNullOrEmpty()) {
                localName
            } else {
                "$prefix:$localName"
            }

            tag.setAttribute(name, value)
        }

        parser.namespace?.let {
            budget.addChars(it.length)
            tag.setAttribute("xmlns", it)
        }

        if (depth == 1) {
            boundedInput.resetFrame()
        }

        return tag
    }

    @Throws(IOException::class)
    fun readTag(): Tag? {
        try {
            while (true) {
                when (val event = nextEvent()) {
                    XmlPullParser.END_DOCUMENT ->
                        return null

                    XmlPullParser.START_TAG ->
                        return startTag()

                    XmlPullParser.END_TAG ->
                        return Tag.end(parser.name)

                    XmlPullParser.START_DOCUMENT ->
                        continue

                    else -> {
                        if (!isText(event)) {
                            reject(
                                XmlStreamErrorCondition.NOT_WELL_FORMED
                            )
                        }

                        if (parser.depth <= 1) {
                            val text = textFor(event)

                            if (text.all {
                                it == ' ' || it == '\t' ||
                                it == '\r' || it == '\n'
                            }) {
                                budget.reset()
                                boundedInput.resetFrame()
                                continue
                            }

                            reject(
                                XmlStreamErrorCondition.NOT_WELL_FORMED
                            )
                        }

                        val text = readText(event)

                        if (text.isNotEmpty()) {
                            return Tag.no(text)
                        }
                    }
                }
            }
        } catch (e: CharacterCodingException) {
            reject(XmlStreamErrorCondition.UNSUPPORTED_ENCODING)
        } catch (e: XmlPullParserException) {
            when (val detail = e.detail ?: e.cause) {
                is XmlProtocolException -> throw detail
                is CharacterCodingException ->
                    reject(XmlStreamErrorCondition.UNSUPPORTED_ENCODING)
                is IOException -> throw detail
                else ->
                    reject(XmlStreamErrorCondition.NOT_WELL_FORMED)
            }
        }
    }
}
