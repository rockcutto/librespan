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
    private var lastEvent = XmlPullParser.START_DOCUMENT

    // A protocol error is fatal for the stream. The parser has already advanced past the
    // offending construct, so without this latch a retry would hand out the rest of an
    // invalid stanza.
    private var failure: XmlStreamErrorCondition? = null

    init {
        parser.setFeature(
            XmlPullParser.FEATURE_PROCESS_NAMESPACES, true
        )

        try {
            parser.setFeature(
                XmlPullParser.FEATURE_PROCESS_DOCDECL, false
            )
        } catch (_: XmlPullParserException) {
            // kxml2 never processes DOCTYPE and rejects the switch; the check below decides.
        }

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
        lastEvent = XmlPullParser.START_DOCUMENT
        failure = null
        budget.reset()
    }

    private fun reject(
        condition: XmlStreamErrorCondition
    ): Nothing {
        throw XmlProtocolException(condition)
    }

    /**
     * Every decoded string handed to callers must hold XML 1.0 characters. The raw input check
     * cannot see values the parser produces by resolving character references.
     */
    private fun requireLegalText(text: String?) {
        if (text != null && !isLegalXmlText(text)) {
            reject(XmlStreamErrorCondition.NOT_WELL_FORMED)
        }
    }

    /**
     * True when the next token sits between stanzas: markup of a stanza start tag or whitespace.
     * The parser decrements its depth lazily, so it still reports the closed element's depth
     * right after an end tag.
     */
    private fun atStreamLevel(): Boolean =
        parser.depth <= 1 ||
            (lastEvent == XmlPullParser.END_TAG && parser.depth <= 2)

    /** Local names and prefixes must be NCNames (no colon, valid name characters). */
    private fun requireNcName(name: String?) {
        if (name != null && !XmlNames.isNcName(name)) {
            reject(XmlStreamErrorCondition.NOT_WELL_FORMED)
        }
    }

    private fun nextChecked(): Int {
        // Between stanzas only tags and keepalive whitespace are legitimate, so never let the
        // parser buffer a text-sized token there. The token spans the '<' as well as the
        // maxMarkupChars of a tag, or a whitespace run of maxMarkupChars and the '<' ending it;
        // without that one char a tag exactly at the ceiling is rejected whenever the parser
        // happens to read it from a fresh budget, depending on how the input was fragmented.
        boundedInput.beginToken(
            if (atStreamLevel()) {
                limits.maxMarkupChars + 1
            } else {
                limits.maxTokenInputChars
            }
        )

        val event = try {
            parser.nextToken()
        } catch (_: RuntimeException) {
            // Untrusted input must end as a typed protocol error, never as a reader-thread crash.
            reject(XmlStreamErrorCondition.NOT_WELL_FORMED)
        }

        when (event) {
            XmlPullParser.COMMENT -> throw XmlProtocolException(
                XmlStreamErrorCondition.RESTRICTED_XML, XmlRule.COMMENT)
            XmlPullParser.PROCESSING_INSTRUCTION -> throw XmlProtocolException(
                XmlStreamErrorCondition.RESTRICTED_XML, XmlRule.PROCESSING_INSTRUCTION)
            XmlPullParser.DOCDECL -> throw XmlProtocolException(
                XmlStreamErrorCondition.RESTRICTED_XML, XmlRule.DOCUMENT_DECLARATION)
        }

        lastEvent = event

        if (event == XmlPullParser.START_TAG) {
            budget.startElement(parser.depth)
        }

        budget.token()

        if (event == XmlPullParser.END_TAG &&
            parser.depth <= 2
        ) {
            // The stanza (or the stream) is complete and already charged; the next token,
            // for example the closing stream tag, belongs to a fresh budget.
            budget.reset()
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
                throw XmlProtocolException(XmlStreamErrorCondition.RESTRICTED_XML, XmlRule.ENTITY)
            }

            val text = parser.text
                ?: reject(XmlStreamErrorCondition.NOT_WELL_FORMED)

            requireLegalText(text)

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
            val declaredPrefix = parser.getNamespacePrefix(i)
            val declaredUri = parser.getNamespaceUri(i)

            budget.addChars(declaredPrefix?.length ?: 0)
            budget.addChars(declaredUri?.length ?: 0)

            // A declaration value may carry a decoded character reference such as &#1;.
            requireLegalText(declaredPrefix)
            requireLegalText(declaredUri)

            if (!declaredPrefix.isNullOrEmpty()) requireNcName(declaredPrefix)

            // Namespaces in XML 1.0, section 3: reserved prefixes and namespace names.
            if (declaredPrefix == "xmlns" ||
                declaredUri == XMLNS_NAMESPACE ||
                (declaredPrefix == "xml") != (declaredUri == XML_NAMESPACE)
            ) {
                reject(XmlStreamErrorCondition.NOT_WELL_FORMED)
            }
        }

        val elementName = parser.name
        val elementPrefix = parser.prefix
        val elementNamespace = parser.namespace

        // The platform parser accepts "a:b:c" (local name "b:c"), "a:" and "a:3x"; all violate
        // Namespaces in XML and would be ambiguous as prefixed names.
        requireNcName(elementName)
        requireNcName(elementPrefix)

        // Implicit bindings are not covered by the declaration checks above. Namespaces in
        // XML reserves xmlns for namespace declarations; it must never name an element.
        if (elementPrefix == "xmlns" || elementNamespace == XMLNS_NAMESPACE) {
            reject(XmlStreamErrorCondition.NOT_WELL_FORMED)
        }

        budget.addChars(elementName.length)
        budget.addChars(elementPrefix?.length ?: 0)

        val tag = Tag.start(elementName)
        val seen = if (parser.attributeCount > 1) {
            HashSet<String>(parser.attributeCount * 2)
        } else {
            null
        }

        for (i in 0 until parser.attributeCount) {
            val prefix = parser.getAttributePrefix(i)
            val localName = parser.getAttributeName(i)
            val value = parser.getAttributeValue(i)

            requireNcName(localName)
            if (!prefix.isNullOrEmpty()) requireNcName(prefix)
            budget.addChars(localName.length)
            budget.addChars(prefix?.length ?: 0)
            budget.addChars(value.length)

            // The platform parser keeps the last duplicate; XML Namespaces forbids duplicates.
            if (seen != null && !seen.add(
                    "${parser.getAttributeNamespace(i).orEmpty()}\u0000$localName"
                )
            ) {
                reject(XmlStreamErrorCondition.NOT_WELL_FORMED)
            }

            requireLegalText(value)

            val name = if (prefix.isNullOrEmpty()) {
                localName
            } else {
                "$prefix:$localName"
            }

            tag.setAttribute(name, value)
        }

        // The URI string is shared with its declaration, which was charged above.
        elementNamespace?.let {
            requireLegalText(it)
            tag.setAttribute("xmlns", it)
        }

        if (depth == 1) {
            boundedInput.resetFrame()
        }

        return tag
    }

    @Throws(IOException::class)
    fun readTag(): Tag? {
        failure?.let { reject(it) }

        try {
            return readTagUnlatched()
        } catch (e: XmlProtocolException) {
            failure = e.condition
            throw e
        }
    }

    private fun readTagUnlatched(): Tag? {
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

private const val XML_NAMESPACE = "http://www.w3.org/XML/1998/namespace"
private const val XMLNS_NAMESPACE = "http://www.w3.org/2000/xmlns/"
