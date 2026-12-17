package eu.siacs.conversations.xmpp.xml.security

import java.io.Reader

/** Tracks XML 1.0 `Char` legality, including UTF-16 surrogate pairs split across calls. */
internal class XmlCharChecker {
    private var highSurrogate = false

    fun accept(c: Char): Boolean {
        val code = c.code
        if (highSurrogate) {
            highSurrogate = false
            return c.isLowSurrogate()
        }
        return when {
            code in 0x20..0xD7FF -> true
            code == 0x9 || code == 0xA || code == 0xD -> true
            c.isHighSurrogate() -> {
                highSurrogate = true
                true
            }
            code in 0xE000..0xFFFD -> true
            else -> false
        }
    }

    fun isComplete(): Boolean = !highSurrogate
}

internal fun isLegalXmlText(text: CharSequence): Boolean {
    val checker = XmlCharChecker()
    for (c in text) {
        if (!checker.accept(c)) return false
    }
    return checker.isComplete()
}

/**
 * Enforces input ceilings below the parser, before it can buffer or spend CPU on hostile input:
 * per-frame and per-token totals, a smaller ceiling for a single tag, and XML 1.0 `Char` legality.
 */
internal class BoundedXmlInputReader(
    private val upstream: Reader,
    private val limits: XmppXmlLimits
) : Reader() {

    private enum class Scan {
        TEXT, LT, TAG, SINGLE_QUOTED, DOUBLE_QUOTED, SKIP, BANG, CDATA_OPEN, CDATA
    }

    private var frameRemaining = limits.maxFrameInputChars
    private var tokenRemaining = limits.maxTokenInputChars

    private var scan = Scan.TEXT
    private var markupRemaining = limits.maxMarkupChars
    private var cdataMatched = 0
    private var cdataBrackets = 0
    private val chars = XmlCharChecker()

    // The XML declaration is only meaningful as the very first characters of a stream. The
    // parser never sees an encoding (it is handed decoded chars) and ignores the version, so a
    // declaration naming another encoding or XML version would otherwise be accepted silently.
    private var declarationPosition = 0
    private var declarationDone = false
    private var declaration: StringBuilder? = null

    fun beginToken(limit: Int = limits.maxTokenInputChars) {
        tokenRemaining = minOf(limit, limits.maxTokenInputChars)
    }

    fun resetFrame() {
        frameRemaining = limits.maxFrameInputChars
    }

    override fun read(
        cbuf: CharArray,
        off: Int,
        len: Int
    ): Int {
        if (off < 0 || len < 0 ||
            off > cbuf.size - len
        ) {
            throw IndexOutOfBoundsException()
        }

        if (len == 0) return 0

        val allowed = minOf(
            len,
            frameRemaining,
            tokenRemaining,
            8192
        )

        if (allowed <= 0) {
            throw XmlProtocolException(
                XmlStreamErrorCondition.RESOURCE_CONSTRAINT,
                if (frameRemaining <= 0) XmlRule.FRAME_INPUT else XmlRule.TOKEN_INPUT
            )
        }

        val read = upstream.read(cbuf, off, allowed)

        if (read > 0) {
            frameRemaining -= read
            tokenRemaining -= read
            inspect(cbuf, off, off + read)
        }

        return read
    }

    private fun inspect(cbuf: CharArray, start: Int, end: Int) {
        for (i in start until end) {
            val c = cbuf[i]

            if (!chars.accept(c)) {
                throw XmlProtocolException(
                    XmlStreamErrorCondition.NOT_WELL_FORMED
                )
            }

            if (!declarationDone) trackDeclaration(c)

            when (scan) {
                Scan.TEXT -> if (c == '<') {
                    scan = Scan.LT
                    markupRemaining = limits.maxMarkupChars
                }

                Scan.LT, Scan.TAG, Scan.SINGLE_QUOTED,
                Scan.DOUBLE_QUOTED -> markup(c)

                Scan.SKIP -> if (c == '>') scan = Scan.TEXT

                Scan.BANG -> if (c == '[') {
                    scan = Scan.CDATA_OPEN
                    cdataMatched = 0
                } else {
                    scan = if (c == '>') Scan.TEXT else Scan.SKIP
                }

                Scan.CDATA_OPEN -> {
                    if (c == CDATA_OPENER[cdataMatched]) {
                        if (++cdataMatched == CDATA_OPENER.length) {
                            scan = Scan.CDATA
                            cdataBrackets = 0
                        }
                    } else {
                        scan = if (c == '>') Scan.TEXT else Scan.SKIP
                    }
                }

                Scan.CDATA -> when {
                    c == ']' -> cdataBrackets++
                    c == '>' && cdataBrackets >= 2 -> {
                        scan = Scan.TEXT
                        cdataBrackets = 0
                    }
                    else -> cdataBrackets = 0
                }
            }
        }
    }

    private fun trackDeclaration(c: Char) {
        val index = declarationPosition++

        if (index < DECLARATION_OPENER.length) {
            // Not "<?xml": an ordinary document, or a processing instruction the parser rejects.
            if (c != DECLARATION_OPENER[index]) declarationDone = true
            return
        }

        val body = declaration

        if (body == null) {
            // "<?xml" must be followed by white space to be a declaration ("<?xml-x" is a PI).
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                declaration = StringBuilder().append(c)
            } else {
                declarationDone = true
            }
            return
        }

        body.append(c)

        if (body.length > MAX_DECLARATION_CHARS) {
            throw XmlProtocolException(XmlStreamErrorCondition.NOT_WELL_FORMED)
        }

        if (c == '>' && body.length >= 2 && body[body.length - 2] == '?') {
            declarationDone = true
            declaration = null
            validateDeclaration(body.substring(0, body.length - 2))
        }
    }

    /** XML 1.0 section 2.8, restricted to what an XMPP stream may declare. */
    private fun validateDeclaration(body: String) {
        val match = DECLARATION.matchEntire(body)
            ?: throw XmlProtocolException(XmlStreamErrorCondition.NOT_WELL_FORMED)

        val version = match.groupValues[1].ifEmpty { match.groupValues[2] }
        if (version != "1.0") {
            throw XmlProtocolException(XmlStreamErrorCondition.NOT_WELL_FORMED)
        }

        val encoding = match.groupValues[3].ifEmpty { match.groupValues[4] }
        val encodingDeclared = match.groups[3] != null || match.groups[4] != null
        if (encodingDeclared && !encoding.equals("UTF-8", ignoreCase = true)) {
            throw XmlProtocolException(XmlStreamErrorCondition.UNSUPPORTED_ENCODING)
        }
    }

    private fun markup(c: Char) {
        if (--markupRemaining < 0) {
            throw XmlProtocolException(
                XmlStreamErrorCondition.RESOURCE_CONSTRAINT, XmlRule.MARKUP_CHARS
            )
        }

        when (scan) {
            Scan.LT -> scan = when (c) {
                '!' -> Scan.BANG
                '?' -> Scan.SKIP
                '>' -> Scan.TEXT
                else -> Scan.TAG
            }

            Scan.TAG -> when (c) {
                '\'' -> scan = Scan.SINGLE_QUOTED
                '"' -> scan = Scan.DOUBLE_QUOTED
                '>' -> scan = Scan.TEXT
            }

            Scan.SINGLE_QUOTED -> if (c == '\'') scan = Scan.TAG
            Scan.DOUBLE_QUOTED -> if (c == '"') scan = Scan.TAG
            else -> Unit
        }
    }

    override fun ready(): Boolean =
        frameRemaining > 0 &&
        tokenRemaining > 0 &&
        upstream.ready()

    override fun close() = upstream.close()

    private companion object {
        const val CDATA_OPENER = "CDATA["
        const val DECLARATION_OPENER = "<?xml"
        const val MAX_DECLARATION_CHARS = 256

        // S 'version' Eq quoted [S 'encoding' Eq quoted] [S 'standalone' Eq yes|no] S?
        // with S limited to the four XML white space characters. The input is at most
        // MAX_DECLARATION_CHARS long and the pattern has no nested repetition.
        val DECLARATION = Regex(
            "[ \t\r\n]+version[ \t\r\n]*=[ \t\r\n]*(?:'([^']*)'|\"([^\"]*)\")" +
                "(?:[ \t\r\n]+encoding[ \t\r\n]*=[ \t\r\n]*(?:'([^']*)'|\"([^\"]*)\"))?" +
                "(?:[ \t\r\n]+standalone[ \t\r\n]*=[ \t\r\n]*(?:'(?:yes|no)'|\"(?:yes|no)\"))?" +
                "[ \t\r\n]*"
        )
    }
}
