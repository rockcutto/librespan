package eu.siacs.conversations.xmpp.xml.security.fuzz

import org.kxml2.io.KXmlParser

/**
 * Chunked-input targets. Each input is `[plan length][plan bytes][xml]` (see [ChunkedInput]);
 * the document is parsed under several byte-level and char-level fragmentations and every
 * invariant in Oracle.kt is checked. The standalone kxml2 parser is used here; the same oracle
 * runs against the Android platform parser in the app's JVM unit tests.
 *
 * An [InvariantViolation] or any unexpected exception is a finding. A typed protocol rejection
 * is an expected outcome and is never a finding.
 */
internal fun checkChunked(profile: Profile, data: ByteArray) {
    val input = ChunkedInput.decode(data)
    Checker(Env("kxml2", { KXmlParser() }, profile))
        .checkInput(input.xml, ChunkPlan.FUZZ + input.plan)
}

/** Production limits. */
object InboundXmlChunkedFuzzTarget {
    @JvmStatic
    fun fuzzerTestOneInput(data: ByteArray) = checkChunked(Profile.NORMAL, data)
}

/** Tiny counters with production byte ceilings: exact oracle, reachable counting limits. */
object InboundXmlChunkedCountingFuzzTarget {
    @JvmStatic
    fun fuzzerTestOneInput(data: ByteArray) = checkChunked(Profile.COUNTING, data)
}

/** Every limit tiny: byte ceilings reachable, so the oracle tolerates their read-ahead window. */
object InboundXmlChunkedTinyFuzzTarget {
    @JvmStatic
    fun fuzzerTestOneInput(data: ByteArray) = checkChunked(Profile.TINY, data)
}
