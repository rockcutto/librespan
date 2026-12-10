package eu.siacs.conversations.xmpp.xml.security.fuzz

import org.kxml2.io.KXmlParser

/**
 * kxml2 2.3.0 sizes its read buffer in the constructor as
 * `Runtime.freeMemory() >= 1 MiB ? 8192 : 128`. Under fuzzing the heap is often close to that
 * threshold, so two parses of the same bytes could read the input in 8192 or in 128 char steps.
 * That is a different read-ahead and therefore a different (equally legitimate) point at which a
 * malformed document is rejected, which broke the oracle's determinism check and made findings
 * impossible to reproduce on a quiet heap (Jazzer finding 33eac80e9bad1124).
 *
 * The Android platform parser has a fixed 8192 char buffer, so this class only pins the
 * standalone parser to the same, heap-independent behaviour.
 */
internal class FixedBufferKXmlParser(size: Int = DEFAULT_SIZE) : KXmlParser() {
    init {
        require(size >= 1)
        SRC_BUF.set(this, CharArray(size))
        // Never degrade silently to an ordinary, heap-dependent parser.
        check((SRC_BUF.get(this) as CharArray).size == size) { "kxml2 read buffer was not pinned" }
    }

    companion object {
        const val DEFAULT_SIZE = PLATFORM_PARSER_BUFFER_CHARS

        private val SRC_BUF = try {
            KXmlParser::class.java.getDeclaredField("srcBuf").apply { isAccessible = true }
        } catch (e: ReflectiveOperationException) {
            throw IllegalStateException("kxml2 field 'srcBuf' not found: cannot pin the read buffer", e)
        }
    }
}
