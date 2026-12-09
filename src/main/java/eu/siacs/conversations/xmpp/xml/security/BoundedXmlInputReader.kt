package eu.siacs.conversations.xmpp.xml.security

import java.io.Reader

internal class BoundedXmlInputReader(
    private val upstream: Reader,
    private val limits: XmppXmlLimits
) : Reader() {

    private var frameRemaining = limits.maxFrameInputChars
    private var tokenRemaining = limits.maxTokenInputChars

    fun beginToken() {
        tokenRemaining = limits.maxTokenInputChars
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
                XmlStreamErrorCondition.RESOURCE_CONSTRAINT
            )
        }

        val read = upstream.read(cbuf, off, allowed)

        if (read > 0) {
            frameRemaining -= read
            tokenRemaining -= read
        }

        return read
    }

    override fun ready(): Boolean =
        frameRemaining > 0 &&
        tokenRemaining > 0 &&
        upstream.ready()

    override fun close() = upstream.close()
}
